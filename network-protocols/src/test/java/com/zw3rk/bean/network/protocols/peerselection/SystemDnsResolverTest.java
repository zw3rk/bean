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
package com.zw3rk.bean.network.protocols.peerselection;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * TP-2: {@link SystemDnsResolver} now resolves DIRECTLY on the calling thread — the throwaway
 * virtual thread that used to bound each lookup is gone, because the per-lookup timeout moved up to
 * {@link LedgerPeerDiscovery}, which runs this on a dedicated platform thread under its own
 * {@code future.get} (the slow-relay-doesn't-stall property is pinned by
 * {@code LedgerPeerResolveAllTest#perLookupTimeoutDropsTheSlowRelay}). These tests pin this
 * resolver's own contract: a resolvable name yields its addresses; an unresolvable one yields empty
 * (best-effort, never throws).
 */
final class SystemDnsResolverTest {

  private final SystemDnsResolver resolver = new SystemDnsResolver();

  @Test
  @Timeout(10)
  void resolvableDomainYieldsAddresses() {
    // "localhost" resolves to the loopback address(es) on any host — a network-free positive case.
    List<PeerAddress> out = resolver.resolve(new RelayAccessPoint.Domain("localhost", 3001));
    assertFalse(out.isEmpty(), "localhost must resolve to at least the loopback address");
  }

  @Test
  @Timeout(10)
  void unresolvableDomainYieldsEmptyWithoutThrowing() {
    // `.invalid` is reserved to never resolve (RFC 6761): best-effort ⇒ empty, never an exception.
    List<PeerAddress> out =
        resolver.resolve(new RelayAccessPoint.Domain("no.such.host.invalid", 3001));
    assertTrue(out.isEmpty(), "an unresolvable relay drops out as an empty result, never throws");
  }
}
