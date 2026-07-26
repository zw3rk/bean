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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.follow.N2nFollowEngine;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (#146 — P2.2 body-fetch latency): get bean's forged block to the consumers FIRST.
 *
 * <p><b>The measured problem (2026-07-05).</b> After the Phase 0-1 fork-choice fixes, leios's win
 * rate stayed ~20% because orphaned forges have {@code n_pulls=0} while the adopted competitor had
 * {@code n_pulls=2}: consumers pull whichever body arrives first (demand-driven, first-seen). Two
 * serialisation points delayed bean's body:
 *
 * <ul>
 *   <li><b>(a) producer&rarr;relay flush-at-tip.</b> {@link N2nFollowEngine} buffers RollForward
 *       and fires BlockFetch only on batch-fill ({@link N2nFollowEngine#FETCH_BATCH_BLOCKS}) or the
 *       next AwaitReply — so at the tip (pipeline {@code target==1}, the single-feed) the one block
 *       that matters waited ~1 extra ChainSync RTT. The fix flushes the single buffered block
 *       IMMEDIATELY when {@code target==1}, while a real bulk-catch-up backlog ({@code target>1})
 *       keeps batching.
 *   <li><b>(b) swarm body fetch.</b> {@code SwarmBodyFetcher} opened a fresh TCP + handshake per
 *       body, SERIALLY, at a 5 s connect timeout — a slow/unreachable first peer serialised the
 *       pull for seconds. The fix fans the request out to the peers in PARALLEL over pooled,
 *       pre-authenticated muxes with a sub-second deadline that fails soft.
 * </ul>
 *
 * <p>Reference: {@code ouroboros-network BlockFetch/Decision.hs:251} — BlockFetch runs on a forked
 * decision thread and re-fetches a new tip's body immediately, concurrent with the next ChainSync
 * request.
 */
final class Regression_146_body_fetch_latency {

  private static final long MAGIC = 2L; // Preview

  // ---- part (a): N2nFollowEngine flush-at-tip
  // -----------------------------------------------------

  @Test
  void atTipTargetOneFlushesTheSingleBufferedBlockImmediately() {
    // At/near the tip the pipeline requests exactly ONE block (target==1, the :256 single-feed).
    // The
    // single buffered hot block must flush to a BlockFetch IMMEDIATELY — waiting for the 32-block
    // batch-fill or the next AwaitReply costs that block ~1 ChainSync RTT (#146(a)).
    assertTrue(
        N2nFollowEngine.flushHotBatchNow(1, 1),
        "a single buffered block at the tip (target==1) flushes immediately, not batched");
  }

  @Test
  void bulkCatchUpTargetAboveOneKeepsBatching() {
    // During bulk catch-up (target>1) a partial batch must NOT flush early — it keeps batching to
    // FETCH_BATCH_BLOCKS so BlockFetch stays amortised over the backlog (no throughput regression).
    assertFalse(
        N2nFollowEngine.flushHotBatchNow(1, 2),
        "one buffered block mid-bulk-catch-up (target>1) keeps batching");
    assertFalse(
        N2nFollowEngine.flushHotBatchNow(N2nFollowEngine.FETCH_BATCH_BLOCKS - 1, 100),
        "a not-yet-full batch during a deep catch-up keeps batching");
  }

  @Test
  void aFullBatchAlwaysFlushesRegardlessOfTarget() {
    assertTrue(
        N2nFollowEngine.flushHotBatchNow(N2nFollowEngine.FETCH_BATCH_BLOCKS, 100),
        "a full batch flushes during bulk catch-up");
    assertTrue(
        N2nFollowEngine.flushHotBatchNow(N2nFollowEngine.FETCH_BATCH_BLOCKS, 1),
        "a full batch flushes at the tip");
  }

  // ---- part (b): swarm parallel fan-out + sub-second deadline
  // -------------------------------------

  @Test
  @Timeout(15)
  void slowFirstPeerDoesNotSerializeTheSwarmBodyFetch() {
    byte[] fastBody = {1, 2, 3, 4};
    byte[] slowBody = {9, 9, 9, 9};
    // The FIRST peer only answers after 2 s (the serial 5 s-connect worst case); a later peer is
    // fast. Parallel fan-out must take the FAST peer's body sub-second, not serialise behind the
    // slow first peer.
    SwarmBodyFetcher.PeerBodyFetch peers =
        (host, point) -> {
          if ("fast".equals(host)) {
            return Optional.of(fastBody);
          }
          sleep(2000);
          return Optional.of(slowBody);
        };
    SwarmBodyFetcher fetcher = new SwarmBodyFetcher(() -> List.of("slow", "fast"), peers);

    long startNanos = System.nanoTime();
    Optional<byte[]> body = fetcher.fetch(Point.at(1L, new byte[] {7}));
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

    assertTrue(body.isPresent(), "the fast peer served the body");
    assertArrayEquals(
        fastBody, body.get(), "took the FAST peer's body, not the slow first peer's (parallel)");
    assertTrue(
        elapsedMillis < 1000,
        "parallel fan-out returned sub-second, not serialised behind the slow peer (was "
            + elapsedMillis
            + " ms)");
    fetcher.close();
  }

  @Test
  @Timeout(15)
  void allSlowPeersFailSoftWithinTheSubSecondDeadline() {
    // Every peer stalls past the deadline: the fetch must fail soft (return empty) sub-second so
    // the
    // consumer's next on-demand pull retries — it must NOT block for the peers' full latency.
    SwarmBodyFetcher.PeerBodyFetch allSlow =
        (host, point) -> {
          sleep(2000);
          return Optional.of(new byte[] {1});
        };
    SwarmBodyFetcher fetcher = new SwarmBodyFetcher(() -> List.of("a", "b"), allSlow);

    long startNanos = System.nanoTime();
    Optional<byte[]> body = fetcher.fetch(Point.at(1L, new byte[] {7}));
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

    assertTrue(body.isEmpty(), "no peer answered within the deadline — fail soft (empty)");
    assertTrue(
        elapsedMillis < 1500,
        "the sub-second deadline bounded the fetch (was " + elapsedMillis + " ms)");
    fetcher.close();
  }

  // ---- part (b): pooled, pre-authenticated muxes
  // -------------------------------------------------

  @Test
  @Timeout(30)
  void theSwarmConnectionPoolReusesOneAuthenticatedMuxAcrossBodyFetches() throws Exception {
    List<Blk> chain = RelayChainFixtures.chain(3);
    WindowedChainReader producer = new WindowedChainReader(100, 100);
    for (Blk b : chain) {
      assertTrue(producer.addBlock(b.followBlock()), "seed producer block " + b.blockNo());
    }
    try (RelayServer up = new RelayServer(0, MAGIC, producer);
        SwarmConnectionPool pool = new SwarmConnectionPool(up.port(), MAGIC)) {
      up.start();

      Optional<byte[]> body1 = pool.fetch("localhost", chain.get(1).point());
      Optional<byte[]> body2 = pool.fetch("localhost", chain.get(2).point());

      assertArrayEquals(chain.get(1).body(), body1.orElseThrow(), "body 1 fetched + verified");
      assertArrayEquals(chain.get(2).body(), body2.orElseThrow(), "body 2 fetched + verified");
      assertEquals(
          1,
          pool.connectionsOpened(),
          "the pool reused ONE pre-authenticated mux across both pulls — no re-dial per body"
              + " (#146)");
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
