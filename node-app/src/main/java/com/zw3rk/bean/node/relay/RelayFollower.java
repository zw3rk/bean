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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.node.follow.FollowPolicy;
import com.zw3rk.bean.node.follow.N2nFollowEngine;
import java.util.function.BooleanSupplier;

/**
 * The light relay's single-upstream follow SHELL (the M58 light-relay): it dials <b>one</b>
 * upstream (bean), handshakes initiator-only (the relay never serves its chain back to its
 * upstream), keeps the connection alive, and mirrors its chain into a {@link WindowedChainReader}
 * via the shared {@link N2nFollowEngine} — <b>no fork choice, no ledger, no validation, no
 * mempool</b>. The relay is just one inbound peer to bean (bean uploads each block once to the
 * relay; the relay fans it out to N public peers from its datacenter uplink).
 *
 * <p>The pipelined-ChainSync &rarr; batched-BlockFetch &rarr; window loop — with the load-bearing
 * AwaitReply accounting, the #32 hot/cold body split, the resume ladder, and the shared-window
 * no-intersection policy — lives in {@link N2nFollowEngine} (extracted #58 W2.3). This class is the
 * dial / handshake / keepalive / optional-tx-forward / reconnect shell around it; {@link #syncInto}
 * is retained as the package-private entry point its callers and tests drive.
 *
 * <p><b>#52-safe by construction:</b> one pinned upstream, no candidate-chain comparison.
 */
public final class RelayFollower {

  private static final int KEEP_ALIVE_COOKIE = 0x1234;
  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;
  private static final int HANDSHAKE_TIMEOUT_MILLIS = 10_000;

  private RelayFollower() {}

  /**
   * Dial {@code host:port}, handshake (initiator-only — the relay never serves its chain back to
   * its upstream), keep the connection alive, and follow it into {@code window}, reconnecting after
   * a drop until {@code running} goes false. Blocks for the caller's lifetime (run it on its own
   * thread).
   */
  public static void follow(
      String host,
      int port,
      long networkMagic,
      WindowedChainReader window,
      BooleanSupplier running,
      long reconnectBackoffMillis) {
    follow(host, port, networkMagic, window, running, reconnectBackoffMillis, null);
  }

  /**
   * As {@link #follow(String, int, long, WindowedChainReader, BooleanSupplier, long)}, additionally
   * pushing buffered inbound peer txs up to the upstream over a TxSubmission2 provider (bean
   * validates/admits them). A {@code null} {@code txForward} follows chain only.
   */
  public static void follow(
      String host,
      int port,
      long networkMagic,
      WindowedChainReader window,
      BooleanSupplier running,
      long reconnectBackoffMillis,
      TxProvider txForward) {
    while (running.getAsBoolean()) {
      try (Mux mux = Mux.connectTcp(host, port, HANDSHAKE_TIMEOUT_MILLIS)) {
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
        if (!(handshake instanceof HandshakeResult.Accepted)) {
          throw new ProtocolException("upstream handshake refused: " + handshake);
        }
        KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
        keepAlive.probe(KEEP_ALIVE_COOKIE); // initial liveness
        Thread.ofVirtual()
            .name("relay-upstream-keepalive")
            .start(() -> periodicKeepAlive(keepAlive, running));
        if (txForward != null) {
          // Push inbound peer txs up to bean (initiator/provider; bean's responder consumes +
          // validates). Ends when this connection drops, like the keepalive prober above.
          Thread.ofVirtual()
              .name("relay-tx-forward")
              .start(
                  () -> {
                    try {
                      new TxSubmission2Client(mux.channel(MiniProtocolId.TX_SUBMISSION2), txForward)
                          .run();
                    } catch (RuntimeException ended) {
                      // connection dropped — the main loop reconnects; end this thread quietly
                    }
                  });
        }

        ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
        // The ingress (producer-follow) path fetches EVERY recent block's body: hotWindow=MAX_VALUE
        // makes the cold-tail header-only branch unreachable (tip - blockNo never reaches MAX), so
        // this stays byte-for-byte the original buffer → BlockFetch → addBlock behaviour.
        syncInto(chainSync, blockFetch, window, running, Integer.MAX_VALUE);
      } catch (RuntimeException disconnect) {
        if (!running.getAsBoolean()) {
          return; // graceful shutdown
        }
        System.err.printf(
            "relay upstream %s:%d ended; reconnecting in %d ms: %s%n",
            host, port, reconnectBackoffMillis, disconnect);
      }
      // ALWAYS back off before reconnecting — including after a CLEAN syncInto return (the upstream
      // said Done, or had no chain yet), not only after an exception. Reconnecting with no delay
      // against an empty/Done peer busy-loops (CPU + log spam + connection churn).
      if (!running.getAsBoolean()) {
        return;
      }
      sleep(reconnectBackoffMillis);
    }
  }

  /**
   * Follow an already-handshaked initiator pair into {@code window}, fetching every block's body
   * (the ingress / sole-upstream behaviour). Thin entry point over {@link N2nFollowEngine#run}
   * (package-private so callers and tests can drive the pipeline against a fake upstream).
   */
  static int syncInto(
      ChainSyncClient chainSync,
      BlockFetchClient blockFetch,
      WindowedChainReader window,
      BooleanSupplier running,
      int hotWindowBlocks) {
    return syncInto(chainSync, blockFetch, window, running, hotWindowBlocks, false);
  }

  /**
   * As {@link #syncInto(ChainSyncClient, BlockFetchClient, WindowedChainReader, BooleanSupplier,
   * int)}, with explicit control of the no-intersection policy on a window that may have multiple
   * writers (a swarm follower passes {@code sharedWindow=true}). Delegates to {@link
   * N2nFollowEngine#run}; the hot-window + shared-window semantics are documented on {@link
   * FollowPolicy}.
   */
  static int syncInto(
      ChainSyncClient chainSync,
      BlockFetchClient blockFetch,
      WindowedChainReader window,
      BooleanSupplier running,
      int hotWindowBlocks,
      boolean sharedWindow) {
    return N2nFollowEngine.run(
        chainSync, blockFetch, window, new FollowPolicy(hotWindowBlocks, sharedWindow), running);
  }

  /** Strip the BlockFetch {@code #6.24(bstr ...)} tag-24 wrapper, yielding the verbatim block. */
  static byte[] unwrap(byte[] cborInCbor) {
    return N2nFollowEngine.unwrap(cborInCbor);
  }

  private static void periodicKeepAlive(KeepAliveClient keepAlive, BooleanSupplier running) {
    try {
      while (running.getAsBoolean()) {
        sleep(KEEP_ALIVE_INTERVAL_MILLIS);
        if (!running.getAsBoolean()) {
          return;
        }
        keepAlive.probe(KEEP_ALIVE_COOKIE);
      }
    } catch (RuntimeException ended) {
      // the connection dropped — the main follow loop handles the reconnect; end this prober
      // quietly
    }
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
