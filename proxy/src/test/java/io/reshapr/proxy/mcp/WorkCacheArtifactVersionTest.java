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
package io.reshapr.proxy.mcp;

import io.reshapr.proxy.mcp.converters.AsyncAPIMcpToolConverter;
import io.reshapr.proxy.mcp.converters.GraphQLMcpToolConverter;
import io.reshapr.proxy.mcp.converters.GrpcMcpToolConverter;
import io.reshapr.proxy.mcp.converters.McpToolConverter;
import io.reshapr.proxy.mcp.converters.OpenAPIMcpToolConverter;
import io.reshapr.proxy.mcp.converters.ReshaprCustomToolsMcpToolConverter;
import io.reshapr.proxy.mcp.events.AsyncAPIChannels;
import io.reshapr.proxy.mcp.filters.ToolsOutputFiltersApplier;
import io.reshapr.proxy.proxy.BackendResponse;
import io.reshapr.proxy.proxy.ProxyService;
import io.reshapr.proxy.registry.ArtifactEntry;
import io.reshapr.proxy.registry.ArtifactEntryType;
import io.reshapr.proxy.registry.ConfigurationEntry;
import io.reshapr.proxy.registry.ExpositionEntry;
import io.reshapr.proxy.registry.GatewayRegistry;
import io.reshapr.proxy.registry.OperationEntry;
import io.reshapr.proxy.registry.ServiceEntry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An artifact keeps its id when its content is updated: a call started before the update may still fill the
 * {@link WorkCache} from the previous content after the invalidation. That must never leak to later calls.
 * @author laurent
 */
class WorkCacheArtifactVersionTest {

   private static final String ID = "artifact";
   private static final ConfigurationEntry CONFIGURATION = new ConfigurationEntry("1", "default",
         "http://backend.example.com", null, null, null, null, null, null);

   private final ObjectMapper mapper = new ObjectMapper();

   /** Reads something derived from an artifact, through the given cache. */
   private interface Reader {
      String read(ArtifactEntry artifact, WorkCache cache) throws Exception;
   }

   /** The content template must hold a VERSION placeholder that ends up in what the reader returns. */
   private static void assertLateWriteIsNotServed(ArtifactEntryType type, String template, Reader reader) throws Exception {
      assertLateWriteIsNotServed(artifact(type, template.replace("VERSION", "v1")),
            artifact(type, template.replace("VERSION", "v2")), reader);
   }

   private static void assertLateWriteIsNotServed(ArtifactEntry before, ArtifactEntry after, Reader reader) throws Exception {
      WorkCache cache = new WorkCache(1000);
      cache.invalidateMajor(ID);
      // An in-flight call holding the previous artifact fills the cache after the invalidation.
      String stale = reader.read(before, cache);
      assertTrue(stale.contains("v1"), stale);

      String fresh = reader.read(after, cache);
      assertEquals(reader.read(after, new WorkCache(1000)), fresh);
      assertTrue(fresh.contains("v2"), fresh);
   }

   private static ArtifactEntry artifact(ArtifactEntryType type, String content) {
      return new ArtifactEntry(ID, "artifact.yaml", null, type, false, content);
   }

   private static ExpositionEntry exposition(String type, OperationEntry operation, ArtifactEntry main, List<ArtifactEntry> attached) {
      return new ExpositionEntry("1", "default",
            new ServiceEntry("svc", "acme", "Greeter", "1.0", type, List.of(operation)), CONFIGURATION, main, attached);
   }

   private static OperationEntry operation(String name) {
      return new OperationEntry(name, "GET", null, null, null);
   }

   private String describe(McpToolConverter converter, OperationEntry operation) throws Exception {
      return converter.getToolDescription(operation) + mapper.writeValueAsString(converter.getInputSchema(operation));
   }

   @Test
   void invalidateMajorEvictsAllTheVersionsOfAnArtifact() {
      WorkCache cache = new WorkCache(1000);
      ArtifactEntry before = artifact(ArtifactEntryType.RESHAPR_PROMPTS, "v1");
      ArtifactEntry after = artifact(ArtifactEntryType.RESHAPR_PROMPTS, "v2");
      cache.set(before, "minor", "one");
      cache.set(after, "minor", "two");
      assertEquals("one", cache.get(before, "minor"));
      assertEquals("two", cache.get(after, "minor"));

      cache.invalidateMajor(ID);

      assertNull(cache.get(before, "minor"));
      assertNull(cache.get(after, "minor"));
   }

