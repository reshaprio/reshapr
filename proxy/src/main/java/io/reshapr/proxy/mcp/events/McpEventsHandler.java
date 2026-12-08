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
package io.reshapr.proxy.mcp.events;

import com.fasterxml.jackson.databind.JsonNode;
import io.reshapr.proxy.events.EventHub;
import io.reshapr.proxy.events.EventStream;
import io.reshapr.proxy.events.EventSubscription;
import io.reshapr.proxy.mcp.McpSchema;
import io.reshapr.proxy.mcp.WorkCache;
import io.reshapr.proxy.mcp.events.webhook.WebhookException;
import io.reshapr.proxy.mcp.events.webhook.WebhookRegistry;
import io.reshapr.proxy.registry.ExpositionEntry;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.core.StreamingOutput;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Handles the methods of the MCP Events extension ({@code events/list}, {@code events/poll},
 * {@code events/stream}) of an ASYNC exposition. It translates between the wire types of {@link McpEventsSchema}
 * and the transport-neutral {@link EventHub}; callers are responsible for checking that the request is eligible
 * (ASYNC exposition, modern protocol).
 * @author laurent
 */
@ApplicationScoped
public class McpEventsHandler {

   /** Get a JBoss logging logger. */
   private final Logger logger = Logger.getLogger(getClass());

   private static final int POLL_DEFAULT_MAX = 100;
   private static final int POLL_CEILING = 500;
   private static final long POLL_IDLE_MS = 2000;

   private static final long HEARTBEAT_DEFAULT_MS = 30000;
   private static final long HEARTBEAT_MIN_MS = 1000;
   private static final long HEARTBEAT_MAX_MS = 60000;

   private final EventHub eventHub;
   private final WorkCache workCache;
   private final WebhookRegistry webhooks;
   private final ObjectMapper mapper = new ObjectMapper();

   /**
    * Creates a new MCP Events handler with the given event hub and work cache.
    * @param eventHub the event hub to use for delivering events
    * @param workCache the work cache to use for caching references
    * @param webhooks the webhook registry to use for delivering events via webhooks
    */
   public McpEventsHandler(EventHub eventHub, WorkCache workCache, WebhookRegistry webhooks) {
      this.eventHub = eventHub;
      this.workCache = workCache;
      this.webhooks = webhooks;
   }

   /** Returns whether the gateway offers webhook delivery (it also needs a broker that can push). */
   public boolean webhookEnabled() {
      return webhooks.enabled();
   }

   /**
    * {@code events/list} handler: returns the list of event types exposed by the exposition.
    * @param request the JSON-RPC request
    * @param exposition the exposition entry defining the event types
    * @return the JSON-RPC response containing the list of event types
    */
   public McpSchema.JSONRPCResponse list(McpSchema.JSONRPCRequest request, ExpositionEntry exposition) {
      return result(request, new McpEventsSchema.ListResult(McpEventsSchema.RESULT_TYPE_COMPLETE,
            converter(exposition).listEventTypes()));
   }

   /**
    * {@code events/poll} handler: stateless, the cursor carries the broker positions.
    * @param request the JSON-RPC request
    * @param exposition the exposition entry defining this event type
    */
   public McpSchema.JSONRPCResponse poll(McpSchema.JSONRPCRequest request, ExpositionEntry exposition) {
      McpEventsSchema.Params params;
      try {
         params = getParams(request);
      } catch (IllegalArgumentException e) {
         return error(request, McpSchema.ErrorCodes.INVALID_PARAMS, e.getMessage(), null);
      }
      AsyncAPIMcpEventConverter converter = converter(exposition);
      McpEventsSchema.EventType type = findType(converter, params);
      if (type == null) {
         return unknownEvent(request, params);
      }
      if (!type.delivery().contains(McpEventsSchema.DELIVERY_POLL)) {
         return error(request, McpEventsSchema.ErrorCodes.EVENT_UNSUPPORTED,
               "Event type '" + type.name() + "' does not support poll", null);
      }
      int maxEvents = params.maxEvents() != null ? Math.clamp(params.maxEvents(), 1, POLL_CEILING)
            : POLL_DEFAULT_MAX;

      EventHub.PollResult polled;
      try {
         AsyncAPIMcpEventConverter.validateArguments(type, params.arguments());
         polled = eventHub.poll(exposition, type.name(), params.arguments(), params.cursor(), params.maxAgeMs(),
               maxEvents);
      } catch (IllegalArgumentException e) {
         return error(request, McpSchema.ErrorCodes.INVALID_PARAMS, e.getMessage(), null);
      } catch (RuntimeException e) {
         logger.warnf(e, "events/poll failed on exposition %s", exposition.id());
         return error(request, McpSchema.ErrorCodes.INTERNAL_ERROR, "Unable to read events from the broker", null);
      }

      List<McpEventsSchema.EventOccurrence> events = new ArrayList<>();
      for (EventHub.PolledEvent event : polled.events()) {
         events.add(converter.toOccurrence(type.name(), event.eventId(), event.timestamp(), event.payload(), null));
      }
      return result(request, new McpEventsSchema.PollResult(McpEventsSchema.RESULT_TYPE_COMPLETE, events,
            polled.cursor(), polled.truncated(), polled.hasMore(), polled.hasMore() ? 0 : POLL_IDLE_MS));
   }

