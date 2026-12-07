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

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.List;
import java.util.Optional;

/**
 * Settings of the MCP Events webhook delivery mode ({@code reshapr.gateway.events.webhook.*}).
 * @author laurent
 */
@ApplicationScoped
public class WebhookSettings {

   private final boolean enabled;
   private final long defaultTtlMs;
   private final long minTtlMs;
   private final long maxTtlMs;
   private final int maxSubscriptions;
   private final boolean allowInsecure;
   private final long timeoutMs;
   private final int maxAttempts;
   private final long retryBaseMs;
   private final int suspendAfter;
   private final List<String> verifiedUrls;

   /**
    * Creates a new instance of {@link WebhookSettings} from the configuration.
    * @param enabled Whether {@code webhook} is offered as a delivery mode.
    * @param defaultTtlMs TTL granted when the client does not suggest one.
    * @param minTtlMs Floor protecting the gateway from refresh storms: shorter suggestions are clamped up.
    * @param maxTtlMs Ceiling of the granted TTL. No-expiry subscriptions are never granted.
    * @param maxSubscriptions Maximum number of webhook subscriptions per exposition.
    * @param allowInsecure Development switch: accept {@code http} callback URLs and non globally routable addresses.
    * @param timeoutMs How long to wait for the endpoint to answer a POST.
    * @param maxAttempts Delivery attempts of an event (first try included) before it is abandoned.
    * @param retryBaseMs Delay before the first retry, doubled after each failed attempt.
    * @param suspendAfter Consecutive abandoned events after which delivery is suspended until the next refresh.
    * @param verifiedUrls URL prefixes considered verified without the challenge handshake (allowlist).
    */
   @Inject
   public WebhookSettings(
         @ConfigProperty(name = "reshapr.gateway.events.webhook.enabled", defaultValue = "true") boolean enabled,
         @ConfigProperty(name = "reshapr.gateway.events.webhook.ttl.default", defaultValue = "3600000") long defaultTtlMs,
         @ConfigProperty(name = "reshapr.gateway.events.webhook.ttl.min", defaultValue = "30000") long minTtlMs,
         @ConfigProperty(name = "reshapr.gateway.events.webhook.ttl.max", defaultValue = "86400000") long maxTtlMs,
         @ConfigProperty(name = "reshapr.gateway.events.webhook.max-subscriptions", defaultValue = "100") int maxSubscriptions,
         @ConfigProperty(name = "reshapr.gateway.events.webhook.allow-insecure", defaultValue = "false") boolean allowInsecure,
         @ConfigProperty(name = "reshapr.gateway.events.webhook.timeout", defaultValue = "5000") long timeoutMs,
         @ConfigProperty(name = "reshapr.gateway.events.webhook.max-attempts", defaultValue = "4") int maxAttempts,
         @ConfigProperty(name = "reshapr.gateway.events.webhook.retry-base", defaultValue = "1000") long retryBaseMs,
         @ConfigProperty(name = "reshapr.gateway.events.webhook.suspend-after", defaultValue = "20") int suspendAfter,
         @ConfigProperty(name = "reshapr.gateway.events.webhook.verified-urls") Optional<List<String>> verifiedUrls) {
      this.enabled = enabled;
      this.defaultTtlMs = defaultTtlMs;
      this.minTtlMs = minTtlMs;
      this.maxTtlMs = maxTtlMs;
      this.maxSubscriptions = maxSubscriptions;
      this.allowInsecure = allowInsecure;
      this.timeoutMs = timeoutMs;
      this.maxAttempts = maxAttempts;
      this.retryBaseMs = retryBaseMs;
      this.suspendAfter = suspendAfter;
      this.verifiedUrls = verifiedUrls.orElse(List.of()).stream().filter(url -> !url.isBlank()).toList();
   }

   public boolean enabled() {
      return enabled;
   }

   public long defaultTtlMs() {
      return defaultTtlMs;
   }

   public long minTtlMs() {
      return minTtlMs;
   }

   public long maxTtlMs() {
      return maxTtlMs;
   }

   public int maxSubscriptions() {
      return maxSubscriptions;
   }

   public boolean allowInsecure() {
      return allowInsecure;
   }

   public long timeoutMs() {
      return timeoutMs;
   }

   public int maxAttempts() {
      return maxAttempts;
   }

   public long retryBaseMs() {
      return retryBaseMs;
   }

   public int suspendAfter() {
      return suspendAfter;
   }

   public List<String> verifiedUrls() {
      return verifiedUrls;
   }
}