   @Test
   void digestOnlyDependsOnContent() {
      ArtifactEntry artifact = artifact(ArtifactEntryType.RESHAPR_PROMPTS, "v1");
      assertEquals(artifact, new ArtifactEntry(ID, "artifact.yaml", null, ArtifactEntryType.RESHAPR_PROMPTS, false,
            "v1", Map.of(), "ignored"));
      assertNotEquals(artifact.contentDigest(), artifact(ArtifactEntryType.RESHAPR_PROMPTS, "v2").contentDigest());
      assertEquals("", artifact(ArtifactEntryType.RESHAPR_PROMPTS, null).contentDigest());
   }

   @Test
   void outputFilters() throws Exception {
      assertLateWriteIsNotServed(ArtifactEntryType.RESHAPR_TOOLS_OUTPUT_FILTERS, """
            filters:
              hello:
                jsonRetain:
                  - /VERSION
            """, (artifact, cache) -> new ToolsOutputFiltersApplier(null, List.of(artifact), cache)
            .applyFilter("hello", "{\"v1\":1,\"v2\":2}"));
   }

   @Test
   void prompts() throws Exception {
      assertLateWriteIsNotServed(ArtifactEntryType.RESHAPR_PROMPTS, """
            prompts:
              hello:
                description: VERSION
                result: Hello
            """, (artifact, cache) -> new ReshaprPromptsMcpPromptBuilder(null, List.of(artifact), cache, mapper)
            .listPrompts().toString());
   }

   @Test
   void resources() throws Exception {
      assertLateWriteIsNotServed(ArtifactEntryType.RESHAPR_RESOURCES, """
            resources:
              "file://hello":
                name: VERSION
            """, (artifact, cache) -> new ReshaprResourcesMcpResourceBuilder(null, List.of(artifact), cache, mapper, null)
            .listResources().toString());
   }

   @Test
   void skills() {
      WorkCache cache = new WorkCache(1000);
      ArtifactEntry before = artifact(ArtifactEntryType.RESHAPR_SKILLS, "skills: {}");
      ArtifactEntry after = artifact(ArtifactEntryType.RESHAPR_SKILLS, """
            skills:
              hello:
                remoteContent: http://skills.example.com/hello
            """);
      assertEquals(false, new ReshaprSkillsMcpSkillBuilder(null, List.of(before), cache, null).hasSkills());
      assertEquals(true, new ReshaprSkillsMcpSkillBuilder(null, List.of(after), cache, null).hasSkills());
   }

   @Test
   void customTools() throws Exception {
      OperationEntry custom = operation("hello_custom");
      assertLateWriteIsNotServed(ArtifactEntryType.RESHAPR_CUSTOM_TOOLS, """
            customTools:
              hello_custom:
                tool: hello
                description: VERSION
                input:
                  type: object
                  properties: {}
            """, (artifact, cache) -> {
         ExpositionEntry exposition = exposition("REST", operation("GET /hello"), null, List.of(artifact));
         return new ReshaprCustomToolsMcpToolConverter(exposition, cache,
               new OpenAPIMcpToolConverter(exposition, cache, mapper, null)).getToolDescription(custom);
      });
   }

   @Test
   void openApi() throws Exception {
      OperationEntry hello = operation("GET /hello");
      assertLateWriteIsNotServed(ArtifactEntryType.OPEN_API_SPEC, """
            {"openapi": "3.0.0", "paths": {"/hello": {"get": {
               "description": "VERSION",
               "parameters": [{"name": "VERSION", "in": "query", "schema": {"type": "string"}}]}}}}
            """, (artifact, cache) -> describe(
            new OpenAPIMcpToolConverter(exposition("REST", hello, artifact, List.of()), cache, mapper, null), hello));
   }

   @Test
   void graphQL() throws Exception {
      OperationEntry hello = new OperationEntry("hello", "QUERY", null, null, null);
      assertLateWriteIsNotServed(ArtifactEntryType.GRAPHQL_SCHEMA, """
            type Query {
              "VERSION"
              hello(VERSION: String): Greeting
            }
            type Greeting { VERSIONText: String }
            """, (artifact, cache) -> {
         AtomicReference<String> sent = new AtomicReference<>();
         ProxyService proxyService = mock(ProxyService.class);
         when(proxyService.callBackend(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            sent.set(Arrays.stream(invocation.getArguments())
                  .map(argument -> argument instanceof byte[] bytes ? new String(bytes) : String.valueOf(argument))
                  .toList().toString());
            return new BackendResponse(200, "{}".getBytes(), Map.of());
         });
         McpToolConverter converter = new GraphQLMcpToolConverter(
               exposition("GRAPHQL", hello, artifact, List.of()), cache, mapper, proxyService);
         converter.getCallResponse(hello, CONFIGURATION, new McpSchema.SimpleRequest("hello", new HashMap<>()), new HashMap<>());
         assertTrue(sent.get().contains("Text"), sent.get());
         return describe(converter, hello) + sent.get();
      });
   }

