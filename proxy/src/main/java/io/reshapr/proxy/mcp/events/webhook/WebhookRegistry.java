/*
 * Copyright The Reshapr Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.reshapr.proxy.mcp.events.webhook;

import io.reshapr.proxy.events.EventHub;
import io.reshapr.proxy.events.EventStream;
import io.reshapr.proxy.mcp.events.AsyncAPIMcpEventConverter;
import io.reshapr.proxy.mcp.events.McpEventsSchema;
import io.reshapr.proxy.registry.ExpositionEntry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.Nullable;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Webhook delivery of MCP Events ({@code events/subscribe} / {@code events/unsubscribe}). A subscription is
 * identified by {@code (exposition, principal, delivery.url, event name, arguments)}; subscribing again with the same
 * key refreshes its TTL. Each live subscription owns an {@link EventStream} (so the broker consumer is started on
 * demand, and shared with the other subscribers of the exposition) and a virtual thread that POSTs the events,
 * in order, to the callback URL.
 * <p>
 * State is soft and local to the replica: it is rebuilt by the next refresh, from the cursor the client persisted.
 * Delivery within a subscription is sequential, which keeps the safe-to-persist watermark simple: it is the
 * position of the last event acknowledged before any abandoned one, so the client never persists a cursor that
 * skips an event it did not receive. Once an event is abandoned, the safe watermark stays put until delivery restarts.
 * @author laurent
 */
@ApplicationScoped
public class WebhookRegistry {

   private static final Logger logger = Logger.getLogger(WebhookRegistry.class);

   private static final long HEARTBEAT_MS = 15000;
   private static final long START_TIMEOUT_MS = 10000;
   private static final long VERIFICATION_TTL_MS = 24 * 3600 * 1000L;
   private static final long ROTATION_GRACE_MS = 5 * 60 * 1000L;
   private static final int MAX_VERIFIED = 1000;

   private final EventHub hub;
   private final WebhookSettings settings;
   private final WebhookSender sender;
   private final ObjectMapper mapper = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
   private final Map<String, Subscription> subscriptions = new LinkedHashMap<>();
   private final Map<String, Long> verified = new java.util.concurrent.ConcurrentHashMap<>();
   private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(
         Thread.ofVirtual().name("webhook-expiry").factory());

   /**
    * Build a registry for the given event hub and settings
    * @param hub the event hub to use for opening streams
    * @param settings the webhook settings to use for delivery
    */
   public WebhookRegistry(EventHub hub, WebhookSettings settings) {
      this.hub = hub;
      this.settings = settings;
      this.sender = new WebhookSender(settings);
      sweeper.scheduleWithFixedDelay(this::expire, 1, 1, TimeUnit.SECONDS);
   }

   /** UserId of a caller authenticated by a shared API key, which carries no user identity of its own. */
   public static String getApiKeyUserId(String apiKey) {
      return "apikey:" + sha256(apiKey).substring(0, 16);
   }

   public boolean enabled() {
      return settings.enabled();
   }

   public synchronized int size() {
      return subscriptions.size();
   }

   @PreDestroy
   public void shutdown() {
      sweeper.shutdownNow();
      List<Subscription> all;
      synchronized (this) {
         all = new ArrayList<>(subscriptions.values());
         subscriptions.clear();
      }
      all.forEach(Subscription::stop);
   }