   /**
    * {@code events/stream} handler: an SSE stream of {@code notifications/events/*} for one event type, resumable from a
    * cursor. Errors detected before the stream opens are plain JSON-RPC errors.
    * @param request the JSON-RPC request
    * @param exposition the exposition entry defining this event type
    * @param userId the authenticated user (or "anonymous")
    * @param  clientGone a supplier that returns true if the client has disconnected
    */
   public StreamOpening stream(McpSchema.JSONRPCRequest request, ExpositionEntry exposition, String userId,
                               BooleanSupplier clientGone) {
      McpEventsSchema.Params params;
      try {
         params = getParams(request);
      } catch (IllegalArgumentException e) {
         return failed(error(request, McpSchema.ErrorCodes.INVALID_PARAMS, e.getMessage(), null));
      }
      AsyncAPIMcpEventConverter converter = converter(exposition);
      McpEventsSchema.EventType type = findType(converter, params);
      if (type == null) {
         return failed(unknownEvent(request, params));
      }
      if (!type.delivery().contains(McpEventsSchema.DELIVERY_PUSH)) {
         return failed(error(request, McpEventsSchema.ErrorCodes.EVENT_UNSUPPORTED,
               "Event type '" + type.name() + "' does not support push", null));
      }
      long heartbeatMs = params.heartbeatMs() != null
            ? Math.clamp(params.heartbeatMs(), HEARTBEAT_MIN_MS, HEARTBEAT_MAX_MS) : HEARTBEAT_DEFAULT_MS;

      EventStream stream;
      try {
         AsyncAPIMcpEventConverter.validateArguments(type, params.arguments());
         stream = eventHub.openStream(exposition, userId, String.valueOf(request.id()), type.name(), params.arguments(), params.cursor());
      } catch (IllegalArgumentException e) {
         return failed(error(request, McpSchema.ErrorCodes.INVALID_PARAMS, e.getMessage(), null));
      } catch (IllegalStateException e) {
         return failed(error(request, McpEventsSchema.ErrorCodes.EVENT_RESOURCE_EXHAUSTED, e.getMessage(), null));
      }

      Map<String, Object> meta = Map.of(McpSchema.META_KEY_SUBSCRIPTION_ID, request.id());

      StreamingOutput output = out -> {
         try {
            stream.run(params.cursor(), params.maxAgeMs(), heartbeatMs, new EventStream.Sink() {
               @Override
               public void active(String cursor, boolean truncated, long hb) throws IOException {
                  writeNotification(out, clientGone, McpEventsSchema.NOTIFICATION_ACTIVE,
                        new McpEventsSchema.ActiveNotification(cursor, truncated, hb, meta));
               }

               @Override
               public void event(String eventId, long timestamp, String payload, String cursor) throws IOException {
                  McpEventsSchema.EventOccurrence occurrence =
                        converter.toOccurrence(type.name(), eventId, timestamp, payload, cursor);
                  writeNotification(out, clientGone, McpEventsSchema.NOTIFICATION_EVENT, new McpEventsSchema.EventNotification(
                        occurrence.eventId(), occurrence.name(), occurrence.timestamp(), occurrence.data(),
                        cursor, meta));
               }

               @Override
               public void heartbeat(String cursor) throws IOException {
                  writeNotification(out, clientGone, McpEventsSchema.NOTIFICATION_HEARTBEAT,
                        new McpEventsSchema.HeartbeatNotification(cursor, meta));
               }

               @Override
               public void error(String message) throws IOException {
                  writeNotification(out, clientGone, McpEventsSchema.NOTIFICATION_ERROR, new McpEventsSchema.ErrorNotification(
                        new McpEventsSchema.ErrorDetail(McpSchema.ErrorCodes.INTERNAL_ERROR, message, null), meta));
               }
            });
            if (stream.isCancelled()) {
               return;
            }
            // The server ended the subscription (exposition updated or removed).
            writeNotification(out, clientGone, McpEventsSchema.NOTIFICATION_TERMINATED, new McpEventsSchema.ErrorNotification(
                  new McpEventsSchema.ErrorDetail(McpEventsSchema.ErrorCodes.EVENT_NOT_FOUND,
                        "Event type no longer available",
                        Map.of("kind", "event", "reason", "Exposition updated or removed")), meta));
            writeSse(out, clientGone, mapper.writeValueAsString(new McpSchema.JSONRPCResponse(McpSchema.JSONRPC_VERSION,
                  request.id(), new McpEventsSchema.StreamResult(McpEventsSchema.RESULT_TYPE_COMPLETE, meta), null)));
         } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
         } catch (IOException _) {
            logger.debugf("Event stream on '%s' closed by client", type.name());
         } finally {
            stream.close();
         }
      };
      return new StreamOpening(null, output);
   }

   /**
    * {@code events/subscribe}: register (or refresh) a webhook callback for an event type. It needs an authenticated
    * principal, the subscription being keyed by it.
    * @param request the JSON-RPC request
    * @param exposition the exposition entry defining this event type
    * @param principal the authenticated principal (or null if anonymous)
    */
   public McpSchema.JSONRPCResponse subscribe(McpSchema.JSONRPCRequest request, ExpositionEntry exposition,
                                              @Nullable String principal) {
      JsonNode params = mapper.valueToTree(request.params());
      JsonNode delivery = params.path("delivery");
      AsyncAPIMcpEventConverter converter = converter(exposition);
      McpEventsSchema.EventType type = type(converter, params);
      if (type == null) {
         return error(request, McpEventsSchema.ErrorCodes.EVENT_NOT_FOUND, "Unknown event type",
               Map.of("kind", "event"));
      }
      if (!type.delivery().contains(McpEventsSchema.DELIVERY_WEBHOOK)) {
         return error(request, McpEventsSchema.ErrorCodes.EVENT_UNSUPPORTED,
               "Event type '" + type.name() + "' does not support webhook",
               Map.of("feature", "deliveryMode", "value", McpEventsSchema.DELIVERY_WEBHOOK));
      }
      if (!delivery.path("url").isTextual() || !delivery.path("secret").isTextual()
            || (delivery.has("mode") && !McpEventsSchema.DELIVERY_WEBHOOK.equals(delivery.path("mode").asText()))) {
         return error(request, McpSchema.ErrorCodes.INVALID_PARAMS,
               "delivery must be {mode: 'webhook', url, secret}", null);
      }
      JsonNode ttl = params.path("ttlMs");
      if (params.has("ttlMs") && !ttl.isNull() && !ttl.isIntegralNumber()) {
         return error(request, McpSchema.ErrorCodes.INVALID_PARAMS, "ttlMs must be an integer or null", null);
      }
      Map<String, Object> arguments = arguments(params);
      try {
         AsyncAPIMcpEventConverter.validateArguments(type, arguments);
         WebhookRegistry.Grant grant = webhooks.subscribe(new WebhookRegistry.SubscribeRequest(exposition, principal,
               converter, type.name(), arguments, delivery.get("url").asText(), delivery.get("secret").asText(),
               params.path("cursor").isTextual() ? params.get("cursor").asText() : null,
               params.path("maxAgeMs").isNumber() ? params.get("maxAgeMs").asLong() : null,
               params.has("ttlMs"), ttl.isNull() || ttl.isMissingNode() ? null : ttl.asLong()));
         WebhookRegistry.DeliveryStatus status = grant.status();
         return result(request, new McpEventsSchema.SubscribeResult(McpEventsSchema.RESULT_TYPE_COMPLETE, grant.id(),
               grant.refreshBefore().toString(), grant.cursor(), grant.truncated(),
               status == null ? null : new McpEventsSchema.DeliveryStatus(status.active(), status.lastDeliveryAt(),
                     status.lastError(), status.failedSince())));
      } catch (IllegalArgumentException e) {
         return error(request, McpSchema.ErrorCodes.INVALID_PARAMS, e.getMessage(), null);
      } catch (WebhookException e) {
         return webhookError(request, e);
      }
   }

   /** {@code events/unsubscribe}: stop a webhook subscription right away instead of waiting for its TTL. */
   public McpSchema.JSONRPCResponse unsubscribe(McpSchema.JSONRPCRequest request, ExpositionEntry exposition,
                                                @Nullable String userId) {
      JsonNode params = mapper.valueToTree(request.params());
      JsonNode url = params.path("delivery").path("url");
      if (!params.path("name").isTextual() || !url.isTextual()) {
         return error(request, McpSchema.ErrorCodes.INVALID_PARAMS, "name and delivery.url are required", null);
      }
      try {
         webhooks.unsubscribe(exposition, userId, params.get("name").asText(), arguments(params), url.asText());
         return result(request, new McpEventsSchema.UnsubscribeResult(McpEventsSchema.RESULT_TYPE_COMPLETE));
      } catch (WebhookException e) {
         return webhookError(request, e);
      }
   }

   private static McpEventsSchema.EventType type(AsyncAPIMcpEventConverter converter, JsonNode params) {
      return params.path("name").isTextual() ? converter.findEventType(params.get("name").asText()) : null;
   }

   private Map<String, Object> arguments(JsonNode params) {
      return params.path("arguments").isObject()
            ? mapper.convertValue(params.get("arguments"), new TypeReference<Map<String, Object>>() {
      }) : Map.of();
   }

   private static McpSchema.JSONRPCResponse webhookError(McpSchema.JSONRPCRequest request,
                                                         WebhookException e) {
      int code = switch (e.kind()) {
         case INVALID_PARAMS -> McpSchema.ErrorCodes.INVALID_PARAMS;
         case FORBIDDEN -> McpEventsSchema.ErrorCodes.EVENT_FORBIDDEN;
         case NOT_FOUND -> McpEventsSchema.ErrorCodes.EVENT_NOT_FOUND;
         case RESOURCE_EXHAUSTED -> McpEventsSchema.ErrorCodes.EVENT_RESOURCE_EXHAUSTED;
         case CALLBACK_ENDPOINT -> McpEventsSchema.ErrorCodes.EVENT_CALLBACK_ENDPOINT;
         case INTERNAL -> McpSchema.ErrorCodes.INTERNAL_ERROR;
      };
      return error(request, code, e.getMessage(), e.data());
   }

   /**
    * {@code subscriptions/listen}: an SSE stream that acknowledges the subscribed event channels, then pushes
    * {@code notifications/resources/updated} each time one of them receives events, until the client disconnects or the
    * exposition goes away. Errors detected before the stream opens are plain JSON-RPC errors.
    */
   public StreamOpening listen(McpSchema.JSONRPCRequest request, ExpositionEntry exposition, String userId,
                               BooleanSupplier clientGone) {
      // Requested resource URIs: null means every event channel.
      Set<String> channelKeys = null;
      if (request.params() instanceof Map<?, ?> params && params.get("notifications") instanceof Map<?, ?> notifications
            && notifications.get("resourceSubscriptions") instanceof List<?> uris) {
         channelKeys = new HashSet<>();
         for (Object uri : uris) {
            String key = AsyncAPIChannels.channelKeyFromUri(String.valueOf(uri));
            if (key != null) {
               channelKeys.add(key);
            }
         }
      }

      EventSubscription subscription;
      try {
         subscription = eventHub.subscribe(exposition, userId, String.valueOf(request.id()), channelKeys);
      } catch (IllegalArgumentException e) {
         return failed(error(request, McpSchema.ErrorCodes.INVALID_PARAMS, e.getMessage(), null));
      }

      Map<String, Object> meta = Map.of(McpSchema.META_KEY_SUBSCRIPTION_ID, request.id());
      List<String> acknowledgedUris = subscription.channelKeys().stream().map(AsyncAPIChannels::uri).sorted().toList();

      StreamingOutput output = out -> {
         try {
            writeNotification(out, clientGone, McpSchema.METHOD_NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED,
                  Map.of(McpSchema.ATTR_META, meta, "notifications", Map.of("resourceSubscriptions", acknowledgedUris)));
            while (!subscription.isClosed()) {
               List<String> updated = subscription.awaitUpdates(15, TimeUnit.SECONDS);
               if (updated.isEmpty()) {
                  if (subscription.isClosed()) {
                     break;
                  }
                  checkConnected(clientGone);
                  out.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                  out.flush();
                  continue;
               }
               for (String updatedKey : updated) {
                  writeNotification(out, clientGone, McpSchema.METHOD_NOTIFICATION_RESOURCES_UPDATED,
                        Map.of(McpSchema.ATTR_META, meta, "uri", AsyncAPIChannels.uri(updatedKey)));
               }
            }
            // The server ended the subscription: signal a graceful closure.
            writeSse(out, clientGone, mapper.writeValueAsString(new McpSchema.JSONRPCResponse(McpSchema.JSONRPC_VERSION,
                  request.id(), Map.of("resultType", "complete", McpSchema.ATTR_META, meta), null)));
         } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
         } catch (IOException _) {
            logger.debugf("Event subscription %s closed by client", subscription.key());
         } finally {
            eventHub.unsubscribe(subscription);
         }
      };
      return new StreamOpening(null, output);
   }

   /** Outcome of opening a stream: either a JSON-RPC error (nothing was opened), or the SSE body to send. */
   public record StreamOpening(@Nullable McpSchema.JSONRPCResponse error, @Nullable StreamingOutput output) {
   }

   private AsyncAPIMcpEventConverter converter(ExpositionEntry exposition) {
      return new AsyncAPIMcpEventConverter(exposition, workCache, mapper, eventHub.capabilities(exposition), webhooks.enabled());
   }

   private McpEventsSchema.Params getParams(McpSchema.JSONRPCRequest request) {
      McpEventsSchema.Params params = mapper.convertValue(request.params(), McpEventsSchema.Params.class);
      return params != null ? params : new McpEventsSchema.Params(null, null, null, null, null, null);
   }

   @Nullable
   private static McpEventsSchema.EventType findType(AsyncAPIMcpEventConverter converter, McpEventsSchema.Params params) {
      return params.name() == null ? null : converter.findEventType(params.name());
   }

   private static McpSchema.JSONRPCResponse unknownEvent(McpSchema.JSONRPCRequest request, McpEventsSchema.Params params) {
      return error(request, McpEventsSchema.ErrorCodes.EVENT_NOT_FOUND,
            "Unknown event type" + (params.name() == null ? "" : " '" + params.name() + "'"), Map.of("kind", "event"));
   }

   private static StreamOpening failed(McpSchema.JSONRPCResponse error) {
      return new StreamOpening(error, null);
   }

   private static McpSchema.JSONRPCResponse result(McpSchema.JSONRPCRequest request, Object result) {
      return new McpSchema.JSONRPCResponse(McpSchema.JSONRPC_VERSION, request.id(), result, null);
   }

   private static McpSchema.JSONRPCResponse error(McpSchema.JSONRPCRequest request, int code, String message,
                                                  @Nullable Object data) {
      return new McpSchema.JSONRPCResponse(McpSchema.JSONRPC_VERSION, request.id(), null,
            new McpSchema.JSONRPCResponse.JSONRPCError(code, message, data));
   }

   private void writeNotification(OutputStream out, BooleanSupplier clientGone, String method, Object params) throws IOException {
      writeSse(out, clientGone, mapper.writeValueAsString(
            new McpSchema.JSONRPCNotification(McpSchema.JSONRPC_VERSION, method,
                  mapper.convertValue(params, new TypeReference<Map<String, Object>>() {
                  }))));
   }

   /**
    * Quarkus REST only reports a closed connection from {@code write()} when the write queue is full, so small
    * heartbeats never fail: check the connection explicitly to release the stream slot of a disconnected client.
    */
   private static void checkConnected(BooleanSupplier clientGone) throws IOException {
      if (clientGone.getAsBoolean()) {
         throw new IOException("Client disconnected");
      }
   }

   private static void writeSse(OutputStream output, BooleanSupplier clientGone, String json) throws IOException {
      checkConnected(clientGone);
      output.write(("event: message\ndata: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
      output.flush();
   }
}
