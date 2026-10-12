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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.relay.LoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The standing-EB-connection rotation (musashi half-quiet episodes, 2026-08-27/28): today the
 * watchdog in {@link LeiosEbFollower#follow} closes the mux on a half-quiet upstream and the loop
 * reconnects — but always to the SAME pinned peer, so a wedged upstream loops the reconnect every
 * ~125 s for the whole episode (~50 min live). {@link LeiosEbFollower#NOTIFY_ROTATE_PROPERTY}
 * (default off) redials the NEXT source in the already-existing closure-source ring instead.
 *
 * <p>Uses the package-private test seams ({@code Tuning}, {@code shouldRotate}, the 10-arg {@code
 * follow}) — same package as {@link LeiosEbFollower}, no {@code node-app} dependency (style model:
 * {@code Regression_26_relay_leios_notify_disconnect_releases_slot}'s bare {@code RelayServer}
 * harness).
 */
final class LeiosEbFollowerStandingRotationTest {

  private static final long MAGIC = 164; // Leios testnet magic

  private static ChainReader emptyReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  // ---------------------------------------------------------------------------------------------
  // shouldRotate — the pure decision table (no sockets).
  // ---------------------------------------------------------------------------------------------

  @Test
  @DisplayName("(+) shouldRotate: a half-quiet-closed connection rotates")
  void shouldRotate_halfQuietFired_rotates() {
    // The connection HAD served notifications before the watchdog fired — half-quiet alone must
    // still rotate; a peer that goes silent is not "healthy" just because it once was.
    assertTrue(LeiosEbFollower.shouldRotate(true, true, true));
  }

  @Test
  @DisplayName("(+) shouldRotate: a connection that never delivered a notification rotates")
  void shouldRotate_neverNotified_rotates() {
    // Ended some other way (connect-fail / handshake-refused / early reset) without ever
    // notifying — this is what keeps the ring from getting trapped on a dead/notify-less peer.
    assertTrue(LeiosEbFollower.shouldRotate(true, false, false));
  }

  @Test
  @DisplayName("(-) shouldRotate: a served-then-dropped connection does NOT rotate")
  void shouldRotate_servedThenDropped_staysOnTheHealthyPeer() {
    // An ordinary remote reset of a peer that had been serving normally — never rotate off a
    // healthy connection; re-dial the same, proven peer.
    assertFalse(LeiosEbFollower.shouldRotate(true, false, true));
  }

  @Test
  @DisplayName("(-) shouldRotate: rotation disarmed never rotates, whatever the connection did")
  void shouldRotate_disarmed_neverRotates() {
    assertFalse(LeiosEbFollower.shouldRotate(false, true, true));
    assertFalse(LeiosEbFollower.shouldRotate(false, true, false));
    assertFalse(LeiosEbFollower.shouldRotate(false, false, true));
    assertFalse(LeiosEbFollower.shouldRotate(false, false, false));
  }

  // ---------------------------------------------------------------------------------------------
  // The reconnect loop end to end, over real TCP.
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName(
      "(-) rotation off by default: redials the pinned half-quiet peer, never dials the second"
          + " source")
  void rotationOffByDefault_redialsThePinnedHalfQuietPeer_andNeverDialsTheSecondSource()
      throws Exception {
    LeiosRelayStore clientStore = new LeiosRelayStore();
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicInteger acceptsOnB = new AtomicInteger();
    Thread follower = null;
    Thread accepterB = null;
    try (RelayServer relayA =
            LoopbackBind.relay(MAGIC, emptyReader()).leiosRelay(new LeiosRelayStore());
        ServerSocket serverB = LoopbackBind.serverSocket()) {
      relayA.start();

      // Source B: a raw, silent listener — if the follower ever dials it, we see the accept.
      accepterB =
          Thread.ofVirtual()
              .name("test-dead-peer-b")
              .start(
                  () -> {
                    try {
                      while (!serverB.isClosed()) {
                        serverB.accept().close();
                        acceptsOnB.incrementAndGet();
                      }
                    } catch (IOException closed) {
                      // serverB.close() below unblocks accept() with this — expected shutdown.
                    }
                  });

      LeiosClosureSource sourceA =
          new LeiosClosureSource(LoopbackBind.host(), relayA.port(), MAGIC);
      LeiosClosureSource sourceB =
          new LeiosClosureSource(LoopbackBind.host(), serverB.getLocalPort(), MAGIC);
      LeiosEbFollower.Tuning tuning = new LeiosEbFollower.Tuning(400, 50, false);

      follower =
          Thread.ofVirtual()
              .name("test-eb-follow-norotate")
              .start(
                  () ->
                      LeiosEbFollower.follow(
                          sourceA.host(),
                          sourceA.port(),
                          sourceA.magic(),
                          LeiosClosureSources.of(sourceA, List.of(sourceB)),
                          clientStore,
                          running::get,
                          LeiosClosurePuller.AcquisitionListener.NONE,
                          LeiosClosureSources.AttemptObserver.NONE,
                          puller -> {},
                          tuning));

      // Source A's store is empty, so every connection to it goes half-quiet: let several
      // watchdog cycles elapse (each ~400 ms detect + 50 ms backoff) — this is the exact
      // characterization of today's bug, and it must hold both before and after the fix.
      Thread.sleep(2_000);

      assertEquals(
          0, acceptsOnB.get(), "the second source is never dialed while rotation is off");
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
      }
      if (accepterB != null) {
        accepterB.interrupt();
      }
    }
  }

  @Test
  @Timeout(30)
  @DisplayName(
      "(+) a half-quiet standing peer rotates to the second source and drains its offers")
  void halfQuietStandingPeer_rotatesToTheSecondSource_andDrainsItsOffers() throws Exception {
    List<byte[]> txBodies = List.of(new byte[] {1, 2, 3}, new byte[] {4, 5});
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(Blake2b.hash256(txBodies.get(0)), 3),
                new DemoLeiosFetch.TxRef(Blake2b.hash256(txBodies.get(1)), 2)));
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());

    LeiosRelayStore storeB = new LeiosRelayStore();
    storeB.putEb(point, eb);
    storeB.putTxs(point, txBodies);

    LeiosRelayStore clientStore = new LeiosRelayStore();
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (RelayServer relayA =
            LoopbackBind.relay(MAGIC, emptyReader()).leiosRelay(new LeiosRelayStore());
        RelayServer relayB = LoopbackBind.relay(MAGIC, emptyReader()).leiosRelay(storeB)) {
      relayA.start();
      relayB.start();

      LeiosClosureSource sourceA =
          new LeiosClosureSource(LoopbackBind.host(), relayA.port(), MAGIC);
      LeiosClosureSource sourceB =
          new LeiosClosureSource(LoopbackBind.host(), relayB.port(), MAGIC);
      LeiosEbFollower.Tuning tuning = new LeiosEbFollower.Tuning(400, 50, true);

      follower =
          Thread.ofVirtual()
              .name("test-eb-follow-rotate")
              .start(
                  () ->
                      LeiosEbFollower.follow(
                          sourceA.host(),
                          sourceA.port(),
                          sourceA.magic(),
                          LeiosClosureSources.of(sourceA, List.of(sourceB)),
                          clientStore,
                          running::get,
                          LeiosClosurePuller.AcquisitionListener.NONE,
                          LeiosClosureSources.AttemptObserver.NONE,
                          puller -> {},
                          tuning));

      // A is empty ⇒ half-quiet ⇒ rotates onto B, whose subscription seeds the offers it holds.
      for (int i = 0; i < 400 && !clientStore.hasTxs(point); i++) {
        Thread.sleep(50);
      }

      assertTrue(
          clientStore.hasTxs(point),
          "rotation reached the second source and drained its full tx closure");
      assertArrayEquals(
          eb.computeEbHash(),
          clientStore.block(point).orElseThrow().computeEbHash(),
          "the stored EB is byte-exact (hash matches the offered point)");
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
      }
    }
  }
}
