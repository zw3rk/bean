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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Start-what-you-can fault isolation for {@link MultiNetworkRelay} (#101 A4). The owner requirement:
 * in the unified preview+preprod+leios JVM, one network failing to bind/start must NEVER take down
 * the others. So {@code start()} constructs+starts each net independently, skips a failed net
 * (closing its partial service), runs as long as ≥1 net is up, and throws only if EVERY net fails.
 * A cross-net port collision, being a whole-invocation config bug rather than an environmental
 * transient, stays FATAL up front.
 */
final class MultiNetworkRelayStartupTest {

  private static final long PREVIEW = 2L;
  private static final long PREPROD = 1L;
  private static final long LEIOS = 164L;

  /** A fan-out-only config on {@code listenPort} (0 ⇒ ephemeral): no upstream, no swarm. */
  private static RelayService.Config fanOut(long magic, int listenPort) {
    return new RelayService.Config(magic, "", 0, listenPort, 1000, 1000, 0, 100, "mem", null);
  }

  private static Set<Long> upMagics(MultiNetworkRelay relay) {
    return relay.services().stream()
        .map(s -> s.config().networkMagic())
        .collect(Collectors.toSet());
  }

  /** Assert the net's fan-out listener is bound and accepts a TCP dial-in (it is genuinely up). */
  private static void assertServes(RelayService service) throws Exception {
    assertTrue(service.listenPort() > 0, "a started net has a bound fan-out port");
    try (Socket c = new Socket()) {
      c.connect(new InetSocketAddress("127.0.0.1", service.listenPort()), 2_000);
    }
  }

  // (i) one net's fan-out port is pre-bound by the environment → that net is skipped, the OTHER two
  // construct, start, and serve; the summary reports 2/3.
  @Test
  @Timeout(30)
  void aPreBoundPortSkipsOnlyThatNetAndTheSiblingsServe() throws Exception {
    try (ServerSocket blocker = new ServerSocket(0)) {
      int taken = blocker.getLocalPort(); // held bound for the whole test → preprod cannot bind it
      List<RelayService.Config> configs =
          List.of(fanOut(PREVIEW, 0), fanOut(PREPROD, taken), fanOut(LEIOS, 0));

      try (MultiNetworkRelay relay = new MultiNetworkRelay(configs, null)) {
        assertEquals(3, relay.networkCount(), "three nets configured");
        int started = relay.start();

        assertEquals(2, started, "the pre-bound net is skipped; the other two start");
        assertEquals(2, relay.services().size());
        assertEquals(Set.of(PREVIEW, LEIOS), upMagics(relay), "preview + leios up, preprod skipped");
        for (RelayService s : relay.services()) {
          assertServes(s);
        }
      }
    }
  }

  // (ii) every net's port is pre-bound → all fail → start() throws (nothing to serve), nothing left
  // running.
  @Test
  @Timeout(30)
  void whenEveryNetFailsStartThrowsAndNothingRuns() throws Exception {
    try (ServerSocket b1 = new ServerSocket(0);
        ServerSocket b2 = new ServerSocket(0);
        ServerSocket b3 = new ServerSocket(0)) {
      List<RelayService.Config> configs =
          List.of(
              fanOut(PREVIEW, b1.getLocalPort()),
              fanOut(PREPROD, b2.getLocalPort()),
              fanOut(LEIOS, b3.getLocalPort()));

      try (MultiNetworkRelay relay = new MultiNetworkRelay(configs, null)) {
        assertThrows(
            IllegalStateException.class, relay::start, "all nets failed ⇒ nothing to serve ⇒ throw");
        assertEquals(0, relay.services().size(), "nothing is left running");
      }
    }
  }

  // (iii) a net whose bootstrap= is malformed fails at START (the lazy RelayBootstrapDialer.parse,
  // after its fan-out has bound) — the siblings are unaffected. Pins the start-time (not
  // construct-time) failure path AND the close-partial path (leios's fan-out port is bound then
  // released when it is skipped).
  @Test
  @Timeout(30)
  void aMalformedBootstrapFailsThatNetAtStartAndSiblingsServe() throws Exception {
    RelayService.Config leiosBadBootstrap =
        new RelayService.Config(
            LEIOS, "", 0, 0, 1000, 1000, 0, 100, "mem", null, 0, null, false, null,
            /* bootstrap (no colon ⇒ RelayBootstrapDialer.parse throws) */ "garbage-no-colon");
    List<RelayService.Config> configs =
        List.of(fanOut(PREVIEW, 0), fanOut(PREPROD, 0), leiosBadBootstrap);

    try (MultiNetworkRelay relay = new MultiNetworkRelay(configs, null)) {
      int started = relay.start();

      assertEquals(2, started, "preview + preprod start; the malformed-bootstrap net is skipped");
      assertEquals(Set.of(PREVIEW, PREPROD), upMagics(relay), "leios skipped at start, siblings up");
      for (RelayService s : relay.services()) {
        assertServes(s);
      }
    }
  }

  // Cross-net port collision is a config bug for the whole invocation, not an environmental
  // transient → FATAL up front (distinct from (i), where an EXTERNAL holder of a port is a per-net
  // skip).
  @Test
  @Timeout(20)
  void aCrossNetPortCollisionIsFatalUpFront() {
    List<RelayService.Config> configs =
        List.of(fanOut(PREVIEW, 0), fanOut(PREPROD, 45_321), fanOut(LEIOS, 45_321));
    assertThrows(
        IllegalArgumentException.class,
        () -> new MultiNetworkRelay(configs, null),
        "two nets sharing a port is a config bug ⇒ FATAL, not a silent per-net skip");
  }
}
