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

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAlive;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression: a <b>silently-stalled backhaul</b> must make {@link RelayUpstreamListener} tear the
 * follow down and free its mux — not park the follow thread forever.
 *
 * <p>Topology-(i): the NAT'd producer dials the relay and serves its chain back; the relay
 * authenticates it, then follows. In production the fly edge proxy sometimes leaves the accepted
 * connection ESTABLISHED-but-dead (no FIN/RST): the producer stops sending. The buggy {@code
 * serve()} set {@code socket.setSoTimeout(0)} (infinite) after auth, so the mux-ingress read
 * blocked forever; the follow parked forever in {@code ChainSyncClient.receiveNext()}; the mux was
 * never removed from {@code activeMuxes} (the {@code finally} was never reached). The window froze
 * and the connection + its threads leaked on every fly-proxy stall — the observed {@code Δ=0 ⚠
 * PARKED} fleet freeze, ~745 blocks behind, that no re-dial recovered.
 *
 * <p>The fake producer here handshakes + runs the {@link RelayAuth} responder (a valid cert — so
 * the relay authenticates it and enters the steady-state follow), then goes <b>wholly silent</b>.
 * With a bounded steady-state read timeout the relay must reap the stalled connection: {@code
 * activeUpstreamConnections()} returns to 0 within the window. Without the fix it stays pinned at 1
 * until this test's {@code await} budget is exhausted (RED).
 */
final class Regression_relay_backhaul_stall_frees_follow {

  private static final long MAGIC = 2L; // Preview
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
   * Dial the relay's upstream port, handshake, run the {@link RelayAuth} responder, send exactly
   * ONE post-auth SDU, then serve NOTHING (no chain, no KeepAlive answers) — a stalled backhaul,
   * seen by the relay as pure silence.
   *
   * <p>The single post-auth SDU is load-bearing (and mirrors {@code RelayServer}'s HS-2 test): the
   * relay's mux-ingress read that was already in flight when the handshake completed still observes
   * the (10 s) handshake-auth timeout, so a producer that goes silent <em>immediately</em> is
   * reaped at 10 s even by the buggy code. Feeding one SDU lets the relay complete that in-flight
   * read and begin a FRESH read governed by the post-auth steady-state timeout — the read the
   * {@code setSoTimeout(0)} bug left infinite. Only then does going silent exercise the real
   * defect.
   */
  private static Mux dialAndAuthThenGoSilent(int port, byte[] authSecret, RelayAuthCert cert) {
    Mux mux = Mux.connectTcp("localhost", port, 5_000, 0, RelayUpstreamListener.UPSTREAM_PROTOCOLS);
    assertInstanceOf(
        HandshakeResult.Accepted.class,
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
    // The relay is the auth initiator; we (the producer) respond so auth SUCCEEDS and the relay
    // enters the steady-state follow — the exact state a real stall wedges.
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                RelayAuth.respond(
                    mux.responderChannel(MiniProtocolId.RELAY_UPSTREAM_AUTH),
                    authSecret,
                    cert,
                    MAGIC);
                // One benign post-auth SDU (a KeepAlive frame), after a short beat so the relay has
                // already raised its socket to the steady-state read timeout. It flushes the
                // relay's
                // in-flight handshake-timeout read; its NEXT read — the one under test — is the
                // steady-state read. Then we send nothing more (the stall).
                Thread.sleep(200);
                mux.responderChannel(MiniProtocolId.KEEP_ALIVE).send(KeepAlive.response(0x1234));
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              } catch (RuntimeException ended) {
                // the relay closed the connection when it reaped us — expected once the fix lands
              }
            });
    return mux;
  }

  @Test
  @Timeout(40)
  void aSilentlyStalledBackhaulIsTornDownNotParkedForever() throws Exception {
    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(0, MAGIC, coldVKey, window, null, running::get)) {
      listener.steadyStateReadTimeoutMillis(
          3_000); // shorten the steady-state backstop for the test
      listener.start();

      Mux producer = dialAndAuthThenGoSilent(listener.port(), authSecret, cert);

      // The producer connected — the relay is serving it (registered in activeMuxes).
      await(() -> listener.activeUpstreamConnections() == 1, 10_000);
      // It survives well past auth (auth is sub-ms local crypto): the relay is genuinely parked in
      // the steady-state follow, not about to drop on an auth reject. 1 s ≪ the 3 s read backstop.
      Thread.sleep(1_000);
      assertEquals(
          1,
          listener.activeUpstreamConnections(),
          "the authenticated producer is followed (parked in steady state)");

      // Now the silent stall must be reaped: the bounded steady-state read timeout tears the
      // connection down and serve()'s finally frees the mux — instead of blocking forever.
      await(() -> listener.activeUpstreamConnections() == 0, 20_000);

      running.set(false);
      producer.close();
    }
  }
}
