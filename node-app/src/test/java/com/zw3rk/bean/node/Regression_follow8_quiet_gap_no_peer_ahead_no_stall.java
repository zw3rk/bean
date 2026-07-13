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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for FOLLOW-8 (2026-07-13 deep review §A) — the single-peer follow stall watchdog must
 * gate on <b>peer-ahead</b>, not raw wall-clock.
 *
 * <p><b>The bug.</b> {@link NodeFollower#runFollowStallWatchdog} fired on <em>any</em> tip frozen
 * past the 12&nbsp;s producer window. On a low-density net (f=0.05 ⇒ mean gap ~20&nbsp;s; the
 * 1&nbsp;s-slot leios net worse) a <em>normal</em> inter-block gap overruns that window, so ~55% of
 * gaps — essentially every block on leios — force-closed the mux, tearing down that connection's
 * diffusion bundle and re-anchoring, for nothing. Same wall-clock-vs-low-density miscalibration as
 * the reverted #177 multi-peer watchdog.
 *
 * <p><b>The fix.</b> The watchdog now fires only when the frozen tip is ALSO strictly behind the
 * peer's advertised tip (a real keepalive-masked fetch-stall — a block exists we are not fetching).
 * A quiet gap where we are level with the peer (peerAhead false) is NOT a stall: a reconnect would
 * get nothing new, so the mux (and its diffusion bundle) is left intact. This drives the production
 * seam directly over a real loopback {@link Mux}, mirroring {@link FollowStallWatchdogWiringTest}:
 * with peerAhead=false a frozen tip must NOT force-close; the positive companion confirms the gate
 * still lets a genuine peer-ahead stall through.
 */
final class Regression_follow8_quiet_gap_no_peer_ahead_no_stall {

  private Mux clientMux;
  private ServerSocket listener;
  private Socket clientSocket;
  private Socket serverSocket;

  @AfterEach
  void tearDown() {
    close(clientMux);
    close(clientSocket);
    close(serverSocket);
    close(listener);
  }

  private static void close(AutoCloseable c) {
    if (c != null) {
      try {
        c.close();
      } catch (Exception ignored) {
        // best-effort
      }
    }
  }

  /** A live loopback mux whose {@code isClosed()} the watchdog reads as "connection alive". */
  private void wire() throws IOException {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    clientSocket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    serverSocket = listener.accept();
    clientSocket.setTcpNoDelay(true);
    serverSocket.setTcpNoDelay(true);
    clientMux =
        new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
    clientMux.start();
  }

  /**
   * THE KEY FIX: a tip frozen well past the window while the peer is NOT ahead (a normal quiet
   * inter-block gap) must NEVER force-close the bearer — no reconnect storm, the diffusion bundle
   * survives. Run the watchdog on a side thread against a FROZEN tip with peerAhead=false for many
   * windows, then assert the mux is still open.
   */
  @Test
  @Timeout(20)
  void aFrozenTipWithNoPeerAheadNeverForceClosesTheBearer() throws Exception {
    wire();

    AtomicBoolean alive = new AtomicBoolean(true);
    Thread watchdog =
        Thread.ofVirtual()
            .name("quiet-gap-watchdog")
            .start(
                () ->
                    NodeFollower.runFollowStallWatchdog(
                        () -> 7L, // frozen tip — no ChainSync progress (a quiet inter-block gap)
                        () -> alive.get() && !clientMux.isClosed(), // connection alive
                        () -> false, // FOLLOW-8: peer is NOT ahead — nothing to fetch, no stall
                        /* stallMillis */ 150L,
                        /* sampleMillis */ 15L,
                        clientMux::close));

    // ~40 windows elapse. A wall-clock watchdog (pre-fix) would have force-closed long ago; the
    // peer-ahead gate must keep the bearer OPEN the whole time.
    Thread.sleep(1_500);
    assertFalse(
        clientMux.isClosed(),
        "a frozen tip with no peer ahead is a normal quiet gap — the watchdog must NOT force-close"
            + " (that would needlessly kill the connection's diffusion bundle)");

    alive.set(false); // end the watchdog with the (simulated) connection
    watchdog.join(2_000);
    assertFalse(clientMux.isClosed(), "the watchdog exited without ever force-closing");
  }

  /**
   * The gate still lets a REAL stall through: the same frozen tip, but now the peer IS ahead (a
   * block exists we are not fetching), must force-close the bearer within the window — the reconnect
   * trigger that keeps the producer's tip fresh.
   */
  @Test
  @Timeout(20)
  void aFrozenTipWithAPeerAheadStillForceClosesTheBearer() throws Exception {
    wire();

    long fired = System.nanoTime();
    NodeFollower.runFollowStallWatchdog(
        () -> 7L, // frozen tip — no ChainSync progress
        () -> !clientMux.isClosed(), // connection alive
        () -> true, // FOLLOW-8: the peer advertised a higher tip — a genuine fetch-stall
        /* stallMillis */ 150L,
        /* sampleMillis */ 15L,
        clientMux::close);
    long elapsedMillis = (System.nanoTime() - fired) / 1_000_000L;

    assertTrue(
        clientMux.isClosed(),
        "a frozen tip the peer has moved past IS a stall — the watchdog force-closes to reconnect");
    assertTrue(
        elapsedMillis < 5_000L,
        "the stall fired at ~the window, not the 135 s mux backstop; took " + elapsedMillis + " ms");
  }
}