   /** {@code events/subscribe}: create the subscription, or refresh it when the key is already known. */
   public Grant subscribe(SubscribeRequest request) {
      if (request.principal() == null) {
         throw new WebhookException(Kind.FORBIDDEN, "Webhook delivery requires an authenticated principal", null);
      }
      if (WebhookSigner.decodeSecret(request.secret()) == null) {
         throw new WebhookException(Kind.INVALID_PARAMS,
               "delivery.secret must be 'whsec_' followed by the base64 of 24 to 64 random bytes", null);
      }
      try {
         WebhookURLGuard.check(request.url(), settings.allowInsecure());
      } catch (WebhookURLGuard.Rejected e) {
         throw new WebhookException(Kind.INVALID_PARAMS, e.getMessage(), null);
      }

      String key = key(request);
      String id = "sub_" + sha256(key).substring(0, 16);
      // Refuse early, before any outbound verification request, when a new subscription cannot be accepted anyway.
      synchronized (this) {
         if (!subscriptions.containsKey(key)) {
            checkCapacity(request);
         }
      }
      verify(request.principal(), request.url(), id, request.secret());

      Instant refreshBefore = Instant.now().plusMillis(grantTtl(request));
      Subscription subscription;
      boolean fresh;
      synchronized (this) {
         subscription = subscriptions.get(key);
         fresh = subscription == null;
         if (fresh) {
            checkCapacity(request);
            subscription = new Subscription(key, id, request);
            subscriptions.put(key, subscription);
         }
         subscription.refreshBefore = refreshBefore;
      }

      DeliveryStatus previousStatus = null;
      boolean restarted = false;
      try {
         if (fresh) {
            subscription.start(request.cursor(), request.maxAgeMs());
         } else {
            // Read before a restart resets it, so the client learns why delivery was suspended.
            previousStatus = subscription.status();
            subscription.rotateSecret(request.secret());
            restarted = subscription.restartIfStopped(request.cursor(), request.maxAgeMs());
         }
         Started started = subscription.awaitStarted();
         if (fresh) {
            return new Grant(id, refreshBefore, started.cursor(), started.truncated(), null);
         }
         return new Grant(id, refreshBefore, subscription.safeWatermark, restarted && started.truncated(),
               previousStatus);
      } catch (RuntimeException e) {
         if (fresh) {
            remove(subscription);
         }
         throw e;
      }
   }

   /** {@code events/unsubscribe}: stop delivering and forget the subscription. */
   public void unsubscribe(ExpositionEntry exposition, @Nullable String userId, String eventName,
                           @Nullable Map<String, Object> arguments, String url) {
      if (userId == null) {
         throw new WebhookException(Kind.FORBIDDEN, "Webhook delivery requires an authenticated userId", null);
      }
      Subscription subscription;
      synchronized (this) {
         subscription = subscriptions.remove(key(exposition.id(), userId, url, eventName, arguments));
      }
      if (subscription == null) {
         throw new WebhookException(Kind.NOT_FOUND, "No such webhook subscription", Map.of("kind", "subscription"));
      }
      subscription.stop();
   }

   private void expire() {
      try {
         Instant now = Instant.now();
         List<Subscription> expired;
         synchronized (this) {
            expired = subscriptions.values().stream().filter(s -> s.refreshBefore.isBefore(now)).toList();
            expired.forEach(s -> subscriptions.remove(s.key));
         }
         expired.forEach(Subscription::stop);
         long cutoff = System.currentTimeMillis() - VERIFICATION_TTL_MS;
         verified.values().removeIf(at -> at < cutoff);
      } catch (RuntimeException e) {
         logger.warn("Webhook expiry sweep failed", e);
      }
   }

   private void checkCapacity(SubscribeRequest request) {
      long inExposition = subscriptions.values().stream()
            .filter(s -> s.exposition.id().equals(request.exposition().id())).count();
      if (inExposition >= settings.maxSubscriptions()) {
         throw new WebhookException(Kind.RESOURCE_EXHAUSTED, "Too many webhook subscriptions on this exposition",
               Map.of("limit", "subscriptions", "max", settings.maxSubscriptions()));
      }
   }

   private synchronized void remove(Subscription subscription) {
      subscriptions.remove(subscription.key, subscription);
      subscription.stop();
   }

   private long grantTtl(SubscribeRequest request) {
      long ttl;
      if (!request.ttlGiven()) {
         ttl = settings.defaultTtlMs();
      } else if (request.ttlMs() == null) {
         ttl = settings.maxTtlMs();    // no expiry is never granted: the longest finite grant instead
      } else {
         ttl = request.ttlMs();
      }
      return Math.clamp(ttl, settings.minTtlMs(), settings.maxTtlMs());
   }

   /**
    * Make sure the endpoint wants these deliveries before the first one: allowlisted URL, or a signed challenge the
    * endpoint echoes back. The result is remembered per (principal, url).
    */
   private void verify(String principal, String url, String subscriptionId, String secret) {
      String cacheKey = principal + "|" + url;
      Long at = verified.get(cacheKey);
      if (at != null && System.currentTimeMillis() - at < VERIFICATION_TTL_MS) {
         return;
      }
      if (isAllowlisted(url)) {
         remember(cacheKey);
         return;
      }
      String challenge = WebhookSigner.randomId(32);
      WebhookSender.Outcome outcome = sender.attempt(url, json(Map.of("type", "verification", "challenge", challenge)),
            "msg_verification_" + WebhookSigner.randomId(16), subscriptionId, List.of(secret));
      String error = outcome.error();
      if (error == null && !echoes(outcome.responseBody(), challenge)) {
         error = WebhookSender.CHALLENGE_FAILED;
      }
      if (error != null) {
         throw new WebhookException(Kind.CALLBACK_ENDPOINT, "The callback endpoint could not be verified",
               Map.of("reason", error));
      }
      remember(cacheKey);
   }

