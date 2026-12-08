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

import jakarta.annotation.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import javax.net.ssl.SSLException;

/**
 * Posts signed webhook bodies to a callback URL, following the delivery profile of the MCP Events extension
 * (Standard Webhooks headers, {@code X-MCP-Subscription-Id}, no redirects, bounded retries with exponential backoff).
 * @author laurent
 */
final class WebhookSender {

   /** Error categories, the only thing about a failure that is ever reported back to the subscriber. */
   static final String CONNECTION_REFUSED = "connection_refused";
   static final String TIMEOUT = "timeout";
   static final String TLS_ERROR = "tls_error";
   static final String HTTP_4XX = "http_4xx";
   static final String HTTP_5XX = "http_5xx";
   static final String CHALLENGE_FAILED = "challenge_failed";

   private static final int MAX_RESPONSE_CHARS = 1024;
   private static final int MAX_RESPONSE_BYTES = 4 * MAX_RESPONSE_CHARS;

   private final WebhookSettings settings;
   private final HttpClient client;

   /**
    * Build a sender for the given settings
    * @param settings the webhook settings to use for delivery
    */
   WebhookSender(WebhookSettings settings) {
      this.settings = settings;
      this.client = HttpClient.newBuilder()
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofMillis(settings.timeoutMs()))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
   }

   /** One attempt. A fresh timestamp and signature are generated each time; the message id is the caller's. */
   Outcome attempt(String url, String body, String messageId, String subscriptionId, List<String> secrets) {
      URI uri;
      try {
         uri = WebhookURLGuard.check(url, settings.allowInsecure());
      } catch (WebhookURLGuard.Rejected e) {
         return new Outcome(CONNECTION_REFUSED, false, "");
      }
      long timestamp = System.currentTimeMillis() / 1000;
      HttpRequest request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofMillis(settings.timeoutMs()))
            .header("Content-Type", "application/json")
            .header("webhook-id", messageId)
            .header("webhook-timestamp", String.valueOf(timestamp))
            .header("webhook-signature", WebhookSigner.signatureHeader(secrets, messageId, timestamp, body))
            .header("X-MCP-Subscription-Id", subscriptionId)
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();
      try {
         HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
         int status = response.statusCode();
         String text = readBounded(response.body());
         if (status >= 200 && status < 300) {
            return new Outcome(null, false, text);
         }
         // 410 (receiver does not want it) and 413 (too large) must not be retried; neither would a redirect.
         boolean retryable = status != 410 && status != 413 && !(status >= 300 && status < 400);
         return new Outcome(status >= 500 ? HTTP_5XX : HTTP_4XX, retryable, "");
      } catch (HttpTimeoutException e) {
         return new Outcome(TIMEOUT, true, "");
      } catch (SSLException e) {
         return new Outcome(TLS_ERROR, true, "");
      } catch (ConnectException e) {
         return new Outcome(CONNECTION_REFUSED, true, "");
      } catch (IOException e) {
         return new Outcome(e.getCause() instanceof SSLException ? TLS_ERROR : CONNECTION_REFUSED, true, "");
      } catch (InterruptedException e) {
         Thread.currentThread().interrupt();
         return new Outcome(TIMEOUT, false, "");
      }
   }

   /**
    * Deliver with retries: up to {@code maxAttempts} attempts, the delay doubling from {@code retryBaseMs}.
    * Stops early on a non-retryable failure or when {@code aborted} turns true.
    */
   Outcome deliver(String url, String body, String messageId, String subscriptionId, List<String> secrets,
                   BooleanSupplier aborted) {
      Outcome outcome = null;
      long delay = settings.retryBaseMs();
      for (int attempt = 1; attempt <= settings.maxAttempts(); attempt++) {
         if (aborted.getAsBoolean()) {
            break;
         }
         outcome = attempt(url, body, messageId, subscriptionId, secrets);
         if (outcome.delivered() || !outcome.retryable() || attempt == settings.maxAttempts()) {
            break;
         }
         if (!sleep(delay + ThreadLocalRandom.current().nextLong(Math.max(1, delay / 4)), aborted)) {
            break;
         }
         delay *= 2;
      }
      return outcome != null ? outcome : new Outcome(TIMEOUT, false, "");
   }

   /** Read at most {@link #MAX_RESPONSE_BYTES}, then close the stream so the rest of the body is never buffered. */
   private static String readBounded(@Nullable InputStream in) throws IOException {
      if (in == null) {
         return "";
      }
      try (in) {
         String text = new String(in.readNBytes(MAX_RESPONSE_BYTES), StandardCharsets.UTF_8);
         return text.length() > MAX_RESPONSE_CHARS ? text.substring(0, MAX_RESPONSE_CHARS) : text;
      }
   }

   /** Sleep in slices so that an abort is honored promptly. @return false when aborted. */
   private static boolean sleep(long millis, BooleanSupplier aborted) {
      long deadline = System.currentTimeMillis() + millis;
      try {
         while (System.currentTimeMillis() < deadline) {
            if (aborted.getAsBoolean()) {
               return false;
            }
            Thread.sleep(Math.clamp(deadline - System.currentTimeMillis(), 1, 100));
         }
         return true;
      } catch (InterruptedException _) {
         Thread.currentThread().interrupt();
         return false;
      }
   }

   /** Outcome of one or several attempts. {@code error} is null on success. */
   record Outcome(@Nullable String error, boolean retryable, String responseBody) {
      boolean delivered() {
         return error == null;
      }
   }
}
