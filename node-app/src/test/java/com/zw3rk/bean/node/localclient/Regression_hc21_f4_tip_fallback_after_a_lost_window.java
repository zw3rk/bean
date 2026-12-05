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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.AcquireOutcome;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.Acquisition;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * HC21 F4 (owner decision 2026-11-21: the tip fallback). With past points served, the UTxO can lose
 * points of the window: after a REALIGN restart the LSM runs stay ahead of the chain and a pin
 * below the flushed frontier is refused ({@code UtxoPinRegistry.register}); after an inexact
 * rollback or realign no exact handle exists ({@code MultiForkUtxoSink.currentHandleExact}). The
 * pin source here models both. Before the fix every acquire then ended the connection. Now:
 *
 * <ul>
 *   <li>{@code VolatileTip} acquires through the tip-only path (upstream never fails it);
 *   <li>{@code ImmutableTip} does too while the anchor is the tip, else it is refused ({@code
 *       PointTooOld}, as with past points off) instead of ending the connection;
 *   <li>a {@code SpecificPoint} in the lost range is refused ({@code PointTooOld}); the tip itself
 *       goes the tip-only path; points outside the window keep the usual rule;
 *   <li>once the window is pinnable again the full past-point path is back.
 * </ul>
 */
final class Regression_hc21_f4_tip_fallback_after_a_lost_window {

  private static final long MAGIC = 2;
  private static final int K = 4;

  private static final byte[] GET_CHAIN_POINT =
      new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray();

  /** A journaled chain whose UTxO pins only at slots at or above a frontier, while exact. */
  private static final class Node {
    final LedgerStateTracker tracker =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"), 0, 0, 0, 16);
    final List<LedgerPoint> chain = new ArrayList<>();
    final Map<LedgerPoint, Long> blockNos = new HashMap<>();
    final AtomicInteger utxoPinned = new AtomicInteger();
    final AtomicInteger utxoReleased = new AtomicInteger();
    volatile long frontier = Long.MIN_VALUE; // REALIGN: pins below the flushed frontier refused
    volatile boolean exact = true; // inexact rollback/realign: no exact handle at all
    final LocalStateQueryDispatcher dispatcher;

    Node() {
      tracker.ledgerState().seedJournalAnchor(point(9));
      blockNos.put(point(9), 9L);
      ChainReader reader =
          new ChainReader() {
            @Override
            public Tip tip() {
              LedgerPoint p = chain.isEmpty() ? point(9) : chain.get(chain.size() - 1);
              return new Tip(new Point(p.slot(), p.hash()), blockNos.get(p));
            }

            @Override
            public Optional<Point> findIntersect(List<Point> points) {
              return Optional.empty();
            }

            @Override
            public Optional<ServedHeader> nextHeader(Point cursor) {
              return Optional.empty();
            }

            @Override
            public Optional<byte[]> block(Point point) {
              return Optional.empty();
            }
          };
      ChainNodeQueryState live = new ChainNodeQueryState(reader, null);
      dispatcher = new LocalStateQueryDispatcher(MAGIC, live, () -> Era.CONWAY);
      dispatcher.bindPastPoints(
          new PastPointResolver(
              tracker,
              null,
              p -> {
                if (!exact || p.slot() < frontier) {
                  return Optional.empty();
                }
                utxoPinned.incrementAndGet();
                return Optional.of(
                    new PastPointResolver.PinnedUtxo(
                        new SnapshotUtxoView() {
                          @Override
                          public byte[] byTxIn(byte[] txInSetCbor) {
                            return new CborWriter().writeUInt(p.slot()).toByteArray();
                          }

                          @Override
                          public byte[] byAddress(byte[] addressSetCbor) {
                            return byTxIn(addressSetCbor);
                          }
                        },
                        utxoReleased::incrementAndGet));
              },
              live,
              reader,
              p ->
                  blockNos.containsKey(p) ? OptionalLong.of(blockNos.get(p)) : OptionalLong.empty(),
              p -> Optional.of(Era.CONWAY),
              PastPointResolver.AdoptionOrdering.NONE,
              K,
              () -> true));
    }

