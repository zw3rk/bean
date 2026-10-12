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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.node.FollowParams;
import com.zw3rk.bean.node.NodeFollower;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#124): the leios <em>producer</em> follows via the single-peer {@code --target} path
 * ({@link NodeFollower#follow}), which — unlike the multi-peer follow — had <b>no stall
 * watchdog</b>. When an upstream keeps the mux alive (the KeepAlive mini-protocol, id 8) but stops
 * serving ChainSync roll-forwards, the follow thread blocks in {@code chainSync.receiveNext()}
 * forever: the bearer never times out (KeepAlive is a separate mini-protocol with its own timer),
 * so nothing forces a reconnect. Bean's known tip then goes chronically stale and every forge lands
 * on a stale parent — 166 orphaned / 0 adopted on magic-164. This is the single-peer twin of the
 * multi-peer {@code FollowStallWatchdog} wiring (#69, {@code MultiPeerFollower}), which was never
 * ported to the {@code --target} path.
 *
 * <p>The fix runs a producer-grade {@code FollowStallWatchdog} on a side virtual thread per
 * connection: it samples {@link ChainDb#tipVersion()} and, if the tip stays frozen past the
 * producer window ({@code -Dcardano.bean.follow.stall.millis}, default 12&nbsp;s — deliberately
 * <b>not</b> the multi-peer 150&nbsp;s backstop, which {@link
 * Regression_slow_peer_keeps_follow_behind} documents is far too slow for a producer) while the
 * connection is up, it force-closes the bearer. That throws in the blocked {@code receiveNext()} →
 * the follow's {@code catch} → a short backoff → reconnect + {@code findIntersect} re-anchor.
 *
 * <p>Harness (no network, no oracle — synthetic ground truth): a loopback {@link
 * ServerSocket} "upstream" completes the handshake, keeps answering KeepAlive (so the bearer stays
 * <em>healthy</em> — isolating the stall to ChainSync, exactly the keepalive-masked wedge), and
 * serves ChainSync from an idle reader that intersects then holds the reply open at the tip
 * (AwaitReply) forever. It counts every accepted connection. With a short window the follow must
 * detect the frozen tip and <b>re-dial</b> (a second accept) well inside the test budget. Against
 * the pre-fix code (no watchdog) the second dial never comes — the follow parks on the dead link
 * until the 135&nbsp;s mux read backstop — so the bounded await fails (RED). The progress-then-
 * freeze reset (a stall only after the tip has advanced) is unit-pinned by {@code
 * FollowStallWatchdogTest}; this test pins that the watchdog is actually wired into {@code
 * NodeFollower.follow} and force-reconnects.
 */
final class Regression_single_peer_follow_stall_forces_reconnect {

  private static final long MAGIC = 2L; // Preview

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
   * A bare {@link ServerSocket} upstream: accept, handshake, keep answering KeepAlive, and serve
   * ChainSync/BlockFetch from an idle (empty) chain reader — so it intersects then holds the reply
   * open at the tip forever (the keepalive-masked ChainSync stall). Counts every accepted
   * connection so the test can assert the follow re-dialed.
   */
  private static final class KeepAliveOnlySilentUpstream implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final ChainDbChainReader reader;
    private final AtomicInteger accepts = new AtomicInteger();
    private final AtomicBoolean running = new AtomicBoolean(true);

    KeepAliveOnlySilentUpstream(ChainDb serverChain) throws Exception {
      this.serverSocket = NodeAppLoopbackBind.serverSocket();
      this.reader = new ChainDbChainReader(serverChain);
      Thread.ofVirtual().name("silent-upstream-accept").start(this::acceptLoop);
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    int accepts() {
      return accepts.get();
    }

    private void acceptLoop() {
      while (running.get()) {
        try {
          Socket socket = serverSocket.accept();
          Thread.ofVirtual().name("silent-upstream-serve").start(() -> serveThenHold(socket));
        } catch (Exception closed) {
          return;
        }
      }
    }

    private void serveThenHold(Socket socket) {
      try {
        socket.setTcpNoDelay(true);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        HandshakeResult hs =
            HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
        if (!(hs instanceof HandshakeResult.Accepted)) {
          return;
        }
        // Count the authenticated connection — the "producer connected" event the test watches.
        accepts.incrementAndGet();
        // Answer KeepAlive forever: the bearer stays HEALTHY, so the only thing that can force a
        // reconnect is the new tip-stall watchdog (not a keepalive-timeout reconnect).
        Thread.ofVirtual()
            .name("upstream-keepalive")
            .start(new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
        // Serve ChainSync + BlockFetch from the idle reader: it intersects, then holds the reply
        // open at the tip (AwaitReply) forever — no roll-forward ever. This is the keepalive-masked
        // ChainSync freeze: bearer alive, tip frozen.
        Thread.ofVirtual()
            .name("upstream-chainsync")
            .start(
                new ChainSyncServer(mux.responderChannel(MiniProtocolId.CHAIN_SYNC), reader)::run);
        Thread.ofVirtual()
            .name("upstream-blockfetch")
            .start(
                new BlockFetchServer(mux.responderChannel(MiniProtocolId.BLOCK_FETCH), reader)
                    ::run);
        // Park until the follow tears the connection down (the watchdog fires) or the test ends.
        while (running.get() && !mux.isClosed()) {
          Thread.sleep(50);
        }
      } catch (Exception ended) {
        // the follow dropped us / we were closed — the accept loop handles the re-dial
      } finally {
        try {
          socket.close();
        } catch (Exception ignored) {
          // best-effort
        }
      }
    }

    @Override
    public void close() {
      running.set(false);
      try {
        serverSocket.close();
      } catch (Exception ignored) {
        // best-effort
      }
    }
  }

  @Test
  @Timeout(60)
  void aKeepaliveMaskedChainSyncStallForcesTheSinglePeerFollowToReconnect(@TempDir Path dir)
      throws Exception {
    // Shrink the producer stall window so the test runs fast (default is 12 s).
    String prevStall = System.setProperty("cardano.bean.follow.stall.millis", "1500");
    String prevSample = System.setProperty("cardano.bean.follow.stall.sample.millis", "150");

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (ChainDb serverChain = new ChainDb(new ImmutableDb(dir.resolve("server")), 2160);
        ChainDb clientChain = new ChainDb(new ImmutableDb(dir.resolve("client")), 2160);
        KeepAliveOnlySilentUpstream upstream = new KeepAliveOnlySilentUpstream(serverChain)) {
      follower =
          Thread.ofVirtual()
              .name("test-follower-124")
              .start(
                  () ->
                      NodeFollower.follow(
                          FollowParams.builder(
                                  NodeAppLoopbackBind.host(),
                                  upstream.port(),
                                  MAGIC,
                                  clientChain,
                                  running::get,
                                  200) // short reconnect backoff so the re-dial is prompt
                              .withFallbackStart(Point.ORIGIN)
                              .build()));

      // First dial: the follow connected + handshaked (the upstream counted it).
      await(() -> upstream.accepts() >= 1, 15_000);
      // The keepalive-masked stall must be detected + re-dialed FAST — well inside the 135 s mux
      // read backstop. Without the tip-stall watchdog the second dial only comes at ~135 s, so this
      // bounded await fails (RED).
      await(() -> upstream.accepts() >= 2, 25_000);
      assertTrue(
          upstream.accepts() >= 2,
          "the single-peer follow re-dialed after the upstream keepalive-masked its ChainSync");
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
        follower.join(2_000);
      }
      restore("cardano.bean.follow.stall.millis", prevStall);
      restore("cardano.bean.follow.stall.sample.millis", prevSample);
    }
  }

  private static void restore(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }
}
