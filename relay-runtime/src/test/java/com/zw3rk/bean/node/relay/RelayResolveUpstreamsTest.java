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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link RelayService#resolveUpstreams} — the multi-upstream fanout selector for the
 * network-follow ("follow multiple upstreams for a tighter tip"). The official bootstrap hostname
 * load-balances over several regional relay IPs; resolving it to a bounded, de-duplicated set lets
 * the relay follow the freshest of them concurrently. These cases pin the pure selection logic
 * (IP-literal passthrough, de-dup, cap, unresolvable fallback) deterministically — no DNS needed for
 * the IP-literal paths.
 */
final class RelayResolveUpstreamsTest {

  private static RelayBootstrapDialer.Peer peer(String host, int port) {
    return new RelayBootstrapDialer.Peer(host, port);
  }

  @Test
  void ipLiteralsPassThroughVerbatim() {
    // An IP literal "resolves" to itself — getAllByName returns the literal, no DNS lookup. The
    // fanout keeps them all when under the cap.
    List<RelayBootstrapDialer.Peer> in = List.of(peer("1.2.3.4", 3001), peer("5.6.7.8", 3001));
    List<RelayBootstrapDialer.Peer> out = RelayService.resolveUpstreams(in, 3);
    assertEquals(in, out, "two IP-literal bootstraps pass through unchanged (both under the cap)");
  }

  @Test
  void capsTheFanoutAtTheRequestedCount() {
    List<RelayBootstrapDialer.Peer> in =
        List.of(peer("1.1.1.1", 3001), peer("2.2.2.2", 3001), peer("3.3.3.3", 3001));
    List<RelayBootstrapDialer.Peer> out = RelayService.resolveUpstreams(in, 2);
    assertEquals(2, out.size(), "cap of 2 keeps only the first two resolved upstreams");
    assertEquals(peer("1.1.1.1", 3001), out.get(0), "cap preserves discovery order (nearest-first)");
    assertEquals(peer("2.2.2.2", 3001), out.get(1));
  }

  @Test
  void deDupsByIpAndPort() {
    // The same IP:port offered twice collapses to one follow — never two follows against the same
    // endpoint (wasted mux + double the connect churn).
    List<RelayBootstrapDialer.Peer> in =
        List.of(peer("9.9.9.9", 3001), peer("9.9.9.9", 3001), peer("9.9.9.9", 3002));
    List<RelayBootstrapDialer.Peer> out = RelayService.resolveUpstreams(in, 5);
    assertEquals(2, out.size(), "same host:port de-dups; a different port is a distinct upstream");
    assertEquals(peer("9.9.9.9", 3001), out.get(0));
    assertEquals(peer("9.9.9.9", 3002), out.get(1));
  }

  @Test
  void fanoutOfZeroStillYieldsOneUpstream() {
    // A misconfigured fanout of 0 must not disable the follow entirely — clamp to at least one, so
    // the relay never silently stops following the network.
    List<RelayBootstrapDialer.Peer> in = List.of(peer("1.2.3.4", 3001), peer("5.6.7.8", 3001));
    List<RelayBootstrapDialer.Peer> out = RelayService.resolveUpstreams(in, 0);
    assertEquals(1, out.size(), "fanout clamps to a minimum of one upstream");
  }

  @Test
  void unresolvableHostFallsBackToTheConfiguredHostVerbatim() {
    // A host that cannot be resolved right now is still followed verbatim — its per-reconnect dial
    // re-resolves it later, so a transient DNS blip does not drop the upstream from the fanout.
    List<RelayBootstrapDialer.Peer> in =
        List.of(peer("no-such-host.invalid.example", 3001), peer("1.2.3.4", 3001));
    List<RelayBootstrapDialer.Peer> out = RelayService.resolveUpstreams(in, 5);
    assertTrue(
        out.contains(peer("no-such-host.invalid.example", 3001)),
        "an unresolvable host is kept verbatim (dialed + re-resolved per reconnect)");
    assertTrue(out.contains(peer("1.2.3.4", 3001)), "the resolvable IP literal is kept too");
  }
}
