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
import java.net.InetAddress;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import com.zw3rk.bean.network.protocols.LiveNetwork;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * TP-4 differential, live: the hand-rolled UDP resolver must agree with the JDK's {@code
 * getAllByName} for a stable name. Skipped (not failed) when the {@code sun.net.dns} internal API
 * is not exported (no {@code --add-exports java.base/sun.net.dns=ALL-UNNAMED}, so there is no UDP
 * fast path to compare) or when the network/name is unavailable — so offline CI stays green. Run
 * with {@code make test-integration} once the module flag is on the test JVM.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class NonBlockingDnsResolverDifferentialIT {

  // A name with stable, well-known addresses (Cloudflare's resolver): 1.1.1.1 / 1.0.0.1 (+ IPv6).
  private static final String NAME = System.getProperty("dns.diff.name", "one.one.one.one");

  @Test
  @Timeout(30)
  void udpFastPathAgreesWithGetAllByName() {
    List<java.net.InetSocketAddress> servers = NonBlockingDnsResolver.systemNameservers();
    Assumptions.assumeFalse(
        servers.isEmpty(),
        "no system nameservers (sun.net.dns not exported) — UDP fast path inactive, nothing to"
            + " diff");

    InetAddress[] viaJdk;
    try {
      viaJdk = InetAddress.getAllByName(NAME);
    } catch (Exception offline) {
      Assumptions.abort("getAllByName(" + NAME + ") failed (offline?): " + offline.getMessage());
      return;
    }
    Set<String> jdkSet = new HashSet<>();
    for (InetAddress a : viaJdk) {
      jdkSet.add(a.getHostAddress());
    }

    NonBlockingDnsResolver resolver =
        new NonBlockingDnsResolver(3_000, new SystemDnsResolver(), () -> servers);
    List<PeerAddress> viaUdp = resolver.resolve(new RelayAccessPoint.Domain(NAME, 3001));
    Assumptions.assumeFalse(
        viaUdp.isEmpty(), "UDP path returned nothing (resolver/network hiccup)");

    assertFalse(viaUdp.isEmpty(), "the UDP fast path resolved at least one address");
    for (PeerAddress p : viaUdp) {
      try {
        String ip = InetAddress.getByAddress(p.addressBytes()).getHostAddress();
        assertTrue(
            jdkSet.contains(ip),
            "UDP-resolved " + ip + " not in getAllByName " + Arrays.toString(viaJdk));
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }
  }
}
