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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.reshapr.proxy.events.EventHub;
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

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end HTTP test of MCP events: SSE subscription, resources/read delivery and the publishing tool
 * @author laurent
 */
@QuarkusTest
class EventsEndpointTest {

   private static final String EXPOSITION_ID = "events-exp";

   @Inject
   GatewayRegistry registry;

   @Inject
   EventHub eventHub;

   @TestHTTPResource
   URL baseUrl;

   private static String envelope(String method, Object id, String extraParams) {
      return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":{"
            + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"" + McpSchema.PROTOCOL_VERSION_STATELESS + "\"}"
            + extraParams + "}}";
   }

   @Test
   void subscribeReadAndPublish() throws Exception {
      ServiceEntry service = new ServiceEntry("events-svc", "acme", "Orders", "1.0.0", "ASYNC", List.of(
            new OperationEntry("onOrderCreated", "SEND", "orders.created", "OrderCreated", "OrderCreated"),
            new OperationEntry("createOrder", "RECEIVE", "orders.commands.create", "CreateOrder", "CreateOrder")));
      ConfigurationEntry config = new ConfigurationEntry("events-cfg", "cfg", "kafka://broker:9092", null,
            List.of(), List.of(), null, null, null);
      registry.addExposition(new ExpositionEntry(EXPOSITION_ID, "events", service, config,
            new ArtifactEntry("events-art", "orders.yaml", "orders.yaml", ArtifactEntryType.ASYNC_API_SPEC, true,
                  EventHubFixture.SPEC), List.of()));

      // Discovery advertises resource subscriptions.
      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(envelope("server/discover", 1, ""))
            .post("/mcp/{id}", EXPOSITION_ID)
            .then().statusCode(200).body("result.capabilities.resources.subscribe", equalTo(true));

      // Open the stream.
      HttpClient client = HttpClient.newHttpClient();
      HttpRequest listen = HttpRequest.newBuilder(URI.create(baseUrl + "mcp/" + EXPOSITION_ID))
            .header("Content-Type", "application/json")
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .POST(HttpRequest.BodyPublishers.ofString(envelope("subscriptions/listen", 5,
                  ",\"notifications\":{\"resourceSubscriptions\":[\"events://orderCreated\"]}")))
            .build();
      CompletableFuture<HttpResponse<java.io.InputStream>> future =
            client.sendAsync(listen, HttpResponse.BodyHandlers.ofInputStream());
      HttpResponse<java.io.InputStream> response = future.get(10, TimeUnit.SECONDS);
      assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
      BufferedReader reader = new BufferedReader(new InputStreamReader(response.body()));

      assertEquals("event: message", reader.readLine());
      String ack = reader.readLine();
      assertTrue(ack.contains("notifications/subscriptions/acknowledged"), ack);
      reader.readLine();

      // A message arrives: the stream only carries the URI.
      FakeEventBroker.emit("orders.created", "{\"orderId\":\"42\"}");
      assertEquals("event: message", reader.readLine());
      String updated = reader.readLine();
      assertTrue(updated.contains("notifications/resources/updated") && updated.contains("events://orderCreated"), updated);
      assertTrue(updated.contains("\"io.modelcontextprotocol/subscriptionId\":5"), updated);

      // The payload is delivered by resources/read, once.
      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(envelope("resources/read", 6, ",\"uri\":\"events://orderCreated\""))
            .post("/mcp/{id}", EXPOSITION_ID)
            .then().statusCode(200).body("result.contents[0].text", containsString("42"));
      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(envelope("resources/read", 7, ",\"uri\":\"events://orderCreated\""))
            .post("/mcp/{id}", EXPOSITION_ID)
            .then().statusCode(200).body("result.contents[0].text", containsString("\"events\":[]"));

      // The receive operation is a tool that publishes.
      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(envelope("tools/call", 8, ",\"name\":\"createOrder\",\"arguments\":{\"customerId\":\"c1\"}"))
            .post("/mcp/{id}", EXPOSITION_ID)
            .then().statusCode(200).body("result.isError", equalTo(false));
      assertEquals(List.of("orders.commands.create={\"customerId\":\"c1\"}"), FakeEventBroker.PUBLISHED);

      response.body().close();
   }

