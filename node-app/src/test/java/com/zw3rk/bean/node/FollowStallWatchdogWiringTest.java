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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * #124: the single-peer follow stall watchdog <em>mechanism</em>, over a real loopback {@link Mux}.
 * A fast, deterministic companion to {@link Regression_single_peer_follow_stall_forces_reconnect
 * regression} (which drives the whole {@code NodeFollower.follow} loop): this drives the extracted
 * production seam {@link NodeFollower#runFollowStallWatchdog} directly, proving the crux — a real
 * ChainSync read blocked on a live bearer (the peer went silent, exactly like the follow) is
 * <b>unblocked</b> when the watchdog force-closes the mux on a frozen tip. That force-close is what
 * throws in the follow's {@code receiveNext()} and drives the reconnect.
 */
final class FollowStallWatchdogWiringTest {

  private Mux clientMux;
  private Mux serverMux;
  private ServerSocket listener;
  private Socket clientSocket;
  private Socket serverSocket;

  @AfterEach
  void tearDown() {
    close(clientMux);
    close(serverMux);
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

  private void wire() throws IOException {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    clientSocket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    serverSocket = listener.accept();
    clientSocket.setTcpNoDelay(true);
    serverSocket.setTcpNoDelay(true);
    clientMux =
        new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
    serverMux =
        new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
    clientMux.start();
    serverMux.start();
  }

  @Test
  @Timeout(20)
  void aFrozenTipForceClosesTheBearerAndUnblocksTheBlockedRead() throws Exception {
    wire();

    // A real ChainSync read blocked on the live bearer: the "server" never sends a reply, so the
    // client parks in receiveNext() exactly as the follow loop does under a keepalive-masked stall.
    // The force-close must make it throw — the reconnect trigger.
    CountDownLatch readUnblocked = new CountDownLatch(1);
    Thread blockedReader =
        Thread.ofVirtual()
            .name("blocked-chainsync-read")
            .start(
                () -> {
                  ChainSyncClient client =
                      new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));
                  try {
                    client.receiveNext(); // blocks: the peer sends nothing (silent)
                  } catch (RuntimeException forcedClosed) {
                    readUnblocked.countDown(); // force-close threw here → the reconnect trigger
                  }
                });

    // Give the reader a moment to actually park in the blocking read before the watchdog runs.
    Thread.sleep(200);
    assertTrue(blockedReader.isAlive(), "the ChainSync read must be blocked (peer is silent)");

    // Run the watchdog with a FROZEN tip (42, never changes) and a short window. The connection is
    // up (the mux is not closed), so it must fire and force-close the bearer.
    long fired = System.nanoTime();
    NodeFollower.runFollowStallWatchdog(
        () -> 42L, // frozen tip version — no ChainSync progress
        () -> !clientMux.isClosed(), // "connection alive"
        () -> true, // FOLLOW-8: peer-ahead — this isolates the force-close MECHANISM (a real stall)
        /* stallMillis */ 300L,
        /* sampleMillis */ 30L,
        clientMux::close); // force-close on the detected stall
    long elapsedMillis = (System.nanoTime() - fired) / 1_000_000L;

    assertTrue(clientMux.isClosed(), "the watchdog force-closed the bearer on the frozen tip");
    assertTrue(
        readUnblocked.await(5, TimeUnit.SECONDS),
        "force-closing the bearer must throw in the blocked ChainSync read (the reconnect"
            + " trigger)");
    // Fired at ~the window, not the 135 s mux read backstop — the whole point for a producer.
    assertTrue(
        elapsedMillis < 5_000L,
        "the stall was detected within the window (~300 ms), not the 135 s backstop; took "
            + elapsedMillis
            + " ms");
  }

  @Test
  @Timeout(20)
  void doesNotFireWhileTheTipKeepsAdvancing() throws Exception {
    wire();

    // A tip that advances every sample must NEVER trip the watchdog: a healthy catch-up (blocks
    // rolling forward) is not a stall. We let the watchdog run briefly against an advancing tip and
    // assert the bearer stays open, then stop it by flipping "connection alive".
    AtomicBoolean alive = new AtomicBoolean(true);
    long[] tip = {0L};
    Thread watchdog =
        Thread.ofVirtual()
            .name("advancing-tip-watchdog")
            .start(
                () ->
                    NodeFollower.runFollowStallWatchdog(
                        () -> {
                          tip[0]++; // the tip advances on every sample — genuine progress
                          return tip[0];
                        },
                        alive::get,
                        () -> true, // peer-ahead: even so, an advancing tip resets the window → no fire
                        /* stallMillis */ 200L,
                        /* sampleMillis */ 20L,
                        clientMux::close));

    Thread.sleep(1_000); // ~50 samples, all showing progress
    assertTrue(!clientMux.isClosed(), "an advancing tip must never trip the watchdog");

    alive.set(false); // end the watchdog with the (simulated) connection
    watchdog.join(2_000);
    assertTrue(!clientMux.isClosed(), "the watchdog exited without ever force-closing");
  }
}
