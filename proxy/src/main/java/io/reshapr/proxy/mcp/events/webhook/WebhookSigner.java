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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

/**
 * Standard Webhooks signing (profile of the MCP Events extension): the signature is
 * {@code v1,base64(HMAC-SHA256(secret, id + "." + timestamp + "." + body))} where the secret is the base64-decoded
 * part of a {@code whsec_} value.
 * @author laurent
 */
public final class WebhookSigner {

   public static final String SECRET_PREFIX = "whsec_";
   private static final int SECRET_MIN_BYTES = 24;
   private static final int SECRET_MAX_BYTES = 64;
   private static final String ID_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
   private static final SecureRandom RANDOM = new SecureRandom();

   private WebhookSigner() {
   }

   /** @return the secret key bytes, or null when the value is not {@code whsec_} + base64 of 24 to 64 bytes. */
   public static byte[] decodeSecret(String secret) {
      if (secret == null || !secret.startsWith(SECRET_PREFIX)) {
         return null;
      }
      try {
         byte[] key = Base64.getDecoder().decode(secret.substring(SECRET_PREFIX.length()));
         return key.length >= SECRET_MIN_BYTES && key.length <= SECRET_MAX_BYTES ? key : null;
      } catch (IllegalArgumentException e) {
         return null;
      }
   }

   /** One {@code v1,...} signature for the given message. */
   public static String sign(String secret, String messageId, long timestamp, String body) {
      byte[] key = decodeSecret(secret);
      if (key == null) {
         throw new IllegalArgumentException("Invalid webhook secret");
      }
      try {
         Mac mac = Mac.getInstance("HmacSHA256");
         mac.init(new SecretKeySpec(key, "HmacSHA256"));
         byte[] signature = mac.doFinal((messageId + "." + timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
         return "v1," + Base64.getEncoder().encodeToString(signature);
      } catch (GeneralSecurityException e) {
         throw new IllegalStateException(e);
      }
   }

   /** The {@code webhook-signature} header value: space-delimited signatures, one per secret (rotation). */
   public static String signatureHeader(List<String> secrets, String messageId, long timestamp, String body) {
      return secrets.stream().map(secret -> sign(secret, messageId, timestamp, body))
            .reduce((a, b) -> a + " " + b).orElseThrow();
   }

   /** High-entropy identifier made of ASCII letters and digits only, as required for {@code webhook-id}. */
   public static String randomId(int length) {
      StringBuilder id = new StringBuilder(length);
      for (int i = 0; i < length; i++) {
         id.append(ID_ALPHABET.charAt(RANDOM.nextInt(ID_ALPHABET.length())));
      }
      return id.toString();
   }
}
