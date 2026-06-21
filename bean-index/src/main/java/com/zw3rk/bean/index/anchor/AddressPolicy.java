/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.index.anchor;

import java.net.InetAddress;

/**
 * Decides whether {@link AnchorResolver} may connect to a resolved address — the SSRF guard for
 * fetching attacker-controlled anchor URLs (a malicious pool / DRep / proposal must not be able to
 * point the fetcher at an internal service). The default {@link #blockPrivate()} rejects loopback,
 * wildcard, link-local, site-local (RFC&nbsp;1918) and IPv6 unique-local (fc00::/7) addresses.
 */
@FunctionalInterface
public interface AddressPolicy {

  /** Whether the resolver may connect to {@code address}. */
  boolean allows(InetAddress address);

  /** Reject private / loopback / link-local / unique-local / wildcard addresses. */
  static AddressPolicy blockPrivate() {
    return address ->
        !(address.isLoopbackAddress()
            || address.isAnyLocalAddress()
            || address.isLinkLocalAddress()
            || address.isSiteLocalAddress()
            || isUniqueLocalV6(address));
  }

  /** IPv6 unique-local addresses fc00::/7 — Java has no built-in predicate for these. */
  private static boolean isUniqueLocalV6(InetAddress address) {
    byte[] a = address.getAddress();
    return a.length == 16 && (a[0] & 0xfe) == 0xfc;
  }
}