   /** Record a verification, evicting the oldest entries so the cache cannot grow without bound. */
   private void remember(String cacheKey) {
      if (verified.size() >= MAX_VERIFIED) {
         long cutoff = System.currentTimeMillis() - VERIFICATION_TTL_MS;
         verified.values().removeIf(at -> at < cutoff);
         while (verified.size() >= MAX_VERIFIED) {
            verified.entrySet().stream().min(Map.Entry.comparingByValue())
                  .ifPresentOrElse(oldest -> verified.remove(oldest.getKey()), verified::clear);
         }
      }
      verified.put(cacheKey, System.currentTimeMillis());
   }

   /**
    * A URL matches an allowlist prefix only at a URL boundary: the prefix must end the URL or be followed by
    * '/', '?' or '#', so {@code https://hooks.acme.com} does not cover {@code https://hooks.acme.com.evil.com}
    * nor {@code /trusted} cover {@code /trusted-evil}. Dot segments are resolved first.
    */
   static boolean matchesPrefix(String url, String prefix) {
      String normalized;
      try {
         normalized = URI.create(url).normalize().toString();
      } catch (IllegalArgumentException e) {
         return false;
      }
      if (!normalized.startsWith(prefix)) {
         return false;
      }
      if (normalized.length() == prefix.length() || prefix.endsWith("/")) {
         return true;
      }
      char next = normalized.charAt(prefix.length());
      return next == '/' || next == '?' || next == '#';
   }

   private boolean isAllowlisted(String url) {
      return settings.verifiedUrls().stream().anyMatch(prefix -> matchesPrefix(url, prefix));
   }

   private boolean echoes(String responseBody, String challenge) {
      try {
         JsonNode node = mapper.readTree(responseBody);
         return node != null && node.path("challenge").isTextual() && MessageDigest.isEqual(
               node.get("challenge").asText().getBytes(StandardCharsets.UTF_8), challenge.getBytes(StandardCharsets.UTF_8));
      } catch (IOException e) {
         return false;
      }
   }

   private String key(SubscribeRequest request) {
      return key(request.exposition().id(), request.principal(), request.url(), request.eventName(), request.arguments());
   }

   private String key(String expositionId, String principal, String url, String eventName,
                      @Nullable Map<String, Object> arguments) {
      return expositionId + "\n" + principal + "\n" + url + "\n" + eventName + "\n"
            + json(arguments != null ? arguments : Map.of());
   }

   private String json(Object value) {
      try {
         return mapper.writeValueAsString(value);
      } catch (IOException e) {
         throw new IllegalStateException(e);
      }
   }

   private static String sha256(String value) {
      try {
         return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
      } catch (NoSuchAlgorithmException e) {
         throw new IllegalStateException(e);
      }
   }

   /** Failure classes of the webhook methods, mapped to JSON-RPC errors by the handler. */
   public enum Kind {INVALID_PARAMS, FORBIDDEN, NOT_FOUND, RESOURCE_EXHAUSTED, CALLBACK_ENDPOINT, INTERNAL}

   /** What {@code events/subscribe} asks for. {@code ttlGiven} tells an absent {@code ttlMs} from a null one. */
   public record SubscribeRequest(ExpositionEntry exposition, @Nullable String principal,
                                  AsyncAPIMcpEventConverter converter, String eventName,
                                  Map<String, Object> arguments, String url, String secret,
                                  @Nullable String cursor, @Nullable Long maxAgeMs, boolean ttlGiven,
                                  @Nullable Long ttlMs) {
   }

   /** Server-generated view of how delivery is going, without anything the endpoint answered. */
   public record DeliveryStatus(boolean active, @Nullable String lastDeliveryAt, @Nullable String lastError,
                                @Nullable String failedSince) {
   }

   /** Outcome of a subscribe or refresh; {@code status} is only set on a refresh. */
   public record Grant(String id, Instant refreshBefore, @Nullable String cursor, boolean truncated,
                       @Nullable DeliveryStatus status) {
   }