   @Test
   void eventsExtensionDiscoveryAndList() {
      ServiceEntry service = new ServiceEntry("events-svc2", "acme", "Orders", "1.0.0", "ASYNC", List.of(
            new OperationEntry("onOrderCreated", "SEND", "orders.created", "OrderCreated", "OrderCreated"),
            new OperationEntry("createOrder", "RECEIVE", "orders.commands.create", "CreateOrder", "CreateOrder")));
      ConfigurationEntry config = new ConfigurationEntry("events-cfg2", "cfg", "kafka://broker:9092", null,
            List.of(), List.of(), null, null, null);
      registry.addExposition(new ExpositionEntry("events-exp2", "events2", service, config,
            new ArtifactEntry("events-art2", "orders.yaml", "orders.yaml", ArtifactEntryType.ASYNC_API_SPEC, true,
                  EventHubFixture.SPEC), List.of()));

      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(envelope("server/discover", 1, ""))
            .post("/mcp/{id}", "events-exp2")
            .then().statusCode(200)
            .body("result.capabilities.extensions.'io.modelcontextprotocol/events'.listChanged", equalTo(false));

      // Only the send channel is an event type; arguments are the scalar payload properties.
      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(envelope("events/list", 2, ""))
            .post("/mcp/{id}", "events-exp2")
            .then().statusCode(200)
            .body("result.resultType", equalTo("complete"))
            .body("result.events.size()", equalTo(1))
            .body("result.events[0].name", equalTo("orderCreated"))
            .body("result.events[0].delivery", equalTo(List.of("poll", "push", "webhook")))
            .body("result.events[0].inputSchema.properties.org.type", equalTo("string"))
            .body("result.events[0].inputSchema.additionalProperties", equalTo(false))
            .body("result.events[0].payloadSchema.properties.orderId.type", equalTo("string"));

      // Legacy dialect (no stateless envelope) does not offer the extension.
      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_SESSION_ID, "some-session")
            .body("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"events/list\"}")
            .post("/mcp/{id}", "events-exp2")
            .then().body("error.code", equalTo(McpSchema.ErrorCodes.METHOD_NOT_FOUND));
   }

   @Test
   void argumentsAreValidatedAgainstInputSchema() {
      var converter = new AsyncAPIMcpEventConverter(
            new ExpositionEntry("events-exp", "events", null, null, null, List.of()),
            null, new ObjectMapper(), null, false);
      var type = new McpEventsSchema.EventType("orderCreated", "d", List.of("poll"),
            converter.getInputSchemaNode((ObjectNode) new ObjectMapper()
                  .valueToTree(Map.of("properties", Map.of(
                        "org", Map.of("type", "string"),
                        "nested", Map.of("type", "object"))))), null);
      AsyncAPIMcpEventConverter.validateArguments(type, Map.of("org", "foobar"));
      assertThrows(IllegalArgumentException.class, () -> AsyncAPIMcpEventConverter.validateArguments(type, Map.of("org", 1)));
      assertThrows(IllegalArgumentException.class, () -> AsyncAPIMcpEventConverter.validateArguments(type, Map.of("nested", "x")));
      assertThrows(IllegalArgumentException.class, () -> AsyncAPIMcpEventConverter.validateArguments(type, Map.of("other", "x")));
   }

   private static String pollBody(int id, String extra) {
      return envelope("events/poll", id, ",\"name\":\"orderCreated\"" + extra);
   }

   @Test
   void eventsPollIsStatelessAndFiltersByArguments() {
      ServiceEntry service = new ServiceEntry("events-svc3", "acme", "Orders", "1.0.0", "ASYNC", List.of(
            new OperationEntry("onOrderCreated", "SEND", "orders.created", "OrderCreated", "OrderCreated")));
      ConfigurationEntry config = new ConfigurationEntry("events-cfg3", "cfg", "kafka://broker:9092?filter=json:$.org!=hidden",
            null, List.of(), List.of(), null, null, null);
      registry.addExposition(new ExpositionEntry("events-exp3", "events3", service, config,
            new ArtifactEntry("events-art3", "orders.yaml", "orders.yaml", ArtifactEntryType.ASYNC_API_SPEC, true,
                  EventHubFixture.SPEC), List.of()));
      FakeEventBroker.LOG.put("orders.created", new java.util.concurrent.CopyOnWriteArrayList<>());

      // A null cursor starts from now: no event, a cursor for later.
      String cursor = given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(pollBody(1, ",\"cursor\":null"))
            .post("/mcp/{id}", "events-exp3")
            .then().statusCode(200)
            .body("result.events.size()", equalTo(0))
            .body("result.truncated", equalTo(false))
            .extract().path("result.cursor");

      for (String payload : List.of("{\"orderId\":\"1\",\"org\":\"foobar\"}", "{\"orderId\":\"2\",\"org\":\"other\"}",
            "{\"orderId\":\"3\",\"org\":\"hidden\"}", "{\"orderId\":\"4\",\"org\":\"foobar\"}")) {
         FakeEventBroker.LOG.get("orders.created").add(new EventMessage(0, 1000, null, Map.of(), payload));
      }

      // Arguments AND the endpoint filter select events; the cursor moves past skipped ones.
      cursor = given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(pollBody(2, ",\"arguments\":{\"org\":\"foobar\"},\"maxEvents\":1,\"cursor\":\"" + cursor + "\""))
            .post("/mcp/{id}", "events-exp3")
            .then().statusCode(200)
            .body("result.events.size()", equalTo(1))
            .body("result.events[0].eventId", equalTo("orders.created-0-0"))
            .body("result.events[0].data.orderId", equalTo("1"))
            .body("result.hasMore", equalTo(true))
            .extract().path("result.cursor");

      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(pollBody(3, ",\"arguments\":{\"org\":\"foobar\"},\"cursor\":\"" + cursor + "\""))
            .post("/mcp/{id}", "events-exp3")
            .then().statusCode(200)
            .body("result.events.size()", equalTo(1))
            .body("result.events[0].eventId", equalTo("orders.created-0-3"))
            .body("result.hasMore", equalTo(false));

      // Errors: unknown event, bad argument, bad cursor.
      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(envelope("events/poll", 4, ",\"name\":\"nope\""))
            .post("/mcp/{id}", "events-exp3")
            .then().body("error.code", equalTo(McpEventsSchema.ErrorCodes.EVENT_NOT_FOUND))
            .body("error.data.kind", equalTo("event"));
      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(pollBody(5, ",\"arguments\":{\"bogus\":\"x\"}"))
            .post("/mcp/{id}", "events-exp3")
            .then().body("error.code", equalTo(McpSchema.ErrorCodes.INVALID_PARAMS));
      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(pollBody(6, ",\"cursor\":\"garbage\""))
            .post("/mcp/{id}", "events-exp3")
            .then().body("error.code", equalTo(McpSchema.ErrorCodes.INVALID_PARAMS));
   }

   private List<String> openStream(String exposition, int id, String extra, List<String> lines) throws Exception {
      HttpRequest stream = HttpRequest.newBuilder(URI.create(baseUrl + "mcp/" + exposition))
            .header("Content-Type", "application/json")
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .header(McpSchema.HEADER_METHOD, "events/stream").header(McpSchema.HEADER_NAME, "orderCreated")
            .POST(HttpRequest.BodyPublishers.ofString(envelope("events/stream", id, ",\"name\":\"orderCreated\"" + extra)))
            .build();
      HttpResponse<java.io.InputStream> response = HttpClient.newHttpClient()
            .sendAsync(stream, HttpResponse.BodyHandlers.ofInputStream()).get(10, TimeUnit.SECONDS);
      Thread.ofVirtual().start(() -> {
         try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body()))) {
            String line;
            while ((line = reader.readLine()) != null) {
               if (line.startsWith("data:")) {
                  lines.add(line);
               }
            }
         } catch (Exception e) {
            // closed
         }
      });
      return lines;
   }

   private static void await(List<String> lines, String fragment) throws InterruptedException {
      for (int i = 0; i < 100; i++) {
         if (lines.stream().anyMatch(l -> l.contains(fragment))) {
            return;
         }
         Thread.sleep(100);
      }
      fail("Not received: " + fragment + " in " + lines);
   }

   @Test
   void eventsStreamDeliversResumesAndBeats() throws Exception {
      ServiceEntry service = new ServiceEntry("events-svc4", "acme", "Orders", "1.0.0", "ASYNC", List.of(
            new OperationEntry("onOrderCreated", "SEND", "orders.created", "OrderCreated", "OrderCreated")));
      ConfigurationEntry config = new ConfigurationEntry("events-cfg4", "cfg", "kafka://broker:9092", null,
            List.of(), List.of(), null, null, null);
      registry.addExposition(new ExpositionEntry("events-exp4", "events4", service, config,
            new ArtifactEntry("events-art4", "orders.yaml", "orders.yaml", ArtifactEntryType.ASYNC_API_SPEC, true,
                  EventHubFixture.SPEC), List.of()));
      FakeEventBroker.LOG.put("orders.created", new java.util.concurrent.CopyOnWriteArrayList<>());

      List<String> lines = new java.util.concurrent.CopyOnWriteArrayList<>();
      openStream("events-exp4", 11, ",\"arguments\":{\"org\":\"foobar\"},\"heartbeatMs\":1000", lines);
      await(lines, "notifications/events/active");
      assertTrue(lines.get(0).contains("\"heartbeatMs\":1000"), lines.get(0));
      assertTrue(lines.get(0).contains("\"io.modelcontextprotocol/subscriptionId\":11"), lines.get(0));

      var log = FakeEventBroker.LOG.get("orders.created");
      log.add(new EventMessage(0, 1000, null, java.util.Map.of(), "{\"orderId\":\"1\",\"org\":\"other\"}"));
      log.add(new EventMessage(0, 1000, null, java.util.Map.of(), "{\"orderId\":\"2\",\"org\":\"foobar\"}"));
      FakeEventBroker.emit("orders.created", "wake");
      await(lines, "\"eventId\":\"orders.created-0-1\"");
      assertTrue(lines.stream().noneMatch(l -> l.contains("orders.created-0-0")), "filtered event leaked: " + lines);
      await(lines, "notifications/events/heartbeat");

      // Resume from a cursor: only what follows is replayed.
      String eventLine = lines.stream().filter(l -> l.contains("events/event")).findFirst().orElseThrow();
      String cursor = eventLine.replaceAll(".*\"cursor\":\"([^\"]+)\".*", "$1");
      log.add(new EventMessage(0, 2000, null, java.util.Map.of(), "{\"orderId\":\"3\",\"org\":\"foobar\"}"));
      List<String> resumed = new java.util.concurrent.CopyOnWriteArrayList<>();
      openStream("events-exp4", 12, ",\"arguments\":{\"org\":\"foobar\"},\"cursor\":\"" + cursor + "\"", resumed);
      await(resumed, "\"eventId\":\"orders.created-0-2\"");
      assertTrue(resumed.stream().noneMatch(l -> l.contains("orders.created-0-1")), resumed.toString());

      // notifications/cancelled closes the stream of that request, silently.
      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":12}}")
            .post("/mcp/{id}", "events-exp4")
            .then().statusCode(202);
      assertFalse(eventHub.cancel("events-exp4", "anonymous", "12"), "stream 12 should already be cancelled");
      Thread.sleep(2000);
      assertTrue(resumed.stream().noneMatch(l -> l.contains("terminated") || l.contains("\"resultType\"")), resumed.toString());
      assertTrue(eventHub.cancel("events-exp4", "anonymous", "11"), "stream 11 is still open");

      // Errors surface before any stream is opened.
      given().contentType(ContentType.JSON)
            .header(McpSchema.HEADER_PROTOCOL_VERSION, McpSchema.PROTOCOL_VERSION_STATELESS)
            .body(envelope("events/stream", 13, ",\"name\":\"nope\""))
            .post("/mcp/{id}", "events-exp4")
            .then().body("error.code", equalTo(McpEventsSchema.ErrorCodes.EVENT_NOT_FOUND));
   }
}
