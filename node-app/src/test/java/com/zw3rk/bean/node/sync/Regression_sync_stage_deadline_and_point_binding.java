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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A-HIGH-06 / A-HIGH-07 (2026-08-17 pre-publication catalogue) — the from-genesis sync's protocol
 * receives were <b>untimed</b> and its fetched blocks were never bound to the points it asked for.
 *
 * <p><b>A-HIGH-06.</b> {@code MuxChannel.receive} parks in {@code awaitUninterruptibly} and the sync
 * runs its own 20 s KeepAlive prober on every bearer, so bytes keep flowing and the mux's 135 s read
 * timeout never fires: a peer that answers KeepAlive but stops serving BlockFetch/ChainSync held its
 * fetch slot (or the single header stream, which paces the whole sync) <b>forever</b>. {@link
 * FromGenesisSync#withDeadline} bounds each stage; the worker's existing failure path then penalizes
 * the peer, re-queues the unit for another slot, and closes the bearer — which is also what unblocks
 * the abandoned read (it cannot be interrupted).
 *
 * <p><b>A-HIGH-07.</b> A served range was accepted on COUNT alone, so a peer could substitute a
 * same-length run from a fork. {@link FromGenesisSync#verifyServedRange} anchors the first and last
 * block to the requested points (two hashes per unit); the store's now fail-closed chain-link check
 * covers the interior.
 */
final class Regression_sync_stage_deadline_and_point_binding {

  // ------------------------------------------------------------------- A-HIGH-06: the deadline

  @Test
  @Timeout(30)
  void aStageThatNeverReturnsOverrunsItsDeadlineInsteadOfParkingForever() throws Exception {
    ExecutorService pool =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("test-deadline-", 0).factory());
    CountDownLatch release = new CountDownLatch(1);
    try {
      long t0 = System.nanoTime();
      ProtocolException overran =
          assertThrows(
              ProtocolException.class,
              () ->
                  FromGenesisSync.withDeadline(
                      pool,
                      () -> {
                        release.await(); // the keepalive-masked stall: a receive that never returns
                        return "never";
                      },
                      200,
                      "block-fetch unit 7 from peer-x"),
              "an untimed receive that never returns must overrun its deadline, not park forever");
      long elapsedMillis = (System.nanoTime() - t0) / 1_000_000L;
      assertTrue(
          elapsedMillis < 10_000,
          "the caller was released promptly (took " + elapsedMillis + " ms)");
      assertTrue(
          overran.getMessage().contains("deadline"),
          "the failure names the deadline so the operator sees the stall: " + overran.getMessage());
      assertTrue(
          overran.getMessage().contains("block-fetch unit 7 from peer-x"),
          "…and names the stage + peer: " + overran.getMessage());
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  @Timeout(30)
  void aStageThatCompletesInsideTheDeadlineReturnsItsValue() {
    ExecutorService pool =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("test-deadline-", 0).factory());
    try {
      List<byte[]> served = List.of(new byte[] {1}, new byte[] {2});
      assertSame(
          served,
          FromGenesisSync.withDeadline(pool, () -> served, 30_000, "block-fetch unit 1"),
          "a peer that serves inside the deadline is unaffected");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  @Timeout(30)
  void aStageFailureIsRethrownUnchangedSoTheRetryPathIsUnchanged() {
    ExecutorService pool =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("test-deadline-", 0).factory());
    ProtocolException reset = new ProtocolException("mux channel 3 closed");
    try {
      ProtocolException thrown =
          assertThrows(
              ProtocolException.class,
              () ->
                  FromGenesisSync.withDeadline(
                      pool,
                      () -> {
                        throw reset;
                      },
                      30_000,
                      "block-fetch unit 2"),
              "the call's own failure still reaches the worker's connection-error path");
      assertSame(reset, thrown, "rethrown unchanged — not wrapped as a deadline overrun");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void theDefaultStageDeadlineSitsUnderTheMuxReadTimeout() {
    // The deadline only helps if it fires BEFORE the (masked) socket timeout it substitutes for.
    assertTrue(
        FromGenesisSync.DEFAULT_STAGE_DEADLINE_MILLIS
            < com.zw3rk.bean.network.mux.Mux.DEFAULT_READ_TIMEOUT_MILLIS,
        "the stage deadline must be tighter than the mux read timeout it stands in for");
  }

  // -------------------------------------------------------------- A-HIGH-07: the point binding

  private static List<byte[]> alonzoBlocks() throws IOException {
    try (InputStream in =
        Regression_sync_stage_deadline_and_point_binding.class.getResourceAsStream(
            "/immutable/preview-alonzo-head.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /immutable/preview-alonzo-head.cbor not found");
      }
      List<byte[]> blocks = new ArrayList<>();
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(in.readAllBytes())) {
        blocks.add(b.raw());
      }
      return blocks;
    }
  }

  private static List<Point> pointsOf(List<byte[]> blocks) {
    List<Point> points = new ArrayList<>();
    for (byte[] b : blocks) {
      points.add(new Point(0L, ChainStore.headerHashOf(b)));
    }
    return points;
  }

  @Test
  void aServedRangeThatDoesNotMatchTheRequestedEndpointsIsRefused() throws IOException {
    List<byte[]> blocks = alonzoBlocks();
    List<Point> requested = pointsOf(blocks);

    // The right COUNT, but the range's last block is not the one we asked for (the fork-substitution
    // shape the count-only check accepted).
    List<byte[]> substitutedTail = List.of(blocks.get(0), blocks.get(1), blocks.get(1));
    ProtocolException refusedTail =
        assertThrows(
            ProtocolException.class,
            () -> FromGenesisSync.verifyServedRange(substitutedTail, requested, "peer-x"),
            "a served range whose LAST block is not the requested point must be refused");
    assertTrue(
        refusedTail.getMessage().contains("last"), "names which endpoint: " + refusedTail);

    List<byte[]> substitutedHead = List.of(blocks.get(1), blocks.get(1), blocks.get(2));
    assertThrows(
        ProtocolException.class,
        () -> FromGenesisSync.verifyServedRange(substitutedHead, requested, "peer-x"),
        "a served range whose FIRST block is not the requested point must be refused");
  }

  @Test
  void theCorrectlyServedRangeIsAccepted() throws IOException {
    List<byte[]> blocks = alonzoBlocks();
    // The blocks BlockFetch delivers are #6.24-wrapped; the worker unwraps before checking.
    List<byte[]> bare = new ArrayList<>();
    for (byte[] b : blocks) {
      bare.add(FromGenesisSync.unwrap(b));
    }
    assertEquals(blocks.size(), bare.size(), "unwrap is 1:1");
    FromGenesisSync.verifyServedRange(bare, pointsOf(blocks), "peer-x");
    // …and a single-block unit (first == last) is accepted too.
    FromGenesisSync.verifyServedRange(
        List.of(bare.get(2)), List.of(pointsOf(blocks).get(2)), "peer-x");
    assertTrue(
        Arrays.equals(
            ChainStore.headerHashOf(bare.get(2)), ChainStore.headerHashOf(blocks.get(2))),
        "an already-bare block is passed through by unwrap");
  }
}
