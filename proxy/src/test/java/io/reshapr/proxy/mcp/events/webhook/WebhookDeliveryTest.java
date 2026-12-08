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

import io.reshapr.proxy.audit.RecordingAuditExporter;
import io.reshapr.proxy.events.EventHubFixture;
import io.reshapr.proxy.events.EventMessage;
import io.reshapr.proxy.events.FakeEventBroker;
import io.reshapr.proxy.mcp.McpSchema;
import io.reshapr.proxy.registry.ArtifactEntry;
import io.reshapr.proxy.registry.ArtifactEntryType;
import io.reshapr.proxy.registry.ConfigurationEntry;
import io.reshapr.proxy.registry.ExpositionEntry;
import io.reshapr.proxy.registry.GatewayRegistry;
import io.reshapr.proxy.registry.OperationEntry;
import io.reshapr.proxy.registry.ServiceEntry;
import io.reshapr.proxy.registry.ToolExposureMode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end test of the webhook delivery mode of MCP events, against a local HTTP receiver.
 * @author laurent
 */
@QuarkusTest
@TestProfile(WebhookDeliveryTest.Profile.class)
class WebhookDeliveryTest {

   public static class Profile implements QuarkusTestProfile {
      @Override
      public Map<String, String> getConfigOverrides() {
         return Map.of(
               "reshapr.gateway.events.webhook.allow-insecure", "true",
               "reshapr.gateway.events.webhook.ttl.min", "1000",
               "reshapr.gateway.events.webhook.retry-base", "50",
               "reshapr.gateway.events.webhook.max-attempts", "3",
               "reshapr.gateway.events.webhook.suspend-after", "2",
               "reshapr.gateway.events.webhook.max-subscriptions", "1");
      }
   }

   private static final String SECRET = "whsec_" + Base64.getEncoder().encodeToString(new byte[32]);
   private static final String API_KEY = "webhook-key";
   private static final ObjectMapper MAPPER = new ObjectMapper();

   @Inject
   GatewayRegistry registry;

   @Inject
   WebhookRegistry webhooks;

   @Inject
   RecordingAuditExporter auditExporter;

   private HttpServer receiver;
   private String url;
   private final BlockingQueue<Delivery> events = new LinkedBlockingQueue<>();
   private final List<Delivery> controls = new CopyOnWriteArrayList<>();
   private final AtomicInteger failures = new AtomicInteger();
   private volatile boolean echoChallenge = true;

   record Delivery(String body, Map<String, String> headers) {
      JsonNode json() throws Exception {
         return MAPPER.readTree(body);
      }
   }

   @BeforeEach
   void setUp() throws Exception {
      FakeEventBroker.LOG.put("orders.created", new CopyOnWriteArrayList<>());
      receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      receiver.createContext("/hook", exchange -> {
         String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
         Map<String, String> headers = new java.util.HashMap<>();
         exchange.getRequestHeaders().forEach((name, values) -> headers.put(name.toLowerCase(), values.getFirst()));
         JsonNode json = MAPPER.readTree(body);
         int status = 200;
         byte[] answer = new byte[0];
         if (json.has("type")) {
            controls.add(new Delivery(body, headers));
            if ("verification".equals(json.get("type").asText()) && echoChallenge) {
               answer = ("{\"challenge\":\"" + json.get("challenge").asText() + "\"}").getBytes(StandardCharsets.UTF_8);
            }
         } else {
            events.add(new Delivery(body, headers));
            if (failures.getAndDecrement() > 0) {
               status = 500;
            }
         }
         exchange.sendResponseHeaders(status, answer.length == 0 ? -1 : answer.length);
         if (answer.length > 0) {
            exchange.getResponseBody().write(answer);
         }
         exchange.close();
      });
      receiver.start();
      url = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook";
   }

   @AfterEach
   void tearDown() {
      receiver.stop(0);
   }

   private void expose(String id, String apiKey) {
      expose(id, apiKey, false);
   }

   private void expose(String id, String apiKey, boolean audit) {
      ServiceEntry service = new ServiceEntry(id + "-svc", "acme", "Orders", "1.0.0", "ASYNC", List.of(
            new OperationEntry("onOrderCreated", "SEND", "orders.created", "OrderCreated", "OrderCreated"),
            new OperationEntry("createOrder", "RECEIVE", "orders.commands.create", "CreateOrder", "CreateOrder")));
      ConfigurationEntry config = new ConfigurationEntry(id + "-cfg", "cfg", "kafka://broker:9092", null,
            List.of(), List.of(), apiKey, null, null, audit, null, null, ToolExposureMode.TOOLS);
      registry.addExposition(new ExpositionEntry(id, id, service, config,
            new ArtifactEntry(id + "-art", "orders.yaml", "orders.yaml", ArtifactEntryType.ASYNC_API_SPEC, true,
                  EventHubFixture.SPEC), List.of()));
   }

