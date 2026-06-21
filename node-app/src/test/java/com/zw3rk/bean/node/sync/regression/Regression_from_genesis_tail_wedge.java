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
package com.zw3rk.bean.node.sync.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.node.sync.FromGenesisSync;
import java.util.ArrayDeque;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Regression — the from-genesis tail-wedge (RCA:
 * lode/research/performance/from-genesis-tail-wedge-rca.md).
 *
 * <p>{@code FromGenesisSync.collectUnit} pipelines up to {@code depth} {@code MsgRequestNext}. At
 * the peer's tip the reply is {@code MsgAwaitReply} — an <em>intermediate</em> reply; the peer then
 * sends nothing more (chain-sync {@code MustReply}) until the chain extends. The drain loop {@code
 * while (received < sent)} set {@code tip=true} but did <b>not</b> break, so it kept calling the
 * <b>blocking</b> {@code receiveNext()} for the remaining outstanding pipelined requests — which
 * the peer will not answer. The {@code sync-header} virtual thread parked in {@code collectUnit ->
 * receiveNext} forever, never returned the partial final unit, so the producer loop never exited
 * and its {@code finally} never set {@code totalUnits}; the consumer then waited on the
 * never-produced final unit indefinitely. Reproduced on both Preview and mainnet (unbounded/to-tip
 * runs); bounded {@code --max} runs escaped via the {@code seq*unitSize < maxBlocks} loop guard.
 *
 * <p>Fix: at the tip (the first non-RollForward) {@code collectUnit} returns the points gathered so
 * far instead of draining orphaned pipelined requests. A short/empty unit then signals the tip to
 * the producer, which breaks and sets {@code totalUnits}, so the consumer completes cleanly.
 *
 * <p>These drive the pure tip-drain control flow with a scripted source that <b>throws</b> if read
 * past the tip (modelling the never-answered {@code MustReply}, so the wedge is a deterministic
 * test failure rather than a hang). {@link #tipAwaitReplyReturnsPartialWithoutDrainingOrphans}
 * fails against the un-fixed "drain the rest".
 */
final class Regression_from_genesis_tail_wedge {

  /**
   * A scripted chain-sync source: yields {@code replies} in order, then throws (the peer blocks).
   */
  private static final class ScriptedSource implements FromGenesisSync.ChainSyncSource {
    private final ArrayDeque<ChainSyncMessage> replies;
    int sends = 0;
    int receives = 0;

    ScriptedSource(ChainSyncMessage... replies) {
      this.replies = new ArrayDeque<>(List.of(replies));
    }

    @Override
    public void sendRequestNext() {
      sends++;
    }

    @Override
    public ChainSyncMessage receiveNext() {
      receives++;
      if (replies.isEmpty()) {
        // The peer is at its tip (MustReply): it sends nothing more until a new block. A real
        // receiveNext would BLOCK here forever — model it as an immediate failure so the wedge is a
        // deterministic test failure, not a hang.
        throw new AssertionError(
            "receiveNext called past the tip — collectUnit drained orphaned pipelined requests the "
                + "peer will not answer (the tail-wedge)");
      }
      return replies.poll();
    }
  }

  private static ChainSyncMessage rollForward(int slot) {
    return new ChainSyncMessage.RollForward(new byte[] {(byte) slot}, null);
  }

  /** Test extractor: a RollForward -> a Point at the slot encoded in its first header byte. */
  private static final Function<ChainSyncMessage.RollForward, Point> TO_POINT =
      rf -> new Point(rf.header()[0] & 0xff, new byte[] {rf.header()[0]});

  @Test
  void tipAwaitReplyReturnsPartialWithoutDrainingOrphans() {
    // 3 blocks, then the peer's tip (AwaitReply). The source throws on any further receive.
    ScriptedSource src =
        new ScriptedSource(
            rollForward(1), rollForward(2), rollForward(3), new ChainSyncMessage.AwaitReply());

    List<Point> pts = FromGenesisSync.collectUnit(src, /* n= */ 1000, /* pipeline= */ 8, TO_POINT);

    assertEquals(3, pts.size(), "returns exactly the blocks delivered before the tip");
    assertEquals(
        4, src.receives, "stops at the AwaitReply — must NOT read past the tip (the wedge)");
  }

  @Test
  void emptyUnitWhenTipImmediately() {
    ScriptedSource src = new ScriptedSource(new ChainSyncMessage.AwaitReply());
    List<Point> pts = FromGenesisSync.collectUnit(src, 1000, 8, TO_POINT);
    assertTrue(pts.isEmpty(), "tip on the first reply -> empty unit (signals tip to the producer)");
    assertEquals(1, src.receives);
  }

  @Test
  void rollBackwardAlsoStopsTheDrain() {
    ScriptedSource src =
        new ScriptedSource(rollForward(1), new ChainSyncMessage.RollBackward(Point.ORIGIN, null));
    List<Point> pts = FromGenesisSync.collectUnit(src, 1000, 8, TO_POINT);
    assertEquals(1, pts.size(), "a non-RollForward (e.g. a rollback) also stops the drain");
  }

  @Test
  void fullUnitWhenNoTipNeverOverReads() {
    // Exactly n RollForwards, no tip: the full unit is collected and the source is never over-read.
    ChainSyncMessage[] rfs = new ChainSyncMessage[5];
    for (int i = 0; i < 5; i++) {
      rfs[i] = rollForward(i + 1);
    }
    ScriptedSource src = new ScriptedSource(rfs);

    List<Point> pts = FromGenesisSync.collectUnit(src, /* n= */ 5, /* pipeline= */ 3, TO_POINT);

    assertEquals(5, pts.size(), "all n blocks collected");
    assertEquals(5, src.receives, "exactly n receives — pipelining never over-reads beyond n");
    assertTrue(src.sends <= 5, "total requests never exceed n (no fetched-but-discarded point)");
  }
}