   private record Started(@Nullable String cursor, boolean truncated) {
   }

   /** One live webhook subscription and its delivery thread. */
   private final class Subscription {
      final String key;
      final String id;
      final ExpositionEntry exposition;
      final String principal;
      final String eventName;
      final Map<String, Object> arguments;
      final String url;
      final AsyncAPIMcpEventConverter converter;

      volatile Instant refreshBefore;
      volatile String secret;
      volatile String previousSecret;
      volatile long previousSecretUntil;
      volatile boolean closed;
      volatile boolean active = true;
      volatile String watermark;
      volatile String safeWatermark;
      volatile boolean abandoned;
      volatile Instant lastDeliveryAt;
      volatile String lastError;
      volatile Instant failedSince;
      private int consecutiveFailures;
      private EventStream stream;
      private Thread worker;
      private volatile CompletableFuture<Started> started = new CompletableFuture<>();

      Subscription(String key, String id, SubscribeRequest request) {
         this.key = key;
         this.id = id;
         this.exposition = request.exposition();
         this.principal = request.principal();
         this.eventName = request.eventName();
         this.arguments = request.arguments();
         this.url = request.url();
         this.converter = request.converter();
         this.secret = request.secret();
      }

      /** Open the stream and start the delivery thread; {@link #awaitStarted()} waits for its first position. */
      synchronized void start(@Nullable String cursor, @Nullable Long maxAgeMs) {
         if (closed) {
            throw cancelled();
         }
         EventStream opened;
         try {
            opened = hub.openStream(exposition, principal, id, eventName, arguments, cursor);
         } catch (IllegalArgumentException e) {
            throw new WebhookException(Kind.INVALID_PARAMS, e.getMessage(), null);
         } catch (IllegalStateException e) {
            throw new WebhookException(Kind.RESOURCE_EXHAUSTED, e.getMessage(), Map.of("limit", "streams"));
         }
         // Unsubscribed while the stream was being opened: do not leave it consuming from the broker.
         if (closed) {
            opened.close();
            throw cancelled();
         }
         stream = opened;
         EventStream current = stream;
         CompletableFuture<Started> startedFuture = new CompletableFuture<>();
         started = startedFuture;
         worker = Thread.ofVirtual().name("webhook-" + id).start(() -> run(current, cursor, maxAgeMs, startedFuture));
      }

      /**
       * A refresh restarts delivery when it was suspended or its worker is gone, never when it is running.
       * It resumes from the client's cursor, else from the safe watermark so abandoned events are replayed.
       * @return true when delivery was restarted.
       */
      synchronized boolean restartIfStopped(@Nullable String cursor, @Nullable Long maxAgeMs) {
         boolean running = worker != null && worker.isAlive() && !stream.isClosed();
         if (running) {
            return false;
         }
         String from = cursor != null ? cursor : safeWatermark;
         abandoned = false;
         active = true;
         consecutiveFailures = 0;
         lastError = null;
         failedSince = null;
         start(from, maxAgeMs);
         return true;
      }

      private void advance(String position) {
         watermark = position;
         if (!abandoned) {
            safeWatermark = position;
         }
      }