   private ValidatableResponse call(String exposition, String apiKey, String method, String params) {
      var request = given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .header("Mcp-Method", method);
      var named = java.util.regex.Pattern.compile("\"name\":\"(\\w+)\"").matcher(params);
      if (named.find()) {
         request = request.header("Mcp-Name", named.group(1));
      }
      if (apiKey != null) {
         request = request.header("x-reshapr-key", apiKey);
      }
      return request.body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":{"
                  + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"" + McpSchema.PROTOCOL_VERSION_STATELESS + "\"},"
                  + params + "}}")
            .post("/mcp/{id}", exposition).then();
   }

   private String subscribeParams(String secret, String extra) {
      return "\"name\":\"orderCreated\",\"delivery\":{\"mode\":\"webhook\",\"url\":\"" + url + "\",\"secret\":\""
            + secret + "\"}" + extra;
   }

   private static void append(String payload) {
      FakeEventBroker.LOG.get("orders.created").add(new EventMessage(0, 1000, null, Map.of(), payload));
      FakeEventBroker.emit("orders.created", "wake");
   }

   private Delivery next() throws Exception {
      Delivery delivery = events.poll(10, TimeUnit.SECONDS);
      assertNotNull(delivery, "no webhook delivery received");
      return delivery;
   }

   @Test
   void subscribeAndUnsubscribeAreAudited() {
      expose("wh-audit", API_KEY, true);
      auditExporter.clear();

      call("wh-audit", API_KEY, "events/subscribe", subscribeParams(SECRET, "")).statusCode(200);
      LogRecordData subscribed = auditExporter.awaitAuditRecord("orderCreated");
      assertNull(RecordingAuditExporter.attribute(subscribed, "mcp.error.code"));

      auditExporter.clear();
      call("wh-audit", API_KEY, "events/unsubscribe", subscribeParams(SECRET, "")).statusCode(200);
      auditExporter.awaitAuditRecord("orderCreated");

      // A failed call is audited with its error code.
      auditExporter.clear();
      call("wh-audit", API_KEY, "events/unsubscribe", subscribeParams(SECRET, "")).statusCode(200);
      LogRecordData failed = auditExporter.awaitAuditRecord("orderCreated");
      assertEquals("-32023", RecordingAuditExporter.attribute(failed, "mcp.error.code"));
   }

   @Test
   void eventTypesAdvertiseWebhook() {
      expose("wh-list", API_KEY);
      call("wh-list", API_KEY, "events/list", "\"x\":1")
            .statusCode(200)
            .body("result.events.find { it.name == 'orderCreated' }.delivery", hasItem("webhook"));
   }

   @Test
   void deliversSignedEventsUntilUnsubscribed() throws Exception {
      expose("wh-main", API_KEY);
      String id = call("wh-main", API_KEY, "events/subscribe", subscribeParams(SECRET, ",\"arguments\":{\"org\":\"foobar\"}"))
            .statusCode(200)
            .body("result.resultType", equalTo("complete"))
            .body("result.id", notNullValue())
            .body("result.refreshBefore", notNullValue())
            .body("result.cursor", notNullValue())
            .body("result.truncated", equalTo(false))
            .body("result.deliveryStatus", equalTo(null))
            .extract().path("result.id");

      // The endpoint was challenged before any delivery, with a signed control envelope.
      assertEquals(1, controls.size());
      Delivery challenge = controls.getFirst();
      assertEquals(id, challenge.headers().get("x-mcp-subscription-id"));
      assertTrue(challenge.headers().get("webhook-id").startsWith("msg_verification_"));

      append("{\"orderId\":\"1\",\"org\":\"other\"}");
      append("{\"orderId\":\"2\",\"org\":\"foobar\"}");
      Delivery delivery = next();
      JsonNode body = delivery.json();
      assertEquals("orderCreated", body.get("name").asText());
      assertEquals("2", body.get("data").get("orderId").asText());
      assertEquals(id, delivery.headers().get("x-mcp-subscription-id"));
      String messageId = delivery.headers().get("webhook-id");
      long timestamp = Long.parseLong(delivery.headers().get("webhook-timestamp"));
      assertEquals(WebhookSigner.sign(SECRET, messageId, timestamp, delivery.body()),
            delivery.headers().get("webhook-signature"));
      assertNull(events.poll(500, TimeUnit.MILLISECONDS), "the event for another org must be filtered out");

      // A refresh with the same key keeps the subscription and reports how delivery goes.
      call("wh-main", API_KEY, "events/subscribe", subscribeParams(SECRET, ",\"arguments\":{\"org\":\"foobar\"}"))
            .statusCode(200)
            .body("result.id", equalTo(id))
            .body("result.deliveryStatus.active", equalTo(true))
            .body("result.deliveryStatus.lastDeliveryAt", notNullValue());
      assertEquals(1, webhooks.size());
      assertEquals(1, controls.size(), "the endpoint is verified once per user and url");

      call("wh-main", API_KEY, "events/unsubscribe",
            "\"name\":\"orderCreated\",\"arguments\":{\"org\":\"foobar\"},\"delivery\":{\"url\":\"" + url + "\"}")
            .statusCode(200).body("result.resultType", equalTo("complete"));
      call("wh-main", API_KEY, "events/unsubscribe",
            "\"name\":\"orderCreated\",\"arguments\":{\"org\":\"foobar\"},\"delivery\":{\"url\":\"" + url + "\"}")
            .body("error.code", equalTo(-32023)).body("error.data.kind", equalTo("subscription"));
      assertEquals(0, webhooks.size());

      append("{\"orderId\":\"3\",\"org\":\"foobar\"}");
      assertNull(events.poll(1, TimeUnit.SECONDS), "nothing is delivered after unsubscribe");
   }

   @Test
   void retriesWithTheSameMessageIdAndFreshSignature() throws Exception {
      expose("wh-retry", API_KEY);
      call("wh-retry", API_KEY, "events/subscribe", subscribeParams(SECRET, "")).statusCode(200);
      failures.set(1);
      append("{\"orderId\":\"7\"}");
      Delivery first = next();
      Delivery retry = next();
      assertEquals(first.headers().get("webhook-id"), retry.headers().get("webhook-id"));
      assertEquals(first.body(), retry.body());
      assertEquals(WebhookSigner.sign(SECRET, retry.headers().get("webhook-id"),
                  Long.parseLong(retry.headers().get("webhook-timestamp")), retry.body()),
            retry.headers().get("webhook-signature"));
      call("wh-retry", API_KEY, "events/unsubscribe", "\"name\":\"orderCreated\",\"delivery\":{\"url\":\"" + url + "\"}")
            .statusCode(200);
   }

   @Test
   void refreshAfterSuspensionReportsFailureAndReplaysAbandonedEvents() throws Exception {
      expose("wh-susp", API_KEY);
      String params = subscribeParams(SECRET, "");
      call("wh-susp", API_KEY, "events/subscribe", params).statusCode(200);

      failures.set(Integer.MAX_VALUE);
      append("{\"orderId\":\"1\"}");
      append("{\"orderId\":\"2\"}");

      // Refreshes keep reporting a running subscription until the suspension kicks in.
      long deadline = System.currentTimeMillis() + 15000;
      io.restassured.response.ValidatableResponse refresh;
      do {
         Thread.sleep(200);
         refresh = call("wh-susp", API_KEY, "events/subscribe", params).statusCode(200);
      } while (refresh.extract().path("result.deliveryStatus.active").equals(true)
            && System.currentTimeMillis() < deadline);

      // The failure is reported on the very refresh that restarts delivery, and the cursor does not skip events.
      refresh.body("result.deliveryStatus.active", equalTo(false))
            .body("result.deliveryStatus.lastError", notNullValue())
            .body("result.deliveryStatus.failedSince", notNullValue());

      failures.set(0);
      events.clear();
      assertEquals("1", next().json().get("data").get("orderId").asText());
      assertEquals("2", next().json().get("data").get("orderId").asText());

      call("wh-susp", API_KEY, "events/subscribe", params).statusCode(200)
            .body("result.deliveryStatus.active", equalTo(true))
            .body("result.deliveryStatus.lastError", equalTo(null));
      call("wh-susp", API_KEY, "events/unsubscribe", "\"name\":\"orderCreated\",\"delivery\":{\"url\":\"" + url + "\"}")
            .statusCode(200);
   }

   @Test
   void fullExpositionIsRefusedBeforeAnyVerificationRequest() {
      expose("wh-full", API_KEY);
      call("wh-full", API_KEY, "events/subscribe", subscribeParams(SECRET, "")).statusCode(200);
      assertEquals(1, controls.size());

      String other = url;
      url = other + "?other=1";
      try {
         call("wh-full", API_KEY, "events/subscribe", subscribeParams(SECRET, "")).body("error.code", equalTo(-32025));
      } finally {
         url = other;
      }
      assertEquals(1, controls.size(), "no verification request is sent when the exposition is full");
      call("wh-full", API_KEY, "events/unsubscribe", "\"name\":\"orderCreated\",\"delivery\":{\"url\":\"" + url + "\"}")
            .statusCode(200);
   }

   @Test
   void concurrentUnsubscribeLeavesNoOrphanStream() throws Exception {
      expose("wh-race", API_KEY);
      String params = subscribeParams(SECRET, "");
      String unsubscribe = "\"name\":\"orderCreated\",\"delivery\":{\"url\":\"" + url + "\"}";
      try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
         for (int i = 0; i < 15; i++) {
            var subscribing = executor.submit(() -> call("wh-race", API_KEY, "events/subscribe", params));
            var unsubscribing = executor.submit(() -> {
               Thread.sleep(ThreadLocalRandomHolder.next());
               return call("wh-race", API_KEY, "events/unsubscribe", unsubscribe);
            });
            subscribing.get(20, TimeUnit.SECONDS);
            unsubscribing.get(20, TimeUnit.SECONDS);
            call("wh-race", API_KEY, "events/unsubscribe", unsubscribe);
            assertEquals(0, webhooks.size());
         }
      }
      // An orphaned stream would still deliver to the endpoint.
      events.clear();
      append("{\"orderId\":\"race\"}");
      assertNull(events.poll(1, TimeUnit.SECONDS), "no stream may survive the unsubscribe");
   }

   private static final class ThreadLocalRandomHolder {
      static long next() {
         return java.util.concurrent.ThreadLocalRandom.current().nextLong(0, 30);
      }
   }

   @Test
   void rejectsInvalidRequests() {
      expose("wh-bad", API_KEY);
      expose("wh-open", null);

      // No user id: an exposition without authentication cannot offer webhook.
      call("wh-open", null, "events/subscribe", subscribeParams(SECRET, "")).body("error.code", equalTo(-32024));
      // A ttlMs that is not an integer is rejected instead of silently granting the longest TTL.
      call("wh-bad", API_KEY, "events/subscribe", subscribeParams(SECRET, ",\"ttlMs\":\"not-a-number\""))
            .body("error.code", equalTo(-32602));
      call("wh-bad", API_KEY, "events/subscribe", subscribeParams(SECRET, ",\"ttlMs\":1.5"))
            .body("error.code", equalTo(-32602));
      assertEquals(0, webhooks.size());
      // The secret must be a Standard Webhooks one.
      call("wh-bad", API_KEY, "events/subscribe", subscribeParams("not-a-secret", "")).body("error.code", equalTo(-32602));
      // Unknown event, bad arguments.
      call("wh-bad", API_KEY, "events/subscribe", "\"name\":\"nope\",\"delivery\":{\"url\":\"" + url + "\",\"secret\":\""
            + SECRET + "\"}").body("error.code", equalTo(-32023));
      call("wh-bad", API_KEY, "events/subscribe", subscribeParams(SECRET, ",\"arguments\":{\"unknown\":1}"))
            .body("error.code", equalTo(-32602));
      // An endpoint that does not echo the challenge is refused, without leaking what it answered.
      echoChallenge = false;
      call("wh-bad", API_KEY, "events/subscribe", subscribeParams(SECRET, ""))
            .body("error.code", equalTo(-32027)).body("error.data.reason", equalTo("challenge_failed"));
      assertEquals(0, webhooks.size());
   }

   @Test
   void expiresWhenNotRefreshed() throws Exception {
      expose("wh-ttl", API_KEY);
      call("wh-ttl", API_KEY, "events/subscribe", subscribeParams(SECRET, ",\"ttlMs\":null"))
            .statusCode(200).body("result.refreshBefore", notNullValue());
      assertEquals(1, webhooks.size());
      call("wh-ttl", API_KEY, "events/unsubscribe", "\"name\":\"orderCreated\",\"delivery\":{\"url\":\"" + url + "\"}");

      // A short TTL: the subscription lapses by itself.
      call("wh-ttl", API_KEY, "events/subscribe", subscribeParams(SECRET, ",\"ttlMs\":1000")).statusCode(200);
      assertEquals(1, webhooks.size());
      long deadline = System.currentTimeMillis() + 8000;
      while (webhooks.size() > 0 && System.currentTimeMillis() < deadline) {
         Thread.sleep(100);
      }
      assertEquals(0, webhooks.size());
      append("{\"orderId\":\"9\"}");
      assertNull(events.poll(1, TimeUnit.SECONDS));
   }
}
