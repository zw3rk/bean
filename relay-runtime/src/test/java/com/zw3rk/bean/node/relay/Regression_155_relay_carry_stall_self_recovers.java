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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#155): a producer follow whose backhaul stays keepalive-<b>ALIVE</b> while the
 * followed chain <b>FREEZES</b> must self-recover — the relay must tear the stalled follow down and
 * let a fresh dial-in re-establish carry, WITHOUT a manual {@code fly machine restart}.
 *
 * <p>This is the failure {@link Regression_relay_backhaul_stall_frees_follow} does <em>not</em>
 * cover. There the producer goes wholly silent, so the bounded steady-state socket read timeout
 * reaps it. Here the producer keeps <b>answering KeepAlive</b> (a full {@link N2nResponders} serve)
 * but serves a <b>static</b> chain that never advances — the keepalive-alive-but-carry-frozen state
 * the field surfaced on the leios {@code :4003} egress. Neither existing backstop catches it:
 *
 * <ul>
 *   <li>the {@code #90} keepalive prober keeps SUCCEEDING (the producer answers), so it never
 *       reaps;
 *   <li>the steady-state socket read timeout never fires — the ~1 s KeepAlive traffic keeps the
 *       shared TCP socket busy, so its per-read idle timeout is continually refreshed even though
 *       the ChainSync sub-stream is starved.
 * </ul>
 *
 * <p>So the read timeout is deliberately left at its production default here: only the #155
 * carry-progress watchdog can recover carry within the test budget. Without it the session stays
 * pinned in {@code activeMuxes} forever (carry frozen), and the single admission slot it holds
 * rejects every producer re-dial (RED). With it, the watchdog closes the mux, the finally frees the
 * admission slot, and a fresh dial-in follows the producer's now-longer chain (GREEN).
 */
final class Regression_155_relay_carry_stall_self_recovers {

  private static final long MAGIC = 164L; // leios / Musashi — the network that surfaced this
  private static final long EXPIRES = 4_102_444_800L;

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private final byte[] coldSecret = seed(0x11);
  private final byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);
  private final byte[] authSecret = seed(0x22);
  private final RelayAuthCert cert =
      RelayAuthCert.issue(coldSecret, Ed25519.derivePublicKey(authSecret), 0, MAGIC, EXPIRES);

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  /**
   * Dial the relay's upstream port, handshake, run the {@link RelayAuth} responder, then serve
   * {@code db} via the full {@link N2nResponders} — which KEEPS answering KeepAlive (so the #90
   * prober can never reap us) while the chain stays exactly as seeded (frozen carry).
   */
  private static Mux dialAndServeAliveButFrozen(
      int port, byte[] authSecret, RelayAuthCert cert, ChainDb db) {
    Mux mux = Mux.connectTcp("localhost", port, 5_000, 0, RelayUpstreamListener.UPSTREAM_PROTOCOLS);
    assertInstanceOf(
        HandshakeResult.Accepted.class,
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                RelayAuth.respond(
                    mux.responderChannel(MiniProtocolId.RELAY_UPSTREAM_AUTH),
                    authSecret,
                    cert,
                    MAGIC);
              } catch (RuntimeException ended) {
                // the relay closed us when the watchdog reaped the stall — expected
              }
            });
    // Serve the chain AND answer KeepAlive — the backhaul stays ALIVE; only the tip is frozen.
    N2nResponders.start(mux, new ChainDbChainReader(db), null);
    return mux;
  }

  @Test
  @Timeout(60)
  void aKeepAliveAliveButCarryFrozenFollowIsReapedAndAReDialRecoversCarry(@TempDir Path dir)
      throws Exception {
    int k = 5;
    // The producer's INITIAL chain (blocks 0..k-1). It answers KeepAlive but never extends this.
    ChainDb frozenDb = new ChainDb(new ImmutableDb(dir.resolve("frozen")), 2160);
    RelayChainFixtures.seed(frozenDb, RelayChainFixtures.chain(k));

    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(0, MAGIC, coldVKey, window, null, running::get)) {
      // Leave the steady-state read timeout at its production default — a KeepAlive-alive backhaul
      // never trips it, so ONLY the carry watchdog can recover here. Drive the watchdog fast.
      listener.producerFollowStallDeadlineMillis(800);
      listener.carryWatchdogIntervalMillis(100);
      listener.start();

      // 1) The producer connects, authenticates, and is followed to its (frozen) tip.
      Mux frozen = dialAndServeAliveButFrozen(listener.port(), authSecret, cert, frozenDb);
      await(() -> window.headerCount() == k, 20_000);
      assertEquals(k - 1L, window.tip().blockNo(), "the relay followed the producer to its tip");
      assertEquals(1, listener.activeUpstreamConnections(), "the producer follow is active");

      // 2) The chain is frozen but KeepAlive stays alive — the #90 prober and the read timeout
      //    cannot reap it. Only the carry-progress watchdog does, so the stalled session is torn
      //    down and its admission slot is freed for a re-dial.
      await(() -> listener.activeUpstreamConnections() == 0, 30_000);
      await(() -> listener.availableAdmissionPermits() == 1, 5_000);
      frozen.close();

      // 3) The producer re-dials (a fresh dial-in) serving a now-LONGER chain — carry must recover
      //    WITHOUT any manual intervention: the relay accepts the re-dial and advances the window.
      ChainDb grownDb = new ChainDb(new ImmutableDb(dir.resolve("grown")), 2160);
      List<Blk> grown = RelayChainFixtures.chain(k + 3); // extends the frozen chain (0..k+2)
      RelayChainFixtures.seed(grownDb, grown);

      Mux redial = dialAndServeAliveButFrozen(listener.port(), authSecret, cert, grownDb);
      await(() -> window.tip().blockNo() == k + 2L, 30_000);
      assertTrue(
          window.tip().blockNo() > k - 1L,
          "carry recovered: the re-dial advanced the window past the frozen tip");

      running.set(false);
      redial.close();
      grownDb.close();
    }
    frozenDb.close();
  }
}