      Started awaitStarted() {
         try {
            return started.get(START_TIMEOUT_MS, TimeUnit.MILLISECONDS);
         } catch (TimeoutException e) {
            throw new WebhookException(Kind.INTERNAL, "Timed out starting event delivery", null);
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebhookException(Kind.INTERNAL, "Interrupted", null);
         } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof WebhookException webhook) {
               throw webhook;
            }
            throw new WebhookException(Kind.INTERNAL, "Unable to read events from the broker", null);
         }
      }

      void rotateSecret(String newSecret) {
         if (!newSecret.equals(secret)) {
            previousSecret = secret;
            previousSecretUntil = System.currentTimeMillis() + ROTATION_GRACE_MS;
            secret = newSecret;
         }
      }

      DeliveryStatus status() {
         return new DeliveryStatus(active, lastDeliveryAt != null ? lastDeliveryAt.toString() : null, lastError,
               failedSince != null ? failedSince.toString() : null);
      }

      private WebhookException cancelled() {
         return new WebhookException(Kind.NOT_FOUND, "The webhook subscription was cancelled",
               Map.of("kind", "subscription"));
      }

      /** Waits for a concurrent {@link #start} so the stream it opens is closed rather than orphaned. */
      void stop() {
         closed = true;
         synchronized (this) {
            EventStream current = stream;
            if (current != null) {
               current.close();
            }
         }
      }

      /** Both secrets are used while a rotation is in its grace window, so in-flight deliveries verify either way. */
      private List<String> secrets() {
         String previous = previousSecret;
         return previous != null && System.currentTimeMillis() < previousSecretUntil
               ? List.of(secret, previous) : List.of(secret);
      }

      private boolean aborted(EventStream current) {
         return closed || current.isClosed();
      }

      private void run(EventStream current, @Nullable String cursor, @Nullable Long maxAgeMs,
                       CompletableFuture<Started> startedFuture) {
         boolean suspended = false;
         try {
            current.run(cursor, maxAgeMs, HEARTBEAT_MS, new EventStream.Sink() {
               @Override
               public void active(String position, boolean truncated, long heartbeatMs) throws IOException {
                  if (!startedFuture.isDone()) {
                     advance(position);
                     startedFuture.complete(new Started(position, truncated));
                  } else if (truncated) {
                     // A gap between refreshes: let the receiver know without waiting for the next refresh.
                     advance(position);
                     post(current, "gap", Map.of("type", "gap", "cursor", position));
                  }
               }

               @Override
               public void event(String eventId, long timestamp, String payload, String position) throws IOException {
                  McpEventsSchema.EventOccurrence occurrence =
                        converter.toOccurrence(eventName, eventId, timestamp, payload, safeWatermark);
                  boolean delivered = post(current, null, occurrence);
                  if (!delivered) {
                     abandoned = true;
                  }
                  advance(position);
                  if (delivered) {
                     consecutiveFailures = 0;
                  } else if (++consecutiveFailures >= settings.suspendAfter()) {
                     active = false;
                     throw new IOException("Delivery suspended");
                  }
               }

               @Override
               public void heartbeat(String position) {
                  advance(position);
               }

               @Override
               public void error(String message) {
                  logger.debugf("Webhook %s: %s", id, message);
               }
            });
         } catch (IOException e) {
            suspended = true;
            logger.debugf("Webhook delivery of %s stopped: %s", id, e.getMessage());
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
         } catch (RuntimeException e) {
            logger.warnf(e, "Webhook delivery of %s failed", id);
            startedFuture.completeExceptionally(e);
         }
         boolean wasDelivering = startedFuture.isDone() && !startedFuture.isCompletedExceptionally();
         startedFuture.completeExceptionally(new WebhookException(Kind.INTERNAL, "Delivery stopped", null));
         if (wasDelivering && !closed && !suspended) {
            terminate();
         }
      }

      /** The server ended the subscription (exposition updated or removed): tell the endpoint, then forget it. */
      private void terminate() {
         remove(this);
         try {
            sender.deliver(url, json(Map.of("type", "terminated", "error", new McpEventsSchema.ErrorDetail(
                        McpEventsSchema.ErrorCodes.EVENT_NOT_FOUND, "Event type no longer available",
                        Map.of("kind", "event", "reason", "Exposition updated or removed")))),
                  "msg_terminated_" + WebhookSigner.randomId(16), id, secrets(), () -> false);
         } catch (RuntimeException e) {
            logger.debugf("Webhook %s: terminated envelope not delivered", id);
         }
      }

      /**
       * POST a body (an event when {@code type} is null, else a control envelope) with retries.
       * @return true when the endpoint acknowledged it. A failed delivery is recorded and the event abandoned.
       * @throws IOException when the subscription was stopped while delivering.
       */
      private boolean post(EventStream current, @Nullable String type, Object body) throws IOException {
         String messageId = type == null ? "msg_" + WebhookSigner.randomId(22)
               : "msg_" + type + "_" + WebhookSigner.randomId(16);
         WebhookSender.Outcome outcome = sender.deliver(url, json(body), messageId, id, secrets(),
               () -> aborted(current));
         if (aborted(current)) {
            throw new IOException("Subscription stopped");
         }
         if (outcome.delivered()) {
            lastDeliveryAt = Instant.now();
            lastError = null;
            failedSince = null;
            return true;
         }
         lastError = outcome.error();
         if (failedSince == null) {
            failedSince = Instant.now();
         }
         logger.debugf("Webhook %s: delivery abandoned (%s)", id, outcome.error());
         return false;
      }
   }
}