   @Test
   void grpc() throws Exception {
      OperationEntry hello = operation("Hello");
      assertLateWriteIsNotServed(artifact(ArtifactEntryType.PROTOBUF_DESCRIPTOR, protobufDescriptor("v1")),
            artifact(ArtifactEntryType.PROTOBUF_DESCRIPTOR, protobufDescriptor("v2")),
            (artifact, cache) -> describe(
                  new GrpcMcpToolConverter(exposition("GRPC", hello, artifact, List.of()), cache, mapper, null), hello));
   }

   private static String protobufDescriptor(String field) {
      FileDescriptorProto file = FileDescriptorProto.newBuilder().setName("greeter.proto").setSyntax("proto3")
            .addMessageType(DescriptorProto.newBuilder().setName("HelloRequest")
                  .addField(FieldDescriptorProto.newBuilder().setName(field).setNumber(1)
                        .setType(FieldDescriptorProto.Type.TYPE_STRING)))
            .addService(ServiceDescriptorProto.newBuilder().setName("Greeter")
                  .addMethod(MethodDescriptorProto.newBuilder().setName("Hello")
                        .setInputType("HelloRequest").setOutputType("HelloRequest")))
            .build();
      return Base64.getEncoder().encodeToString(FileDescriptorSet.newBuilder().addFile(file).build().toByteArray());
   }

   @Test
   void asyncApi() throws Exception {
      OperationEntry hello = operation("hello");
      assertLateWriteIsNotServed(ArtifactEntryType.ASYNC_API_SPEC, """
            asyncapi: 3.0.0
            channels:
              greetings:
                address: VERSION
                messages:
                  Greeting: {payload: {type: object, properties: {VERSION: {type: string}}}}
            operations:
              hello:
                action: send
                channel: {$ref: '#/channels/greetings'}
            """, (artifact, cache) -> {
         ExpositionEntry exposition = exposition("ASYNC", hello, artifact, List.of());
         var document = AsyncAPIChannels.getDocument(exposition, cache);
         assertNull(AsyncAPIChannels.getChannelForOperation(exposition, operation("unknown"), document, cache));
         return AsyncAPIChannels.getChannelForOperation(exposition, hello, document, cache)
               + describe(new AsyncAPIMcpToolConverter(exposition, cache, mapper, null), hello);
      });
   }

   /** The scenario of issue #720: output filters are re-attached while a call is waiting for its backend. */
   @Test
   void filtersUpdatedDuringACallApplyToTheNextOne() throws Exception {
      CountDownLatch backendCalled = new CountDownLatch(1);
      CountDownLatch backendReleased = new CountDownLatch(1);
      AtomicInteger calls = new AtomicInteger();
      ProxyService proxyService = mock(ProxyService.class);
      when(proxyService.callBackend(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
         if (calls.getAndIncrement() == 0) {
            backendCalled.countDown();
            assertTrue(backendReleased.await(10, TimeUnit.SECONDS));
         }
         return new BackendResponse(200, "{\"v1\":1,\"v2\":2}".getBytes(), Map.of());
      });

      WorkCache cache = new WorkCache(1000);
      ToolCallExecutor executor = new ToolCallExecutor(new GatewayRegistry(), null, null, cache, proxyService, null, null);
      ArtifactEntry spec = new ArtifactEntry("spec", "spec.json", null, ArtifactEntryType.OPEN_API_SPEC, true,
            "{\"openapi\": \"3.0.0\", \"paths\": {\"/hello\": {\"get\": {}}}}");
      String filters = "filters: {get_hello: {jsonRetain: [/VERSION]}}";
      ExpositionEntry before = exposition("REST", operation("GET /hello"), spec,
            List.of(artifact(ArtifactEntryType.RESHAPR_TOOLS_OUTPUT_FILTERS, filters.replace("VERSION", "v1"))));
      ExpositionEntry after = exposition("REST", operation("GET /hello"), spec,
            List.of(artifact(ArtifactEntryType.RESHAPR_TOOLS_OUTPUT_FILTERS, filters.replace("VERSION", "v2"))));

      CompletableFuture<String> inFlight = CompletableFuture.supplyAsync(() -> call(executor, before));
      assertTrue(backendCalled.await(10, TimeUnit.SECONDS));
      cache.invalidateMajor(ID);
      backendReleased.countDown();

      assertEquals("{\"v1\":1}", inFlight.get(10, TimeUnit.SECONDS));
      assertEquals("{\"v2\":2}", call(executor, after));
   }

   private static String call(ToolCallExecutor executor, ExpositionEntry exposition) {
      return assertInstanceOf(ToolCallExecutor.Success.class,
            executor.execute(exposition, "get_hello", new HashMap<>(), new HashMap<>())).content();
   }
}
