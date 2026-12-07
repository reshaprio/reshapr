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

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * SSRF protection of callback URLs: {@code https} only, no credentials, and every resolved address must be globally
 * routable. The check runs at subscribe time and again before each delivery attempt, so that a hostname that changes
 * its answer afterwards (DNS rebinding) is caught. With {@code allowInsecure} (development) both the scheme and the
 * address restrictions are lifted.
 * @author laurent
 */
public final class WebhookURLGuard {

   private WebhookURLGuard() {
   }

   /** Why a callback URL is refused; carried by {@link Rejected}. */
   public static final class Rejected extends Exception {
      Rejected(String message) {
         super(message);
      }
   }

   /** Parse and check a callback URL. */
   public static URI check(String url, boolean allowInsecure) throws Rejected {
      URI uri;
      try {
         uri = URI.create(url);
      } catch (IllegalArgumentException _) {
         throw new Rejected("delivery.url is not a valid URL");
      }
      String scheme = uri.getScheme();
      if (scheme == null || uri.getHost() == null) {
         throw new Rejected("delivery.url must be an absolute URL");
      }
      if (!"https".equalsIgnoreCase(scheme) && !(allowInsecure && "http".equalsIgnoreCase(scheme))) {
         throw new Rejected("delivery.url must use https");
      }
      if (uri.getUserInfo() != null) {
         throw new Rejected("delivery.url must not carry credentials");
      }
      if (!allowInsecure) {
         InetAddress[] addresses;
         try {
            addresses = InetAddress.getAllByName(uri.getHost());
         } catch (UnknownHostException _) {
            throw new Rejected("delivery.url host cannot be resolved");
         }
         for (InetAddress address : addresses) {
            if (!isGloballyRoutable(address)) {
               throw new Rejected("delivery.url resolves to an address that is not publicly routable");
            }
         }
      }
      return uri;
   }

   static boolean isGloballyRoutable(InetAddress address) {
      if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
            || address.isSiteLocalAddress() || address.isMulticastAddress()) {
         return false;
      }
      byte[] a = address.getAddress();
      if (address instanceof Inet4Address) {
         int b0 = a[0] & 0xff;
         int b1 = a[1] & 0xff;
         return b0 != 0                                      // "this" network
               && !(b0 == 100 && (b1 & 0xc0) == 64)          // 100.64.0.0/10 shared address space
               && !(b0 == 192 && b1 == 0 && (a[2] & 0xff) == 0)  // 192.0.0.0/24 IETF protocol assignments
               && !(b0 == 198 && (b1 & 0xfe) == 18)          // 198.18.0.0/15 benchmarking
               && b0 < 240;                                  // reserved and broadcast
      }
      if (address instanceof Inet6Address) {
         int b0 = a[0] & 0xff;
         return (b0 & 0xfe) != 0xfc;                         // fc00::/7 unique local
      }
      return true;
   }
}
