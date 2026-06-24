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
package com.zw3rk.bean.sentry.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.protocol.PeerAddress;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Seed expansion: a DNS-name seed (e.g. a mainnet backbone) must expand to ALL its resolved
 * relay IPs so the pool does not depend solely on PeerSharing — the root cause of mainnet {@code
 * pool==seeds} (nothing discovered) in some regions while ~29 backbone IPs sat in DNS.
 */
final class SentryAgentSeedExpansionTest {

  private static InetAddress[] ips(String... addrs) {
    InetAddress[] out = new InetAddress[addrs.length];
    for (int i = 0; i < addrs.length; i++) {
      try {
        out[i] = InetAddress.getByName(addrs[i]); // IP literal ⇒ no DNS
      } catch (UnknownHostException e) {
        throw new AssertionError(e);
      }
    }
    return out;
  }

  @Test
  void aDnsNameExpandsToAllItsAddressesPreservingThePort() {
    Map<String, InetAddress[]> dns =
        Map.of("backbone.example", ips("10.0.0.1", "10.0.0.2", "10.0.0.3"));
    List<PeerAddress> out =
        SentryAgent.expandSeeds(List.of(new PeerAddress("backbone.example", 3001)), dns::get);

    assertEquals(3, out.size(), out.toString());
    assertTrue(out.contains(new PeerAddress("10.0.0.1", 3001)));
    assertTrue(out.contains(new PeerAddress("10.0.0.3", 3001)));
    assertTrue(out.stream().allMatch(p -> p.port() == 3001), "port preserved");
  }

  @Test
  void overlappingSeedsAreDeduped() {
    Map<String, InetAddress[]> dns =
        Map.of(
            "a.example", ips("10.0.0.1", "10.0.0.2"),
            "b.example", ips("10.0.0.2", "10.0.0.9")); // 10.0.0.2 shared
    List<PeerAddress> out =
        SentryAgent.expandSeeds(
            List.of(new PeerAddress("a.example", 3001), new PeerAddress("b.example", 3001)),
            dns::get);

    assertEquals(3, out.size(), "the shared IP appears once: " + out);
  }

  @Test
  void anIpLiteralSeedResolvesToItself() {
    List<PeerAddress> out =
        SentryAgent.expandSeeds(
            List.of(new PeerAddress("1.2.3.4", 3001)), host -> ips(host)); // literal ⇒ itself
    assertEquals(List.of(new PeerAddress("1.2.3.4", 3001)), out);
  }

  @Test
  void anUnresolvableSeedIsKeptVerbatim() {
    HostResolverThrows throwing = new HostResolverThrows();
    List<PeerAddress> out =
        SentryAgent.expandSeeds(List.of(new PeerAddress("dead.invalid", 3001)), throwing);
    assertEquals(
        List.of(new PeerAddress("dead.invalid", 3001)),
        out,
        "a failed resolution must not drop the configured seed");
  }

  /** A resolver that always fails — exercises the keep-the-raw-seed fallback. */
  private static final class HostResolverThrows implements SentryAgent.HostResolver {
    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
      throw new UnknownHostException(host);
    }
  }
}
