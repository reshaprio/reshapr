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

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the webhook security features: signature generation and verification, callback URL validation.
 * @author laurent
 */
class WebhookSecurityTest {

   @Test
   void signatureMatchesTheStandardWebhooksTestVector() {
      String signature = WebhookSigner.sign("whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw", "msg_p5jXN8AQM9LWM0D4loKWxJek",
            1614265330, "{\"test\": 2432232314}");
      assertEquals("v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=", signature);
   }

   @Test
   void rotationSignsWithBothSecrets() {
      String a = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";
      String b = "whsec_" + java.util.Base64.getEncoder().encodeToString(new byte[24]);
      String header = WebhookSigner.signatureHeader(List.of(a, b), "msg_1", 1, "{}");
      assertEquals(2, header.split(" ").length);
      assertTrue(header.startsWith(WebhookSigner.sign(a, "msg_1", 1, "{}") + " "));
   }

   @Test
   void secretsMustBeWhsecBase64Of24To64Bytes() {
      assertNull(WebhookSigner.decodeSecret("secret"));
      assertNull(WebhookSigner.decodeSecret("whsec_!!!"));
      assertNull(WebhookSigner.decodeSecret("whsec_" + java.util.Base64.getEncoder().encodeToString(new byte[8])));
      assertNull(WebhookSigner.decodeSecret("whsec_" + java.util.Base64.getEncoder().encodeToString(new byte[65])));
      assertNotNull(WebhookSigner.decodeSecret("whsec_" + java.util.Base64.getEncoder().encodeToString(new byte[64])));
   }

   @Test
   void callbackUrlsMustBeHttpsAndPublic() throws Exception {
      assertThrows(WebhookURLGuard.Rejected.class, () -> WebhookURLGuard.check("http://example.com/hook", false));
      assertThrows(WebhookURLGuard.Rejected.class, () -> WebhookURLGuard.check("https://user:pw@example.com/hook", false));
      assertThrows(WebhookURLGuard.Rejected.class, () -> WebhookURLGuard.check("https://127.0.0.1/hook", false));
      assertThrows(WebhookURLGuard.Rejected.class, () -> WebhookURLGuard.check("https://10.1.2.3/hook", false));
      assertThrows(WebhookURLGuard.Rejected.class, () -> WebhookURLGuard.check("https://[::1]/hook", false));
      assertThrows(WebhookURLGuard.Rejected.class, () -> WebhookURLGuard.check("https://169.254.169.254/latest", false));
      assertThrows(WebhookURLGuard.Rejected.class, () -> WebhookURLGuard.check("https://[fd00::1]/hook", false));
      assertDoesNotThrow(() -> WebhookURLGuard.check("https://93.184.216.34/hook", false));
      // Development switch.
      assertDoesNotThrow(() -> WebhookURLGuard.check("http://127.0.0.1:8080/hook", true));
      assertTrue(WebhookURLGuard.isGloballyRoutable(InetAddress.getByName("8.8.8.8")));
      assertFalse(WebhookURLGuard.isGloballyRoutable(InetAddress.getByName("100.64.0.1")));
   }
}
