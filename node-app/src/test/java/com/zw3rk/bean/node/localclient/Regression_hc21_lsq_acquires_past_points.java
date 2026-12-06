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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.AcquireOutcome;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.Acquisition;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryMessage;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryServer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC21 (owner decision 2026-11-18): LocalStateQuery acquires any point of the k-window and answers
 * every query of the session at that point, as upstream (ouroboros-consensus 0ce94ef21 {@code
 * Storage/LedgerDB/V2.hs:613-643}; {@code MiniProtocol/LocalStateQuery/Server.hs:43-81}).
 *
 * <p>Upstream oracle ({@code test/consensus-test/.../LocalStateQuery/Server.hs:154-184}): {@code
 * PointNotOnChain} is wrong for an on-chain point, {@code PointTooOld} is wrong for a point at or
 * after the immutable tip, and the tip targets never fail. A held acquisition answers its point
 * while the chain grows and rolls back past it; release, re-acquire and the end of the connection
 * release what it holds.
 */
final class Regression_hc21_lsq_acquires_past_points {

  private static final long MAGIC = 2;
  private static final int K = 4;

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) clientMux.close();
    if (serverMux != null) serverMux.close();
  }

  /** A chain of journaled empty Conway blocks, the UTxO pins it hands out, and a dispatcher. */
  private static final class Node {
    final LedgerStateTracker tracker =
        new LedgerStateTracker(
            new LedgerState(), EpochSchedule.forNetwork("preview"), 0, 0, 0, 16);
    final List<LedgerPoint> chain = new ArrayList<>();
    final Map<LedgerPoint, Long> blockNos = new HashMap<>();
    final AtomicInteger utxoPinned = new AtomicInteger();
    final AtomicInteger utxoReleased = new AtomicInteger();
    final AtomicBoolean serving = new AtomicBoolean(true);
    final LocalStateQueryDispatcher dispatcher;
    final ChainNodeQueryState liveState;

    /** The dispatcher of a default node: no resolver bound, the tip-only acquire. */
    LocalStateQueryDispatcher unbound() {
      return new LocalStateQueryDispatcher(MAGIC, liveState, () -> Era.CONWAY);
    }

    Node() {
      tracker.ledgerState().seedJournalAnchor(point(9, 0));
      blockNos.put(point(9, 0), 9L);
      ChainReader reader =
          new ChainReader() {
            @Override
            public Tip tip() {
              LedgerPoint p = chain.isEmpty() ? point(9, 0) : chain.get(chain.size() - 1);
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
      liveState = live;
      dispatcher = new LocalStateQueryDispatcher(MAGIC, live, () -> Era.CONWAY);
      dispatcher.bindPastPoints(
          new PastPointResolver(
              tracker,
              null,
              p -> {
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
              p -> blockNos.containsKey(p) ? OptionalLong.of(blockNos.get(p)) : OptionalLong.empty(),
              p -> Optional.of(Era.CONWAY),
              PastPointResolver.AdoptionOrdering.NONE,
              K,
              serving::get));
    }

    LedgerPoint extend(long slot, int fork) {
      LedgerPoint p = point(slot, fork);
      long parentNo =
          chain.isEmpty() ? 9L : blockNos.get(chain.get(chain.size() - 1));
      tracker.applyBlock(p, conwayBlock());
      chain.add(p);
      blockNos.put(p, parentNo + 1);
      return p;
    }

    void rollbackTo(LedgerPoint p) {
      tracker.rollbackTo(p);
      while (!chain.isEmpty() && !chain.get(chain.size() - 1).equals(p)) {
        chain.remove(chain.size() - 1);
      }
    }

    int ledgerPins() {
      return tracker.ledgerState().pinCount();
    }
  }

  private static LedgerPoint point(long slot, int fork) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    hash[1] = (byte) fork;
    return new LedgerPoint(slot, hash);
  }

  private static byte[] pointCbor(LedgerPoint p) {
    return new CborWriter().writeArrayHeader(2).writeUInt(p.slot()).writeBytes(p.hash()).toByteArray();
  }

  private static final byte[] GET_CHAIN_POINT = new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray();
  private static final byte[] GET_CHAIN_BLOCK_NO =
      new CborWriter().writeArrayHeader(1).writeUInt(2).toByteArray();

  private static byte[] chainPointAnswer(LedgerPoint p) {
    return pointCbor(p);
  }

  private static byte[] blockNoAnswer(long no) {
    return new CborWriter().writeArrayHeader(2).writeUInt(1).writeUInt(no).toByteArray();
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

  private static Node chainOf(int blocks) {
    Node n = new Node();
    for (int i = 1; i <= blocks; i++) {
      n.extend(10 + i, 0);
    }
    return n;
  }

  @Test
  void theWindowAndEveryFailureFollowUpstream() {
    Node n = chainOf(10); // slots 11..20; k = 4: window 16 (anchor), 17..20
    LedgerPoint anchor = n.chain.get(5);
    LedgerPoint tip = n.chain.get(9);
    for (int i = 5; i <= 9; i++) {
      LedgerPoint p = n.chain.get(i);
      Acquisition a = n.dispatcher.acquireSession(pointCbor(p), false);
      assertEquals(AcquireOutcome.ACQUIRED, a.outcome(), "window point " + p);
      assertArrayEquals(chainPointAnswer(p), a.session().answer(GET_CHAIN_POINT));
      assertArrayEquals(blockNoAnswer(n.blockNos.get(p)), a.session().answer(GET_CHAIN_BLOCK_NO));
      a.release().run();
    }
    Acquisition imm = n.dispatcher.acquireSession(null, true);
    assertEquals(AcquireOutcome.ACQUIRED, imm.outcome(), "ImmutableTip never fails");
    assertArrayEquals(chainPointAnswer(anchor), imm.session().answer(GET_CHAIN_POINT));
    imm.release().run();
    Acquisition vol = n.dispatcher.acquireSession(null, false);
    assertEquals(AcquireOutcome.ACQUIRED, vol.outcome(), "VolatileTip never fails");
    assertArrayEquals(chainPointAnswer(tip), vol.session().answer(GET_CHAIN_POINT));
    vol.release().run();
    // Below the anchor's slot: too old, on chain or not.
    assertEquals(
        AcquireOutcome.POINT_TOO_OLD,
        n.dispatcher.acquireSession(pointCbor(n.chain.get(4)), false).outcome());
    assertEquals(
        AcquireOutcome.POINT_TOO_OLD,
        n.dispatcher.acquireSession(pointCbor(point(12, 7)), false).outcome());
    // At or after the anchor's slot but not in the window: not on chain.
    assertEquals(
        AcquireOutcome.POINT_NOT_ON_CHAIN,
        n.dispatcher.acquireSession(pointCbor(point(anchor.slot(), 7)), false).outcome(),
        "the anchor's slot with another hash");
    assertEquals(
        AcquireOutcome.POINT_NOT_ON_CHAIN,
        n.dispatcher.acquireSession(pointCbor(point(18, 7)), false).outcome(),
        "another fork inside the window");
    assertEquals(
        AcquireOutcome.POINT_NOT_ON_CHAIN,
        n.dispatcher.acquireSession(pointCbor(point(99, 0)), false).outcome(),
        "a future slot");
    assertEquals(
        AcquireOutcome.POINT_TOO_OLD,
        n.dispatcher
            .acquireSession(new CborWriter().writeArrayHeader(0).toByteArray(), false)
            .outcome(),
        "Origin, once the anchor is a block");
    assertEquals(0, n.ledgerPins(), "failures and releases hold nothing");
    assertEquals(n.utxoPinned.get(), n.utxoReleased.get());
  }

  @Test
  void aHeldAcquisitionAnswersItsPointWhileTheChainGrowsAndRollsBackPastIt() {
    Node n = chainOf(6); // 11..16
    LedgerPoint held = n.chain.get(4); // slot 15
    Acquisition a = n.dispatcher.acquireSession(pointCbor(held), false);
    assertEquals(AcquireOutcome.ACQUIRED, a.outcome());
    LocalStateQueryHandler session = a.session();
    n.extend(17, 0);
    n.extend(18, 0);
    assertArrayEquals(chainPointAnswer(held), session.answer(GET_CHAIN_POINT));
    // Orphan it: roll back below it and fold a competing branch past its slot.
    n.rollbackTo(n.chain.get(2)); // slot 13
    n.extend(14, 1);
    n.extend(15, 1);
    n.extend(16, 1);
    assertArrayEquals(chainPointAnswer(held), session.answer(GET_CHAIN_POINT));
    assertArrayEquals(blockNoAnswer(n.blockNos.get(held)), session.answer(GET_CHAIN_BLOCK_NO));
    assertEquals(
        AcquireOutcome.POINT_NOT_ON_CHAIN,
        n.dispatcher.acquireSession(pointCbor(held), false).outcome(),
        "a fresh acquire of the orphaned point fails");
    // And past the window: many blocks later the session still answers its point.
    for (int s = 17; s < 40; s++) {
      n.extend(s, 1);
    }
    assertArrayEquals(chainPointAnswer(held), session.answer(GET_CHAIN_POINT));
    assertTrue(n.ledgerPins() >= 1);
    a.release().run();
    a.release().run(); // idempotent
    assertEquals(0, n.ledgerPins());
    assertEquals(1, n.utxoReleased.get());
  }

  @Test
  void offTheDispatcherKeepsTheTipOnlyAcquireAndCountsTheShadow() {
    Node n = chainOf(6);
    n.serving.set(false);
    long refused = PastPointShadow.liveRefused.get();
    int pinnedBefore = n.utxoPinned.get();
    assertEquals(
        AcquireOutcome.POINT_TOO_OLD,
        n.dispatcher.acquireSession(pointCbor(n.chain.get(4)), false).outcome(),
        "off: only the exact tip acquires");
    // HC21 review F1: a refused acquire is counted, never captured (no lock, no pin).
    assertTrue(PastPointShadow.liveRefused.get() > refused, "the shadow counted the refusal");
    assertEquals(pinnedBefore, n.utxoPinned.get(), "a refused acquire pins no UTxO");
    assertEquals(0, n.ledgerPins(), "a refused acquire pins no ledger state");
    Acquisition tip = n.dispatcher.acquireSession(null, false);
    assertEquals(AcquireOutcome.ACQUIRED, tip.outcome());
    long agreed = PastPointShadow.agreed.get();
    assertArrayEquals(
        chainPointAnswer(n.chain.get(5)), tip.session().answer(GET_CHAIN_POINT));
    assertTrue(PastPointShadow.agreed.get() > agreed, "the pinned session agreed at the tip");
    tip.release().run();
    assertEquals(0, n.ledgerPins());
  }

  // ---- CN56 / CN57 / CN58: the default-off gate (owner ruling: stays off) ---------------------

  /**
   * CN56, both flag states. Off (no resolver, or a resolver that is not serving): a past point is
   * refused PointTooOld and the gate counter shows it. On: the same acquire is served and the
   * counter stays still.
   */
  @Test
  void cn56PastPointAcquireOffIsRefusedAndCountedOnIsServed() {
    Node n = chainOf(10);
    byte[] past = pointCbor(n.chain.get(7));
    long before = PastPointFallbacks.tipOnlyPastPointRefused.get();
    // off, default node: no resolver bound
    assertEquals(AcquireOutcome.POINT_TOO_OLD, n.unbound().acquireSession(past, false).outcome());
    assertEquals(before + 1, PastPointFallbacks.tipOnlyPastPointRefused.get());
    // off, shadow bound but not serving
    n.serving.set(false);
    assertEquals(
        AcquireOutcome.POINT_TOO_OLD, n.dispatcher.acquireSession(past, false).outcome());
    assertEquals(before + 2, PastPointFallbacks.tipOnlyPastPointRefused.get());
    // the tip itself is granted off and is not counted as a refusal
    Acquisition tip = n.unbound().acquireSession(pointCbor(n.chain.get(9)), false);
    assertEquals(AcquireOutcome.ACQUIRED, tip.outcome());
    tip.release().run();
    assertEquals(before + 2, PastPointFallbacks.tipOnlyPastPointRefused.get());
    // on
    n.serving.set(true);
    Acquisition a = n.dispatcher.acquireSession(past, false);
    assertEquals(AcquireOutcome.ACQUIRED, a.outcome());
    assertArrayEquals(chainPointAnswer(n.chain.get(7)), a.session().answer(GET_CHAIN_POINT));
    a.release().run();
    assertEquals(before + 2, PastPointFallbacks.tipOnlyPastPointRefused.get());
  }

  /**
   * CN57, both flag states: ImmutableTip off is refused once a block is adopted (counted); on it
   * is served at the window anchor.
   */
  @Test
  void cn57ImmutableTipOffIsRefusedAndCountedOnIsServed() {
    Node n = chainOf(10);
    long before = PastPointFallbacks.tipOnlyImmutableTipRefused.get();
    assertEquals(AcquireOutcome.POINT_TOO_OLD, n.unbound().acquireSession(null, true).outcome());
    assertEquals(before + 1, PastPointFallbacks.tipOnlyImmutableTipRefused.get());
    n.serving.set(false);
    assertEquals(AcquireOutcome.POINT_TOO_OLD, n.dispatcher.acquireSession(null, true).outcome());
    assertEquals(before + 2, PastPointFallbacks.tipOnlyImmutableTipRefused.get());
    n.serving.set(true);
    Acquisition imm = n.dispatcher.acquireSession(null, true);
    assertEquals(AcquireOutcome.ACQUIRED, imm.outcome());
    assertArrayEquals(chainPointAnswer(n.chain.get(5)), imm.session().answer(GET_CHAIN_POINT));
    imm.release().run();
    assertEquals(before + 2, PastPointFallbacks.tipOnlyImmutableTipRefused.get());
  }

  /** CN58, GetUTxOByTxIn through QueryIfCurrent Conway: {@code [0,[0,[6,[15,<txins>]]]]}. */
  private static final byte[] GET_UTXO_BY_TXIN =
      new CborWriter()
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeArrayHeader(2)
          .writeUInt(6)
          .writeArrayHeader(2)
          .writeUInt(15)
          .writeArrayHeader(0)
          .toByteArray();

  /**
   * CN58, both flag states. On, a content query of a held session answers from its pinned UTxO
   * (the test's pin answers its own slot) however far the chain moves. Off, a tip session's
   * content query reads the live state (this node's live UTxO source is empty), so it does not.
   */
  @Test
  void cn58ContentQueriesAreAnsweredFromThePinOnlyWhenPastPointsServe() {
    Node n = chainOf(10);
    LedgerPoint held = n.chain.get(7);
    Acquisition on = n.dispatcher.acquireSession(pointCbor(held), false);
    assertEquals(AcquireOutcome.ACQUIRED, on.outcome());
    n.extend(21, 0);
    n.extend(22, 0);
    byte[] pinned = on.session().answer(GET_UTXO_BY_TXIN);
    on.release().run();
    // Off: a tip acquire on the unbound dispatcher answers the content query from the live state.
    Acquisition off = n.unbound().acquireSession(null, false);
    assertEquals(AcquireOutcome.ACQUIRED, off.outcome());
    // This node's live UTxO source is unbound, so the default-off session (which reads the mutable
    // live state) answers the empty map; the pinned one answers from its pin.
    byte[] live = off.session().answer(GET_UTXO_BY_TXIN);
    off.release().run();
    assertArrayEquals(new byte[] {(byte) 0x81, (byte) 0xa0}, live, "default-off: live state");
    assertTrue(
        !java.util.Arrays.equals(pinned, live),
        "past points on: the answer comes from the pin at the held point");
  }

  /** The gate counters are exported next to the shadow's on /metrics (mode off included). */
  @Test
  void theDefaultOffRefusalCountersAreExported() {
    String text = PastPointMetrics.render("off", 0, false, 0, 0, 0);
    assertTrue(text.contains("bean_lsq_tip_only_refused_acquires_total{kind=\"past_point\"} "));
    assertTrue(text.contains("bean_lsq_tip_only_refused_acquires_total{kind=\"immutable_tip\"} "));
  }

  /**
   * HC21 review F1: a shadowed session held across tip movement holds no pin once it can no
   * longer compare — the capture goes at the first query after the tip moved, the session keeps
   * answering live, and blocks folded past the journal and k afterwards leave nothing held.
   */
  @Test
  void aShadowedSessionHeldAcrossTipMovementHoldsNoPin() {
    Node n = chainOf(6);
    n.serving.set(false);
    long held = PastPointShadow.capturesHeld.get();
    Acquisition tip = n.dispatcher.acquireSession(null, false);
    assertEquals(AcquireOutcome.ACQUIRED, tip.outcome());
    assertEquals(1, n.ledgerPins(), "while comparing the shadow holds a ledger pin");
    assertEquals(1, n.utxoPinned.get() - n.utxoReleased.get(), "and a UTxO pin");
    assertEquals(held + 1, PastPointShadow.capturesHeld.get());
    assertArrayEquals(chainPointAnswer(n.chain.get(5)), tip.session().answer(GET_CHAIN_POINT));
    n.extend(17, 0);
    long released = PastPointShadow.releasedEarly.get();
    // The live tip-only session answers the tip it acquired (PinnedTipState), as on master.
    assertArrayEquals(
        chainPointAnswer(n.chain.get(5)),
        tip.session().answer(GET_CHAIN_POINT),
        "the session passes the live answer through");
    assertTrue(PastPointShadow.releasedEarly.get() > released, "released at the first move");
    assertEquals(0, n.ledgerPins(), "no ledger pin once the tip moved");
    assertEquals(n.utxoPinned.get(), n.utxoReleased.get(), "no UTxO pin once the tip moved");
    assertEquals(held, PastPointShadow.capturesHeld.get());
    for (int slot = 18; slot < 18 + 40; slot++) { // past the journal (16) and k (4)
      n.extend(slot, 0);
      assertArrayEquals(chainPointAnswer(n.chain.get(5)), tip.session().answer(GET_CHAIN_POINT));
    }
    assertEquals(0, n.ledgerPins(), "still nothing held");
    assertEquals(n.utxoPinned.get(), n.utxoReleased.get());
    tip.release().run();
    assertEquals(n.utxoPinned.get(), n.utxoReleased.get(), "the release does not release twice");
    assertEquals(held, PastPointShadow.capturesHeld.get());
  }

  /**
   * HC21 re-check R2: the chain store takes a block before the UTxO applies it and the ledger
   * commits it, so while the ledger tip still names the pinned point the live UTxO may already be
   * a block ahead. A query in that window is not compared (a false disagreement), it is skipped.
   */
  @Test
  void aShadowedQueryIsNotComparedWhileTheChainStoreLeadsTheLedger() {
    Node n = chainOf(6);
    n.serving.set(false);
    Acquisition tip = n.dispatcher.acquireSession(null, false);
    assertEquals(AcquireOutcome.ACQUIRED, tip.outcome());
    // The chain store holds the next block; the ledger has not committed it.
    LedgerPoint stored = point(17, 0);
    n.blockNos.put(stored, n.blockNos.get(n.chain.get(5)) + 1);
    n.chain.add(stored);
    long compared = PastPointShadow.compared.get();
    long moved = PastPointShadow.skippedMoved.get();
    tip.session().answer(GET_CHAIN_POINT);
    assertEquals(compared, PastPointShadow.compared.get(), "not compared while the store leads");
    assertTrue(PastPointShadow.skippedMoved.get() > moved, "counted as a moved tip");
    assertEquals(0, n.ledgerPins(), "and the capture is released");
    tip.release().run();
  }

  /**
   * HC21 review F1: a shadowed session that never queries again is released by the sweep once the
   * tip moved (the sweeper runs it every {@link PastPointShadow#SWEEP_SECONDS} s; run directly
   * here), and a later query passes the live answer through.
   */
  @Test
  void anIdleShadowedSessionIsReleasedByTheSweepOnceTheTipMoved() {
    Node n = chainOf(6);
    n.serving.set(false);
    Acquisition tip = n.dispatcher.acquireSession(null, false);
    assertEquals(AcquireOutcome.ACQUIRED, tip.outcome());
    PastPointShadow.sweepNow();
    assertEquals(1, n.ledgerPins(), "the tip has not moved: the sweep keeps the capture");
    n.extend(17, 0);
    long swept = PastPointShadow.releasedBySweep.get();
    PastPointShadow.sweepNow();
    assertTrue(PastPointShadow.releasedBySweep.get() > swept, "the sweep released it");
    assertEquals(0, n.ledgerPins(), "no ledger pin after the sweep");
    assertEquals(n.utxoPinned.get(), n.utxoReleased.get(), "no UTxO pin after the sweep");
    assertArrayEquals(chainPointAnswer(n.chain.get(5)), tip.session().answer(GET_CHAIN_POINT));
    tip.release().run();
    assertEquals(n.utxoPinned.get(), n.utxoReleased.get(), "the release does not release twice");
  }

  @Test
  @Timeout(30)
  void acquireReAcquireReleaseAndDoneOverTheProtocol() throws Exception {
    Node n = chainOf(10);
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread server =
        Thread.ofVirtual()
            .start(new LocalStateQueryServer(serverMux.responderChannel(7), n.dispatcher)::run);
    MuxChannel ch = clientMux.channel(7);
    LedgerPoint p = n.chain.get(6);
    ch.send(LocalStateQuery.acquire(pointCbor(p)));
    assertInstanceOf(LocalStateQueryMessage.Acquired.class, ch.receive(LocalStateQuery::decode));
    ch.send(LocalStateQuery.query(GET_CHAIN_POINT));
    assertArrayEquals(chainPointAnswer(p), result(ch));
    ch.send(LocalStateQuery.reAcquireImmutableTip());
    assertInstanceOf(LocalStateQueryMessage.Acquired.class, ch.receive(LocalStateQuery::decode));
    ch.send(LocalStateQuery.query(GET_CHAIN_POINT));
    assertArrayEquals(chainPointAnswer(n.chain.get(5)), result(ch));
    // A failed re-acquire releases the earlier acquisition and returns to Idle.
    ch.send(LocalStateQuery.reAcquire(pointCbor(point(99, 0))));
    assertEquals(
        1,
        assertInstanceOf(LocalStateQueryMessage.Failure.class, ch.receive(LocalStateQuery::decode))
            .code());
    ch.send(LocalStateQuery.acquireVolatileTip());
    assertInstanceOf(LocalStateQueryMessage.Acquired.class, ch.receive(LocalStateQuery::decode));
    ch.send(LocalStateQuery.query(GET_CHAIN_POINT));
    assertArrayEquals(chainPointAnswer(n.chain.get(9)), result(ch));
    ch.send(LocalStateQuery.release());
    ch.send(LocalStateQuery.acquire(pointCbor(p)));
    assertInstanceOf(LocalStateQueryMessage.Acquired.class, ch.receive(LocalStateQuery::decode));
    // The client goes away while acquired: the server releases what the session holds.
    clientMux.close();
    server.join(java.time.Duration.ofSeconds(20));
    assertEquals(0, n.ledgerPins(), "every acquisition was released");
    assertEquals(n.utxoPinned.get(), n.utxoReleased.get());
  }

  private static byte[] result(MuxChannel ch) {
    LocalStateQueryMessage m = ch.receive(LocalStateQuery::decode);
    return assertInstanceOf(LocalStateQueryMessage.Result.class, m).resultCbor();
  }
}
