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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wiring test for {@link RelayClientWiring} — the relay-egress client wiring promoted out of {@link
 * FullNodeMain#main} (REUSE-3). Exercises the deterministic early-return seams that decide whether
 * any egress/health thread is wired at all; the network-serving and health-probe branches spawn
 * virtual threads (and the gate FAIL path calls {@code System.exit}), so they are covered live, not
 * here — except the FAIL path itself, which is injectable (see {@link
 * #healthGateFailInvokesOnFatalAndStopsRunning}).
 */
final class RelayClientWiringTest {

  private static final NetworkTarget PREVIEW = new NetworkTarget("localhost", 3001, 2L);

  @Test
  void noRelaysConfiguredWiresNoEgressAndDoesNotThrow() {
    // With no --relay configured, startRelayClients short-circuits before touching any of the
    // wiring
    // parts — so a default (non-relaying) node boots the exact same way it did inline in main().
    NodeConfig cfg = NodeConfig.parse(new String[] {});
    assertTrue(cfg.relays().isEmpty(), "the default config wires no relay egress");
    assertDoesNotThrow(
        () ->
            RelayClientWiring.startRelayClients(
                cfg,
                PREVIEW,
                /* chainDb= */ null,
                /* mempool= */ null,
                /* diffusion= */ null,
                /* announceBuffer= */ null,
                /* pushSource= */ null),
        "no relays ⇒ a no-op that never dereferences the (here null) wiring parts");
  }

  /** AD31 (-): an out-of-range --relay port throws (the RELAY-4 catch skips it with its alarm). */
  @Test
  void ad31AnOutOfRangeRelayPortIsRefused() {
    for (String bad : new String[] {"relay.example:70000", "relay.example:0", "relay.example:-1"}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> RelayClientWiring.relayPort(bad, bad.lastIndexOf(':')),
          bad);
    }
    assertThrows(
        NumberFormatException.class,
        () -> RelayClientWiring.relayPort("relay.example:abc", "relay.example:abc".lastIndexOf(':')));
  }

  /** AD31 (+, regression): a valid port is returned as before, including the range ends. */
  @Test
  void ad31AValidRelayPortIsAccepted() {
    assertEquals(3001, RelayClientWiring.relayPort("relay.example:3001", 13));
    assertEquals(1, RelayClientWiring.relayPort("h:1", 1));
    assertEquals(65_535, RelayClientWiring.relayPort("h:65535", 1));
  }

  @Test
  void healthGateIsImmediatelyReadyWhenNotProducing() {
    // A non-producer (relay/follower) node has nothing to gate: the returned flag is ready-true up
    // front, no gate thread is started, and `running` is left untouched. Exactly the inline
    // behaviour.
    NodeConfig cfg = NodeConfig.parse(new String[] {});
    assertFalse(cfg.producerMode(), "the default config is not a producer");
    AtomicBoolean running = new AtomicBoolean(true);

    AtomicBoolean ready =
        RelayClientWiring.startRelayProducerHealthGate(cfg, PREVIEW, /* reader= */ null, running);

    assertTrue(ready.get(), "a non-producer node is health-ready immediately");
    assertTrue(running.get(), "the immediately-ready gate never signals the node to stop");
  }

  @Test
  void healthGateShortCircuitsOnNotProducerEvenWithRelayHealthConfigured() {
    // The ready condition is (!producer || relayHealth.isEmpty()); a non-producer with
    // --relay-health
    // still short-circuits ready — it never dials the (here null) reader or starts the probe
    // thread.
    NodeConfig cfg = NodeConfig.parse(new String[] {"--relay-health", "localhost:3001"});
    assertFalse(cfg.producerMode(), "still not a producer");
    assertFalse(cfg.relayHealth().isEmpty(), "relay-health is configured");
    AtomicBoolean running = new AtomicBoolean(true);

    AtomicBoolean ready =
        RelayClientWiring.startRelayProducerHealthGate(cfg, PREVIEW, /* reader= */ null, running);

    assertTrue(ready.get(), "non-producer short-circuits the OR ⇒ ready without probing");
    assertTrue(running.get(), "no gate thread, so `running` stays set");
  }

  @Test
  void healthGateFailInvokesOnFatalAndStopsRunning(@TempDir Path dir) throws Exception {
    // A producer with a relay-health endpoint that never carries its tip must eventually FAIL the
    // gate. The FAIL path used to be a hardwired System.exit(1) (untestable — kills the test JVM);
    // it is now an injected onFatal callback, so we can observe it instead of dying with it. A
    // fresh, empty ChainDb reports an ORIGIN tip, which RelayProducerHealthGate.check() treats as
    // "producer tip is origin/unknown" — unhealthy on every poll, without ever needing the
    // configured endpoint (localhost:1) to actually answer.
    NodeConfig cfg =
        NodeConfig.parse(
            new String[] {
              "--producer", "--relay-health", "localhost:1", "--relay-health-timeout-seconds", "1"
            });
    assertTrue(cfg.producerMode(), "producer mode is on");
    assertFalse(cfg.relayHealth().isEmpty(), "relay-health is configured");
    AtomicBoolean running = new AtomicBoolean(true);
    CountDownLatch onFatalCalled = new CountDownLatch(1);

    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      ChainDbChainReader reader = new ChainDbChainReader(chainDb);

      AtomicBoolean ready =
          RelayClientWiring.startRelayProducerHealthGate(
              cfg, PREVIEW, reader, running, onFatalCalled::countDown);

      assertFalse(ready.get(), "a producer gate starts not-ready until the probe passes");
      assertTrue(
          onFatalCalled.await(10, TimeUnit.SECONDS),
          "the FAIL path must invoke onFatal instead of killing the JVM");
      assertFalse(running.get(), "the FAIL path must still stop the node before calling onFatal");
    }
  }
}