    LedgerPoint extend(long slot) {
      LedgerPoint p = point(slot);
      long parentNo = chain.isEmpty() ? 9L : blockNos.get(chain.get(chain.size() - 1));
      tracker.applyBlock(p, conwayBlock());
      chain.add(p);
      blockNos.put(p, parentNo + 1);
      return p;
    }

    LedgerPoint tip() {
      return chain.isEmpty() ? point(9) : chain.get(chain.size() - 1);
    }

    int ledgerPins() {
      return tracker.ledgerState().pinCount();
    }

    int utxoPinsHeld() {
      return utxoPinned.get() - utxoReleased.get();
    }
  }

  private static Node chainOf(int blocks) {
    Node n = new Node();
    for (int i = 1; i <= blocks; i++) {
      n.extend(10 + i);
    }
    return n;
  }

  private static LedgerPoint point(long slot) {
    return point(slot, 0);
  }

  private static LedgerPoint point(long slot, int fork) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    hash[1] = (byte) fork;
    return new LedgerPoint(slot, hash);
  }

  private static byte[] pointCbor(LedgerPoint p) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(p.slot())
        .writeBytes(p.hash())
        .toByteArray();
  }

  /** {@code [7, [header, [], [], {}, []]]}: an empty Conway block. */
  private static byte[] conwayBlock() {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1)
            .writeUInt(1)
            .writeBytes(new byte[32])
            .writeBytes(new byte[32])
            .writeBytes(new byte[32])
            .writeArrayHeader(2)
            .writeBytes(new byte[64])
            .writeBytes(new byte[80])
            .writeUInt(1)
            .writeBytes(new byte[32])
            .writeArrayHeader(4)
            .writeBytes(new byte[32])
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(new byte[64])
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(new byte[448])
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  /**
   * The tip-only path's session: it holds no ledger or UTxO pin and answers the tip it acquired.
   */
  private static void assertTipOnly(Node n, Acquisition a, LedgerPoint at) {
    assertEquals(AcquireOutcome.ACQUIRED, a.outcome());
    assertEquals(0, n.ledgerPins(), "the tip-only path holds no ledger pin");
    assertEquals(0, n.utxoPinsHeld(), "nor a UTxO pin");
    assertArrayEquals(pointCbor(at), a.session().answer(GET_CHAIN_POINT));
    a.release().run();
  }

  @Test
  void afterARealignVolatileTipAcquiresThroughTheTipOnlyPath() {
    Node n = chainOf(6); // slots 11..16; window 12 (anchor), 13..16
    n.frontier = 18; // REALIGN restart: the LSM runs are ahead of the chain
    assertTipOnly(n, n.dispatcher.acquireSession(null, false), n.tip());
  }

  @Test
  void afterAnInexactRollbackVolatileTipAcquiresThroughTheTipOnlyPath() {
    Node n = chainOf(6);
    n.exact = false; // no exact handle anywhere
    assertTipOnly(n, n.dispatcher.acquireSession(null, false), n.tip());
  }

  @Test
  void immutableTipFallsBackWhileTheAnchorIsTheTip() {
    Node n = new Node(); // nothing folded: the window is the journal anchor alone (slot 9)
    n.frontier = 18;
    assertTipOnly(n, n.dispatcher.acquireSession(null, true), point(9));
  }

  @Test
  void immutableTipIsRefusedNotTheConnectionWhileTheAnchorIsLostBelowTheTip() {
    Node n = chainOf(6);
    n.frontier = 18;
    assertEquals(
        AcquireOutcome.POINT_TOO_OLD,
        n.dispatcher.acquireSession(null, true).outcome(),
        "the anchor cannot be served: refused, as with past points off");
    assertEquals(0, n.ledgerPins());
    assertEquals(0, n.utxoPinsHeld());
  }

  @Test
  void aSpecificPointInTheLostRangeIsRefusedAndTheRestFollowTheRule() {
    Node n = chainOf(6); // window 12..16
    n.frontier = 15; // 12..14 lost, 15..16 pinnable
    assertEquals(
        AcquireOutcome.POINT_TOO_OLD,
        n.dispatcher.acquireSession(pointCbor(point(13)), false).outcome(),
        "a point the UTxO lost is older than what is served");
    assertEquals(0, n.ledgerPins(), "a refused point leaves no pin");
    Acquisition at15 = n.dispatcher.acquireSession(pointCbor(point(15)), false);
    assertEquals(AcquireOutcome.ACQUIRED, at15.outcome(), "a pinnable point takes the full path");
    assertEquals(1, n.ledgerPins());
    assertArrayEquals(pointCbor(point(15)), at15.session().answer(GET_CHAIN_POINT));
    at15.release().run();
    assertEquals(
        AcquireOutcome.POINT_NOT_ON_CHAIN,
        n.dispatcher.acquireSession(pointCbor(point(14, 1)), false).outcome(),
        "another fork in the window range: not on chain, as before");
    assertEquals(
        AcquireOutcome.POINT_TOO_OLD,
        n.dispatcher.acquireSession(pointCbor(point(11)), false).outcome(),
        "below the anchor: too old, as before");
  }

  @Test
  void aSpecificPointAtTheTipFallsBackWhenTheTipIsLost() {
    Node n = chainOf(6);
    n.exact = false;
    assertTipOnly(n, n.dispatcher.acquireSession(pointCbor(n.tip()), false), n.tip());
  }

  @Test
  void theFullPathIsBackOnceTheWindowIsPinnableAgain() {
    Node n = chainOf(6); // 11..16
    n.frontier = 18;
    assertTipOnly(n, n.dispatcher.acquireSession(null, false), n.tip());
    for (long slot = 17; slot <= 25; slot++) {
      n.extend(slot); // window 21 (anchor) .. 25, all at or above the frontier
    }
    Acquisition tip = n.dispatcher.acquireSession(null, false);
    assertEquals(AcquireOutcome.ACQUIRED, tip.outcome());
    assertEquals(1, n.ledgerPins(), "VolatileTip takes the full past-point path again");
    assertEquals(1, n.utxoPinsHeld());
    tip.release().run();
    Acquisition anchor = n.dispatcher.acquireSession(null, true);
    assertEquals(AcquireOutcome.ACQUIRED, anchor.outcome(), "ImmutableTip is the anchor again");
    assertArrayEquals(pointCbor(point(21)), anchor.session().answer(GET_CHAIN_POINT));
    anchor.release().run();
    Acquisition past = n.dispatcher.acquireSession(pointCbor(point(23)), false);
    assertEquals(AcquireOutcome.ACQUIRED, past.outcome());
    assertArrayEquals(pointCbor(point(23)), past.session().answer(GET_CHAIN_POINT));
    past.release().run();
    assertEquals(0, n.ledgerPins());
    assertEquals(0, n.utxoPinsHeld());
  }

  @Test
  void fallbacksAndLostRefusalsAreCountedOnMetrics() {
    Node n = chainOf(6);
    n.frontier = 18;
    long tip = PastPointFallbacks.count("volatile_tip", false);
    long immutable = PastPointFallbacks.count("immutable_tip", false);
    long lost = PastPointFallbacks.lostRefused.get();
    n.dispatcher.acquireSession(null, false).release().run();
    assertEquals(tip + 1, PastPointFallbacks.count("volatile_tip", false));
    n.dispatcher.acquireSession(null, true); // the anchor is lost below the tip: refused
    assertEquals(lost + 1, PastPointFallbacks.lostRefused.get());
    assertEquals(immutable, PastPointFallbacks.count("immutable_tip", false), "not a fallback");
    n.dispatcher.acquireSession(pointCbor(point(13)), false);
    assertEquals(lost + 2, PastPointFallbacks.lostRefused.get());
    String text = PastPointMetrics.render("serving", 0, true, 0, 0, 0);
    assertTrue(
        text.contains(
            "bean_lsq_past_point_fallback_acquires_total{target=\"volatile_tip\"} "
                + (tip + 1)
                + "\n"),
        text);
    assertTrue(text.contains("bean_lsq_past_point_lost_refusals_total " + (lost + 2) + "\n"), text);
  }
}
