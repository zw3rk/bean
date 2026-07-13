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
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (review RELAY-7 — the single admission permit lets a live-but-useless producer session
 * lock out re-dials): a producer session that froze keepalive-<b>ALIVE</b> but carry-FROZEN holds
 * the sole serve slot, so a re-dialing producer was <em>instantly closed</em> at accept until the
 * slowest carry watchdog (180 s) reaped the stale session — 180 s of lost carry every freeze.
 *
 * <p>The fix is <b>newest-wins</b>: a newly <em>authenticated</em> dial-in preempts the incumbent
 * (the dialer just re-proved it is the genuine producer, so the stale session must yield). This
 * drives the real {@link RelayUpstreamListener} over TCP: an authenticated incumbent holds the slot
 * with a frozen tip, then a second authenticated producer re-dials serving a LONGER chain and must
 * take over — advancing the window past the frozen tip — WITHOUT the carry watchdog (left at its
 * production default here, so it cannot fire within the test budget; only preemption can recover).
 *
 * <p>Before the fix the re-dial is instant-closed at accept (the permit is held), so its handshake
 * never completes and the window never advances (RED). After the fix it preempts and carry advances
 * (GREEN). The companion {@code
 * anUnauthenticatedOverCapDialInDoesNotPreemptTheAuthenticatedIncumbent} in {@link
 * RelayUpstreamListenerTest} covers the security half — an impostor never preempts.
 */
final class Regression_relay7_authenticated_redial_preempts_frozen_holder {

  private static final long MAGIC = 2L; // Preview — default 180 s watchdog, never fires in-budget
  private static final long EXPIRES = 4_102_444_800L; // 2100-01-01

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

  /** Dial the relay's upstream port, handshake, run the auth responder, and serve {@code db}. */
  private Mux dialAndServe(int port, ChainDb db) {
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
                // the relay closed us when the newer dial-in preempted — expected for the incumbent
              }
            });
    // Serve the chain AND answer KeepAlive — the backhaul stays ALIVE (the frozen-but-alive state
    // that RELAY-7 says must NOT lock out a re-dial).
    N2nResponders.start(mux, new ChainDbChainReader(db), null);
    return mux;
  }

  @Test
  @Timeout(60)
  void aSecondAuthenticatedDialInPreemptsTheFrozenHolderOfTheSoleSlot(@TempDir Path dir)
      throws Exception {
    int k = 5;
    // The incumbent producer's chain (blocks 0..k-1). It answers KeepAlive but never extends it —
    // the live-but-useless session RELAY-7 is about; it holds the sole admission permit.
    ChainDb incumbentDb = new ChainDb(new ImmutableDb(dir.resolve("incumbent")), 2160);
    RelayChainFixtures.seed(incumbentDb, RelayChainFixtures.chain(k));
    // The re-dial serves a strictly LONGER chain (0..k+2) so its take-over is unambiguous: only a
    // followed re-dial can advance the window past the incumbent's frozen tip.
    ChainDb redialDb = new ChainDb(new ImmutableDb(dir.resolve("redial")), 2160);
    RelayChainFixtures.seed(redialDb, RelayChainFixtures.chain(k + 3));

    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(0, MAGIC, coldVKey, window, null, running::get)) {
      // Leave the carry watchdog at its production default (180 s): it CANNOT fire within the test
      // budget, so the re-dial can only take over via RELAY-7 newest-wins preemption, never a reap.
      listener.start();

      // 1) The incumbent authenticates, is followed to its (frozen) tip, and holds the sole slot.
      Mux incumbent = dialAndServe(listener.port(), incumbentDb);
      await(() -> window.headerCount() == k, 20_000);
      assertEquals(k - 1L, window.tip().blockNo(), "the relay followed the incumbent to its tip");
      await(() -> listener.availableAdmissionPermits() == 0, 5_000);

      // 2) A newly AUTHENTICATED producer re-dials. Before the fix it is instant-closed at accept
      //    (the permit is held) and dialAndServe's handshake throws (RED). After the fix it
      // preempts
      //    the frozen holder and takes over — the window advances past the frozen tip, and the
      //    displaced incumbent is torn down (only the re-dial remains active).
      Mux redial = dialAndServe(listener.port(), redialDb);
      await(() -> window.tip().blockNo() == k + 2L, 30_000);
      assertTrue(
          window.tip().blockNo() > k - 1L,
          "newest-wins: the authenticated re-dial advanced the window past the frozen tip");
      await(() -> listener.activeUpstreamConnections() == 1, 10_000);

      running.set(false);
      incumbent.close();
      redial.close();
    }
    incumbentDb.close();
    redialDb.close();
  }
}
