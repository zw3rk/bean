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

import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.node.follow.FollowDial;
import com.zw3rk.bean.node.follow.FollowPolicy;
import com.zw3rk.bean.node.follow.FollowSession;
import com.zw3rk.bean.node.follow.N2nFollowEngine;
import java.util.function.BooleanSupplier;

/**
 * The light relay's producer-follow SHELL (the M58 light-relay): it dials <b>one</b> upstream
 * (bean) and mirrors its chain into a {@link WindowedChainReader} — <b>no fork choice, no ledger,
 * no validation, no mempool</b>. The relay is just one inbound peer to bean (bean uploads each
 * block once to the relay; the relay fans it out to N public peers from its datacenter uplink).
 *
 * <p>The dial / initiator-handshake / keepalive / optional-tx-forward bring-up is the shared {@link
 * FollowSession#followOnce}; the pipelined-ChainSync &rarr; batched-BlockFetch &rarr; window loop
 * is the shared {@link N2nFollowEngine} (both extracted #58 W2.3). This class is just the reconnect
 * loop + backoff around them, and the package-private {@link #syncInto} entry point its callers and
 * tests drive.
 *
 * <p><b>#52-safe by construction:</b> one pinned upstream, no candidate-chain comparison.
 */
public final class RelayFollower {

  private static final int KEEP_ALIVE_COOKIE = 0x1234;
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
    FollowDial dial =
        new FollowDial(
            networkMagic, HANDSHAKE_TIMEOUT_MILLIS, KEEP_ALIVE_COOKIE, /* initialProbe= */ true);
    // A5 (#101): count CONSECUTIVE follow failures so a persistently-throwing upstream (the leios
    // per-block CDDL-shift class — every block decode throws → reconnect) escalates its backoff
    // instead of churning connect→throw→backoff at the base rate forever, burning shared CPU + log
    // on the 1-vCPU box that also carries the healthy nets. A clean session resets the count.
    int consecutiveFailures = 0;
    long lastLoggedBackoff = -1;
    while (running.getAsBoolean()) {
      boolean failed = false;
      try {
        // Ingress producer-follow: fetch EVERY recent block's body (FollowPolicy.ingress() ⇒
        // hotWindow=MAX_VALUE + sole-upstream clear-and-re-anchor), forwarding inbound peer txs up.
        FollowSession.followOnce(
            host,
            port,
            dial,
            window,
            FollowPolicy.ingress(window.maxHeaders() / 2),
            txForward,
            running);
      } catch (RuntimeException disconnect) {
        if (!running.getAsBoolean()) {
          return; // graceful shutdown
        }
        failed = true;
        consecutiveFailures++;
        // Log once per escalation LEVEL (not per attempt): the first disconnect logs, repeats at
        // the
        // same backoff level are silent, each escalation step logs again.
        long backoff = RelayBackoff.backoffMillis(reconnectBackoffMillis, consecutiveFailures);
        if (backoff != lastLoggedBackoff) {
          System.err.printf(
              "relay upstream %s:%d ended; reconnecting in %d ms (%d consecutive failures): %s%n",
              host, port, backoff, consecutiveFailures, disconnect);
          lastLoggedBackoff = backoff;
        }
      }
      if (!failed) {
        consecutiveFailures = 0; // a clean session/return resets escalation to the base cadence
        lastLoggedBackoff = -1;
      }
      // ALWAYS back off before reconnecting — including after a CLEAN return (the upstream said
      // Done, or had no chain yet), not only after an exception. Reconnecting with no delay against
      // an empty/Done peer busy-loops (CPU + log spam + connection churn).
      if (!running.getAsBoolean()) {
        return;
      }
      sleep(RelayBackoff.backoffMillis(reconnectBackoffMillis, consecutiveFailures));
    }
  }

  /**
   * As {@link #follow(String, int, long, WindowedChainReader, BooleanSupplier, long)} but with the
   * <b>egress</b> policy ({@link FollowPolicy#egress}): re-anchor to the upstream's LEADING TIP on
   * (re)connect and follow forward, rather than deep-backfilling history. This is the freshness
   * path for a NETWORK follow (2026-07-17 RCA): a crypto-free relay cannot window pre-Conway era
   * headers (deep backfill throws {@code cannot window an unparsed header … Alonzo}), so the
   * network follow must stay on the current-era leading tip, not sync history. Blocks for the
   * caller's lifetime.
   */
  public static void followEgress(
      String host,
      int port,
      long networkMagic,
      WindowedChainReader window,
      BooleanSupplier running,
      long reconnectBackoffMillis) {
    followLoop(
        host, port, networkMagic, window, running, reconnectBackoffMillis, FollowPolicy.egress());
  }

  /**
   * Recent blocks a network follow keeps in FULL (hot window) so the relay can re-serve their
   * bodies; older ones are header-only (bodies on demand) — mirrors {@link RelaySwarm}.
   */
  private static final int NETWORK_FOLLOW_HOT_WINDOW_BLOCKS = 600;

  /**
   * A relay-side <b>network</b> follow of a public node (the bootstrap), keeping the served window
   * FRESH between the producer's block-pushes (2026-07-17 freshness RCA: the window was filled only
   * by the forge-triggered push, so it froze between forges and a network leader could not
   * intersect it to adopt bean's block). Uses the {@link FollowPolicy#networkFollow} policy —
   * shared-window (co-writes the window with the egress block-push, SKIP not wipe, yields rollback
   * authority) PLUS boundedTipReanchor (re-anchors to the canonical LEADING TIP rather than syncing
   * deep history from genesis, which a crypto-free relay can't window — the pre-Conway Alonzo/Byron
   * failure). So it keeps the window on the canonical tip and rolls forward, but NEVER wipes to
   * origin and yields rollback authority to the producer feed. So it coexists with the egress
   * block-push (bean's forged blocks extend the fresh canonical tip) rather than fighting it.
   * deepBackfill=0 keeps it on the current era (no pre-Conway/Alonzo backfill). Blocks for the
   * caller's lifetime.
   */
  public static void followNetwork(
      String host,
      int port,
      long networkMagic,
      WindowedChainReader window,
      BooleanSupplier running,
      long reconnectBackoffMillis) {
    followLoop(
        host,
        port,
        networkMagic,
        window,
        running,
        reconnectBackoffMillis,
        FollowPolicy.networkFollow(NETWORK_FOLLOW_HOT_WINDOW_BLOCKS));
  }

  /**
   * Shared reconnect loop for the current-era follows (egress / network), parameterised by policy.
   */
  private static void followLoop(
      String host,
      int port,
      long networkMagic,
      WindowedChainReader window,
      BooleanSupplier running,
      long reconnectBackoffMillis,
      FollowPolicy policy) {
    FollowDial dial =
        new FollowDial(
            networkMagic, HANDSHAKE_TIMEOUT_MILLIS, KEEP_ALIVE_COOKIE, /* initialProbe= */ true);
    int consecutiveFailures = 0;
    long lastLoggedBackoff = -1;
    while (running.getAsBoolean()) {
      boolean failed = false;
      try {
        FollowSession.followOnce(host, port, dial, window, policy, null, running);
      } catch (RuntimeException disconnect) {
        if (!running.getAsBoolean()) {
          return;
        }
        failed = true;
        consecutiveFailures++;
        long backoff = RelayBackoff.backoffMillis(reconnectBackoffMillis, consecutiveFailures);
        if (backoff != lastLoggedBackoff) {
          System.err.printf(
              "relay network-follow %s:%d ended; reconnecting in %d ms (%d consecutive): %s%n",
              host, port, backoff, consecutiveFailures, disconnect);
          lastLoggedBackoff = backoff;
        }
      }
      if (!failed) {
        consecutiveFailures = 0;
        lastLoggedBackoff = -1;
      }
      if (!running.getAsBoolean()) {
        return;
      }
      sleep(RelayBackoff.backoffMillis(reconnectBackoffMillis, consecutiveFailures));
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
    int deepBackfillMinHeaders = sharedWindow ? 0 : window.maxHeaders() / 2;
    return N2nFollowEngine.run(
        chainSync,
        blockFetch,
        window,
        new FollowPolicy(hotWindowBlocks, sharedWindow, deepBackfillMinHeaders, false),
        running);
  }

  /**
   * Follow a producer-dial-in link with the <b>egress</b> policy ({@link FollowPolicy#egress}): the
   * relay re-anchors to the producer's LEADING TIP on reconnect instead of following deep history
   * from genesis. This is the win-rate path — the topology-(i) {@code :400x} egress serving a
   * competitive producer, whose forged blocks must diffuse. Package-private so {@code
   * RelayUpstreamListener} and tests drive the real {@link N2nFollowEngine#run} pipeline.
   */
  static int syncIntoEgress(
      ChainSyncClient chainSync,
      BlockFetchClient blockFetch,
      WindowedChainReader window,
      BooleanSupplier running) {
    return N2nFollowEngine.run(chainSync, blockFetch, window, FollowPolicy.egress(), running);
  }

  /** Strip the BlockFetch {@code #6.24(bstr ...)} tag-24 wrapper, yielding the verbatim block. */
  static byte[] unwrap(byte[] cborInCbor) {
    return N2nFollowEngine.unwrap(cborInCbor);
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
