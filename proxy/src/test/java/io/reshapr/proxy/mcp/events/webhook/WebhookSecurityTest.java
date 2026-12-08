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

   @Test
   void verifiedUrlPrefixesMatchOnUrlBoundaries() {
      assertTrue(WebhookRegistry.matchesPrefix("https://hooks.acme.com/a", "https://hooks.acme.com"));
      assertTrue(WebhookRegistry.matchesPrefix("https://hooks.acme.com", "https://hooks.acme.com"));
      assertTrue(WebhookRegistry.matchesPrefix("https://hooks.acme.com/trusted/x?y=1", "https://hooks.acme.com/trusted"));
      assertTrue(WebhookRegistry.matchesPrefix("https://hooks.acme.com/trusted/x", "https://hooks.acme.com/trusted/"));
      assertFalse(WebhookRegistry.matchesPrefix("https://hooks.acme.com.evil.com/a", "https://hooks.acme.com"));
      assertFalse(WebhookRegistry.matchesPrefix("https://hooks.acme.com@evil.com/a", "https://hooks.acme.com"));
      assertFalse(WebhookRegistry.matchesPrefix("https://hooks.acme.com/trusted-evil", "https://hooks.acme.com/trusted"));
      assertFalse(WebhookRegistry.matchesPrefix("https://hooks.acme.com/trusted/../evil", "https://hooks.acme.com/trusted"));
   }

   @Test
   void ipv6AddressesEmbeddingPrivateIpv4AreRefused() throws Exception {
      for (String blocked : new String[] {"64:ff9b::127.0.0.1", "64:ff9b::169.254.169.254", "64:ff9b::10.0.0.1",
            "2002:7f00:0001::", "2002:a9fe:a9fe::1", "::127.0.0.1", "::10.0.0.1", "::", "::1", "64:ff9b:1::1",
            "2001::1", "2001:db8::1", "fe80::1", "ff02::1", "fd00::1"}) {
         assertFalse(WebhookURLGuard.isGloballyRoutable(InetAddress.getByName(blocked)), blocked);
      }
      assertThrows(WebhookURLGuard.Rejected.class, () -> WebhookURLGuard.check("https://[64:ff9b::7f00:1]/hook", false));
      for (String allowed : new String[] {"2606:4700:4700::1111", "2001:4860:4860::8888", "64:ff9b::8.8.8.8",
            "2002:0808:0808::1"}) {
         assertTrue(WebhookURLGuard.isGloballyRoutable(InetAddress.getByName(allowed)), allowed);
      }
   }
}
