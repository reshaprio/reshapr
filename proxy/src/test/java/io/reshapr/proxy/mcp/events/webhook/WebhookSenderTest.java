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

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit test of the bounded reading of callback responses.
 * @author laurent
 */
class WebhookSenderTest {

   private static final String SECRET = "whsec_" + java.util.Base64.getEncoder().encodeToString(new byte[32]);

   @Test
   void oversizedResponseBodyIsNotBuffered() throws Exception {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/hook", exchange -> {
         exchange.getRequestBody().readAllBytes();
         exchange.sendResponseHeaders(200, 0);
         byte[] chunk = new byte[64 * 1024];
         Arrays.fill(chunk, (byte) 'a');
         try (OutputStream out = exchange.getResponseBody()) {
            // 1 GB if the client kept reading; it must give up long before.
            for (int i = 0; i < 16384; i++) {
               out.write(chunk);
            }
         } catch (IOException e) {
            // The client closed the connection once it had enough.
         }
      });
      server.start();
      try {
         WebhookSettings settings = new WebhookSettings(true, 3600000, 1000, 86400000, 100, true, 5000, 1, 50, 20,
               Optional.empty());
         WebhookSender sender = new WebhookSender(settings);
         WebhookSender.Outcome outcome = sender.attempt("http://127.0.0.1:" + server.getAddress().getPort() + "/hook",
               "{}", "msg_1", "sub_1", List.of(SECRET));
         assertTrue(outcome.delivered());
         assertEquals(1024, outcome.responseBody().length());
      } finally {
         server.stop(0);
      }
   }
}
