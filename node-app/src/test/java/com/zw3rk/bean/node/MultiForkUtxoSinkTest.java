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

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.StockTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The L2.3 A1 equivalence gate (ADR-0023, #64): the selected-fork view produced by driving a {@link
 * MultiForkUtxoSink} (the new follow-path UTxO sink, over a {@link MultiForkUtxo}) must be
 * byte-identical to driving the legacy {@link SnapshotUtxoLsm} directly as a {@link BlockSink}, over
 * an identical block / rollback sequence. This pins the A1 rewire as behaviour-preserving on the
 * selected chain — the acceptance criterion the handoff sets — against the very engine the live
 * follow path used before the cutover.
 *
 * <p>The sink republishes the selected fork to the same {@code SnapshotUtxoLsm} via {@code
 * adoptHandle}, so the N2C query surfaces ({@code byTxIn}, {@code byAddress}) read through the
 * multi-fork ledger; the oracle is a SECOND {@code SnapshotUtxoLsm} on identical seed data driven
 * the old way ({@code applyBlock}/{@code rollbackTo} as a sink). Both are queried after every block
 * and rollback and must agree exactly.
 */
final class MultiForkUtxoSinkTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0; // testnet
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");

  @Test
  void selectedForkViewEqualsTheLegacySnapshotSinkViewOverApplyAndRollback(@TempDir Path dir)
      throws Exception {
    Path tablesNew = writeTables(dir.resolve("new"));
    Path tablesOld = writeTables(dir.resolve("old"));
    byte[] tag0Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
    byte[] tag2Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET);
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(0));
    int k = 16;
    int foldEvery = 8;

    try (RawUtxoStore baseNew = seedBase(dir.resolve("baseNew"), tag0Conway, tag2Conway);
        LsmUtxoStore overlayNew =
            LsmUtxoStore.create(dir.resolve("overlayNew"), BloomFilter.DEFAULT_BITS_PER_KEY);
        RawUtxoStore baseOld = seedBase(dir.resolve("baseOld"), tag0Conway, tag2Conway);
        LsmUtxoStore overlayOld =
            LsmUtxoStore.create(dir.resolve("overlayOld"), BloomFilter.DEFAULT_BITS_PER_KEY)) {

      // NEW path: a SnapshotUtxoLsm as the live query view, driven by a MultiForkUtxoSink over a
      // MultiForkUtxo rooted on the snapshot's settled backing.
      SnapshotUtxoLsm liveView =
          new SnapshotUtxoLsm(tablesNew, NET, baseNew, overlayNew, basePoint, k, foldEvery, null, true);
      MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
      MultiForkUtxoSink sink =
          new MultiForkUtxoSink(forks, "main", liveView, basePoint, k, foldEvery);

      // OLD path (oracle): a SnapshotUtxoLsm driven directly as a BlockSink (the prior composite
      // sink behaviour).
      SnapshotUtxoLsm oracle =
          new SnapshotUtxoLsm(tablesOld, NET, baseOld, overlayOld, basePoint, k, foldEvery, null, true);

      // The set of live keys we currently believe is unspent (to pick spends from), seeded with the
      // base. Mirrors a real follow: spend an existing input, create new outputs.
      Map<Transaction.Input, byte[]> live = new HashMap<>();
      live.put(new Transaction.Input(txid(0xAA), 0), tag0Conway);
      live.put(new Transaction.Input(txid(0xBB), 1), tag2Conway);

      // Track the chain + the live-set snapshot after each block so a rollback restores it.
      List<LedgerPoint> chain = new ArrayList<>();
      List<Map<Transaction.Input, byte[]>> snaps = new ArrayList<>();
      Random rnd = new Random(7);
      long slot = basePoint.slot();
      int nonce = 1;

      for (int blk = 1; blk <= 200; blk++) {
        // Periodically settle the sink's fork prefix like the production 60s checkpoint task,
        // so the sink's fold/drop accounting (noteLayersFolded/noteLayersDroppedAbove) is
        // exercised exactly as deployed. The durable tip lags k slots like an immutable tip.
        if (blk % 20 == 0) {
          sink.persistUpTo(slot - k);
          assertViewsAgree(liveView, oracle, live, "after persistUpTo at block " + blk);
        }
        // Occasionally roll BOTH paths back to the same earlier point and re-forward a new branch.
        if (blk % 13 == 0 && chain.size() > 12) {
          // Stay above BOTH flushed boundaries (the sink and the oracle fold independently).
          long settled = Math.max(oracle.resumePoint().slot(), liveView.resumePoint().slot());
          int lo = 0;
          while (lo < chain.size() - 1 && chain.get(lo).slot() <= settled) {
            lo++; // stay above the flushed boundary (out of the rollback contract below it)
          }
          if (lo < chain.size() - 1) {
            int ti = lo + rnd.nextInt(chain.size() - 1 - lo);
            LedgerPoint target = chain.get(ti);
            sink.rollbackTo(target);
            oracle.rollbackTo(target);
            live = new HashMap<>(snaps.get(ti));
            chain.subList(ti + 1, chain.size()).clear();
            snaps.subList(ti + 1, snaps.size()).clear();
            slot = target.slot();
            assertViewsAgree(liveView, oracle, live, "after rollback to slot " + slot);
          }
        }

        // Build a block spending one live input and creating 1-2 outputs.
        List<Transaction.Input> liveKeys = new ArrayList<>(live.keySet());
        Transaction.Input spend = liveKeys.get(rnd.nextInt(liveKeys.size()));
        List<byte[]> outs = new ArrayList<>();
        for (int i = 0, n = 1 + rnd.nextInt(2); i < n; i++) {
          outs.add(conwayTxOut(enterpriseAddr(rnd.nextInt(40)), 1_000_000L + rnd.nextInt(1_000_000)));
        }
        byte[] body = txBody(List.of(spend), outs);
        byte[] txId = com.zw3rk.bean.ledger.conway.ConwayTx.txId(body);
        byte[] rawBlock = conwayBlockWithTx(body);
        slot++;
        LedgerPoint point = new LedgerPoint(slot, hashFor(1_000_000L + nonce++));

        sink.applyBlock(point, rawBlock);
        oracle.applyBlock(point, rawBlock);

        // Update the reference live set.
        live.remove(spend);
        for (int i = 0; i < outs.size(); i++) {
          live.put(new Transaction.Input(txId, i), outs.get(i));
        }
        chain.add(point);
        snaps.add(new HashMap<>(live));

        if (blk % 5 == 0) {
          assertViewsAgree(liveView, oracle, live, "block " + blk + " (slot " + slot + ")");
        }
      }
    }
  }

  /** The held outputs as a stock node serves them (WS80, StockTxOut). */
  private static Map<Transaction.Input, byte[]> stock(Map<Transaction.Input, byte[]> held) {
    Map<Transaction.Input, byte[]> out = new LinkedHashMap<>();
    held.forEach((in, txOut) -> out.put(in, StockTxOut.encode(txOut)));
    return out;
  }

  /**
   * Both the new (multi-fork-backed) view and the oracle must serve identical byTxIn/byAddress —
   * and both maintained live counts must equal the reference live-set size (F2: the sink's
   * apply/drop/fold reports and the direct path stay exact over applies, rollbacks and folds).
   */
  private static void assertViewsAgree(
      SnapshotUtxoLsm liveView,
      SnapshotUtxoLsm oracle,
      Map<Transaction.Input, byte[]> ref,
      String when) {
    assertEquals(
        (long) ref.size(),
        liveView.liveUtxoCount(),
        "sink-path live count diverged from the reference " + when);
    assertEquals(
        (long) ref.size(),
        oracle.liveUtxoCount(),
        "direct-path live count diverged from the reference " + when);
    // 1) byTxIn over the whole reference live set — full TxIn->TxOut comparison, both vs ref.
    Map<Transaction.Input, byte[]> got = decodeUtxoMap(liveView.byTxIn(txInSetOf(ref.keySet())));
    Map<Transaction.Input, byte[]> orc = decodeUtxoMap(oracle.byTxIn(txInSetOf(ref.keySet())));
    assertEquals(
        hexValues(stock(ref)), hexValues(orc), "oracle byTxIn diverged from reference " + when);
    assertEquals(hexValues(orc), hexValues(got), "new path byTxIn diverged from oracle " + when);

    // 2) byAddress for a present address agrees between the two engines.
    if (!ref.isEmpty()) {
      byte[] addr = addressOf(ref.values().iterator().next());
      Map<Transaction.Input, byte[]> aNew = decodeUtxoMap(liveView.byAddress(addrSet(addr)));
      Map<Transaction.Input, byte[]> aOrc = decodeUtxoMap(oracle.byAddress(addrSet(addr)));
      assertEquals(
          hexValues(aOrc), hexValues(aNew), "new path byAddress diverged from oracle " + when);
    }
  }

  /** A forward-only positive sanity: a created output is live, a spent input is absent. */
  @Test
  void appliesAndPublishesTheSelectedForkView(@TempDir Path dir) throws Exception {
    Path tables = writeTables(dir);
    byte[] tag0Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
    byte[] tag2Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET);
    try (RawUtxoStore base = seedBase(dir.resolve("base"), tag0Conway, tag2Conway);
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      LedgerPoint basePoint = new LedgerPoint(100, hashFor(0));
      SnapshotUtxoLsm liveView =
          new SnapshotUtxoLsm(tables, NET, base, overlay, basePoint, 16, 8, null);
      MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
      MultiForkUtxoSink sink = new MultiForkUtxoSink(forks, "main", liveView, basePoint, 16, 8);

      Transaction.Input spend = new Transaction.Input(txid(0xAA), 0);
      byte[] out = conwayTxOut(enterpriseAddr(9), 4242);
      byte[] body = txBody(List.of(spend), List.of(out));
      byte[] txId = com.zw3rk.bean.ledger.conway.ConwayTx.txId(body);
      sink.applyBlock(new LedgerPoint(101, hashFor(1)), conwayBlockWithTx(body));

      Transaction.Input created = new Transaction.Input(txId, 0);
      Map<Transaction.Input, byte[]> view =
          decodeUtxoMap(liveView.byTxIn(txInSetOf(List.of(created, spend))));
      assertEquals(
          HEX.formatHex(StockTxOut.encode(out)),
          HEX.formatHex(view.get(created)),
          "created output is live");
      assertFalse(view.containsKey(spend), "spent input is absent");
      assertEquals(101, sink.appliedPoint().orElseThrow().slot(), "applied point advanced");

      // Negative: a block at or before the applied point is a no-op (idempotency).
      sink.applyBlock(new LedgerPoint(101, hashFor(99)), conwayBlockWithTx(body));
      assertTrue(
          decodeUtxoMap(liveView.byTxIn(txInSetOf(List.of(created)))).containsKey(created),
          "re-delivery of an already-applied slot does not corrupt the view");
    }
  }

  /**
   * The vote-time exact announcer base through the REAL sink: a CertRB (applyCertifiedBlock) folds
   * the certified parent EB's closure; an EB announced by that CertRB spends an output of the
   * closure. The output resolves on the exact handle and not on the selected handle captured before
   * the fold (the 129 live "input not found" refusals); a wrong hash gives no handle; and the base
   * is not offered until every tracker (sigma, governance) has applied the same point.
   */
  @Test
  void exactAnnouncerBaseOfACertRbHoldsTheCertifiedClosureOutputs(@TempDir Path dir)
      throws Exception {
    Path tables = writeTables(dir);
    byte[] tag0Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
    byte[] tag2Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET);
    try (RawUtxoStore base = seedBase(dir.resolve("base"), tag0Conway, tag2Conway);
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      LedgerPoint basePoint = new LedgerPoint(100, hashFor(0));
      SnapshotUtxoLsm liveView =
          new SnapshotUtxoLsm(tables, NET, base, overlay, basePoint, 16, 8, null);
      MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
      MultiForkUtxoSink sink = new MultiForkUtxoSink(forks, "main", liveView, basePoint, 16, 8);
      com.zw3rk.bean.node.leios.LeiosEbValidatingGate gate =
          new com.zw3rk.bean.node.leios.LeiosEbValidatingGate(
              sink::selectedHandle,
              com.zw3rk.bean.node.leios.LeiosEbValidatingGate.Mode.MONITOR);
      gate.setExactBase(sink::handleAt);
      java.util.concurrent.atomic.AtomicReference<Optional<LedgerPoint>> sigma =
          new java.util.concurrent.atomic.AtomicReference<>(Optional.empty());
      java.util.concurrent.atomic.AtomicReference<Optional<LedgerPoint>> gov =
          new java.util.concurrent.atomic.AtomicReference<>(Optional.empty());
      gate.setAppliedTrackers(List.of(sigma::get, gov::get));

      // The parent EB's closure tx, certified by the CertRB at slot 102.
      byte[] closureOut = conwayTxOut(enterpriseAddr(7), 5000);
      byte[] closureBody =
          txBody(List.of(new Transaction.Input(txid(0xAA), 0)), List.of(closureOut));
      byte[] closureTxId = com.zw3rk.bean.ledger.conway.ConwayTx.txId(closureBody);
      // The CertRB's own body spends something unrelated.
      byte[] rbBody =
          txBody(
              List.of(new Transaction.Input(txid(0xBB), 1)),
              List.of(conwayTxOut(enterpriseAddr(8), 6000)));
      LedgerPoint certRb = new LedgerPoint(102, hashFor(2));

      sink.applyBlock(
          new LedgerPoint(101, hashFor(1)), conwayBlockWithTx(txBody(List.of(), List.of())));
      var parentState = sink.selectedHandle(); // what the old capture pinned: before the fold
      assertTrue(gate.exactBaseForVote(102, hashFor(2)) == null, "RB not folded: not ready");

      sink.applyCertifiedBlock(certRb, conwayBlockWithTx(rbBody), List.of(closureBody));

      // UTxO folded but sigma/governance not yet: not ready.
      assertTrue(gate.exactBaseForVote(102, hashFor(2)) == null, "sigma and gov not folded");
      sigma.set(Optional.of(certRb));
      assertTrue(gate.exactBaseForVote(102, hashFor(2)) == null, "gov not folded");
      gov.set(Optional.of(certRb));

      var exact = gate.exactBaseForVote(102, hashFor(2));
      assertTrue(exact != null, "all folded: the exact handle is offered");
      assertTrue(
          exact.get(closureTxId, 0).isPresent(), "closure output resolves on the exact base");
      assertFalse(
          parentState.get(closureTxId, 0).isPresent(),
          "the selected handle before the fold (old capture) would report input not found");
      assertTrue(gate.exactBaseForVote(102, hashFor(77)) == null, "wrong hash: no handle");
    }
  }

  /**
   * Option C (follow-up to #131) on the leios producer path: {@link MultiForkUtxoSink#persistUpTo}
   * bounds the durable checkpoint to the chain store's DURABLE (immutable) tip, never the live tip.
   * The {@code ChainDb} volatile fragment (&lt; k) is in-memory only, so its durable tip is
   * structurally {@code live_tip − k}; checkpointing the overlay at the live tip (the old {@code
   * persist()}) left the checkpoint ~k blocks ahead and forced a deep {@code REALIGN_TO_TIP} on every
   * restart. Here the live tip is 105 but the durable tip is 103: {@code persistUpTo(103)} must flush
   * only to 103, and a reopen resumes at 103 → {@code RESUME}, not realign.
   */
  @Test
  void persistUpToBoundsTheCheckpointToTheDurableTip(@TempDir Path dir) throws Exception {
    Path tables = writeTables(dir);
    byte[] tag0Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
    byte[] tag2Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET);
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
    long durableTipSlot = 103; // chain-store durable tip < the live tip (105) — the field gap
    int k = 100; // large window + cadence so applyForward's inline fold never fires — we drive it
    int foldEvery = 1000;

    try (RawUtxoStore base = seedBase(dir.resolve("base"), tag0Conway, tag2Conway)) {
      // --- Run: follow to live tip 105, then Option C persist bounded to the durable tip (103).
      try (LsmUtxoStore overlay =
          LsmUtxoStore.create(overlayDir, BloomFilter.DEFAULT_BITS_PER_KEY)) {
        SnapshotUtxoLsm liveView =
            new SnapshotUtxoLsm(tables, NET, base, overlay, basePoint, k, foldEvery, pointFile);
        MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
        MultiForkUtxoSink sink = new MultiForkUtxoSink(forks, "main", liveView, basePoint, k, foldEvery);

        Transaction.Input spend = new Transaction.Input(txid(0xAA), 0);
        for (long slot = 101; slot <= 105; slot++) {
          byte[] out = conwayTxOut(enterpriseAddr((int) slot), 1000 + slot);
          byte[] body = txBody(List.of(spend), List.of(out));
          spend = new Transaction.Input(com.zw3rk.bean.ledger.conway.ConwayTx.txId(body), 0);
          sink.applyBlock(new LedgerPoint(slot, hashFor(slot)), conwayBlockWithTx(body));
        }
        assertEquals(105, sink.appliedPoint().orElseThrow().slot(), "the live tip is 105");

        sink.persistUpTo(durableTipSlot);
        assertEquals(
            durableTipSlot,
            liveView.highestFlushedSlot(),
            "the durable checkpoint is bounded to the chain-store durable tip (103), not the live"
                + " tip (105)");

        // Idempotent: a second persist at the same durable tip changes nothing (no ahead/partial).
        sink.persistUpTo(durableTipSlot);
        assertEquals(durableTipSlot, liveView.highestFlushedSlot(), "re-persist is a no-op");

        LedgerPoint durablePoint = new LedgerPoint(durableTipSlot, hashFor(durableTipSlot));
        assertTrue(sink.handleAt(durablePoint).isPresent(), "the durable point is hash-exact");
        LedgerPoint behindDurable = new LedgerPoint(102, hashFor(102));
        assertTrue(sink.realignTo(behindDurable), "the restart seam can move the cursor backward");
        assertEquals(
            Optional.empty(),
            sink.handleAt(behindDurable),
            "realign below the settled frontier must not relabel the later settled handle");
      }

      // --- Restart: reopen the durable runs; the checkpoint resumes at the durable tip → RESUME.
      try (LsmUtxoStore reopened =
          LsmUtxoStore.open(overlayDir, BloomFilter.DEFAULT_BITS_PER_KEY)) {
        SnapshotUtxoLsm resumed =
            new SnapshotUtxoLsm(tables, NET, base, reopened, basePoint, k, foldEvery, pointFile);
        assertEquals(
            durableTipSlot,
            resumed.currentPoint().slot(),
            "the reopened checkpoint is at the durable chain-store tip");
        LedgerPoint chainStoreTip = new LedgerPoint(durableTipSlot, hashFor(durableTipSlot));
        Predicate<LedgerPoint> onChain = p -> p.equals(chainStoreTip);
        assertEquals(
            GenesisOverlayResume.Action.RESUME,
            GenesisOverlayResume.decide(
                Optional.of(resumed.currentPoint()), Optional.of(chainStoreTip), onChain),
            "the bounded checkpoint RESUMEs — no deep REALIGN_TO_TIP on the leios producer restart");
      }
    }
  }

  /**
   * ZD61: after a rollback onto an unrecorded same-slot sibling the layers may still carry the
   * displaced block, so the fork is not hash-exact. {@code persistUpTo} must then not serve a
   * slot-truncated settled handle as the hash-exact state of the new settled point. (+) the exact
   * chain still serves it (see {@link #persistUpToBoundsTheCheckpointToTheDurableTip}).
   */
  @Test
  void persistUpToOnAnInexactForkServesNoSettledHandle(@TempDir Path dir) throws Exception {
    Path tables = writeTables(dir);
    byte[] tag0Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
    byte[] tag2Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET);
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
    int k = 100;
    int foldEvery = 1000;
    try (RawUtxoStore base = seedBase(dir.resolve("base"), tag0Conway, tag2Conway);
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm liveView =
          new SnapshotUtxoLsm(
              tables, NET, base, overlay, basePoint, k, foldEvery, dir.resolve("overlay-point"));
      MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
      MultiForkUtxoSink sink = new MultiForkUtxoSink(forks, "main", liveView, basePoint, k, foldEvery);

      Transaction.Input spend = new Transaction.Input(txid(0xAA), 0);
      for (long slot = 101; slot <= 103; slot++) {
        byte[] body = txBody(List.of(spend), List.of(conwayTxOut(enterpriseAddr((int) slot), 1000 + slot)));
        spend = new Transaction.Input(com.zw3rk.bean.ledger.conway.ConwayTx.txId(body), 0);
        sink.applyBlock(new LedgerPoint(slot, hashFor(slot)), conwayBlockWithTx(body));
      }
      // Roll back onto a sibling of the slot-102 block: never recorded, so not hash-exact.
      LedgerPoint sibling = new LedgerPoint(102, hashFor(9_102));
      sink.rollbackTo(sibling);
      assertEquals(Optional.empty(), sink.handleAt(sibling), "the sibling is not exact");
      for (long slot = 104; slot <= 105; slot++) {
        byte[] body = txBody(List.of(spend), List.of(conwayTxOut(enterpriseAddr((int) slot), 2000 + slot)));
        sink.applyBlock(new LedgerPoint(slot, hashFor(slot)), conwayBlockWithTx(body));
      }
      sink.persistUpTo(105);
      assertEquals(
          Optional.empty(),
          sink.handleAt(new LedgerPoint(105, hashFor(105))),
          "an inexact fork must not serve a settled handle");
    }
  }

  /**
   * VERIFY-refold OOM (2026-11-13): a boot replay applies a long settled residue, every block at or
   * below the durable tip, while the periodic {@code persistUpTo} caller is held up by the settled
   * σ+gov checkpointer pass on the same thread. Before the window bound the volatile layers grew
   * with the span (88,983 layers at -Xmx12g on mainnet, then OOM). Here {@code persistUpTo} is
   * never called from outside: with a durable-tip supplier the window stays within {@code 2k}
   * layers for the whole refold, the settled frontier follows the replay, and the view is the one
   * the unbounded sink publishes.
   */
  @Test
  void aLongRefoldWithoutAPeriodicPersistKeepsTheVolatileWindowBounded(@TempDir Path dir)
      throws Exception {
    int k = 8;
    int blocks = 200;
    Refold bounded = refold(dir.resolve("bounded"), k, blocks, slot -> Long.MAX_VALUE / 2);
    assertTrue(
        bounded.maxDepth() <= 2 * k,
        "the volatile window stays within 2k = " + 2 * k + " layers, was " + bounded.maxDepth());
    assertTrue(
        bounded.flushedSlot() >= 100 + blocks - 2 * k,
        "the settled frontier follows the refold, was " + bounded.flushedSlot());

    // (-) the same refold without the bound: the window holds every replayed block (the defect).
    Refold unbounded = refold(dir.resolve("unbounded"), k, blocks, null);
    assertEquals(blocks, unbounded.maxDepth(), "without the bound every block stays a layer");
    assertEquals(
        unbounded.view(), bounded.view(), "folding from the apply path changes no UTxO view");
  }

  /**
   * (-) the window bound never folds above the durable tip: with the durable tip held at slot 150
   * the frontier stops there and the layers above it stay volatile (truncatable by a rollback).
   */
  @Test
  void theWindowBoundNeverFoldsAboveTheDurableTip(@TempDir Path dir) throws Exception {
    int k = 8;
    Refold r = refold(dir, k, 200, slot -> 150L);
    assertEquals(150, r.flushedSlot(), "the frontier stops at the durable tip");
    assertEquals(150, r.finalDepth(), "the 150 blocks above the durable tip stay volatile layers");
  }

  /**
   * A durable tip that trails the applied tip by k (the follow at the tip, or a catch-up): the
   * bound folds only up to the trailing tip, so the window stays between k and 2k layers and the k
   * newest blocks always remain truncatable.
   */
  @Test
  void aTrailingDurableTipKeepsTheNewestKBlocksVolatile(@TempDir Path dir) throws Exception {
    int k = 8;
    Refold r = refold(dir, k, 200, slot -> slot - k);
    assertTrue(r.maxDepth() <= 2 * k, "bounded at 2k, was " + r.maxDepth());
    assertTrue(r.finalDepth() >= k, "the k newest blocks stay volatile, was " + r.finalDepth());
    assertTrue(r.flushedSlot() <= 300 - k, "never above the trailing durable tip");
    assertTrue(r.flushedSlot() >= 300 - 2 * k, "the frontier follows the trailing durable tip");
  }

  /**
   * A rollback inside the window after the inline fold fired: 40 blocks with the durable tip
   * trailing by k fold the prefix from the apply path; rolling back 7 blocks (< k) lands on a
   * still-volatile point, so {@code handleAt} is exact and the view equals the unbounded sink's.
   */
  @Test
  void aRollbackWithinTheWindowAfterAnInlineFoldIsExact(@TempDir Path dir) throws Exception {
    int k = 8;
    Refold bounded = refold(dir.resolve("bounded"), k, 40, slot -> slot - k, 7, null, null);
    assertTrue(bounded.flushedSlot() > 100, "the inline fold fired before the rollback");
    Refold unbounded = refold(dir.resolve("unbounded"), k, 40, null, 7, null, null);
    assertEquals(unbounded.view(), bounded.view(), "rollback after an inline fold is exact");
  }

  /**
   * A failing checkpoint on the inline fold must not fail {@code applyBlock}: the pointer file's
   * directory is made read-only so {@code checkpointResume} throws UncheckedIOException. Every
   * block still applies; the durable-tip supplier (read once per bound check) shows the retry
   * happens only per quarter bound, not per block; once the fault clears the window is bounded
   * again.
   */
  @Test
  void aFailingInlineFoldDoesNotFailApplyBlockAndIsRetriedOnlyAtTheNextBoundCheck(
      @TempDir Path dir) throws Exception {
    int k = 8;
    Path pointDir = dir.resolve("pt");
    Files.createDirectories(pointDir);
    org.junit.jupiter.api.Assumptions.assumeTrue(
        pointDir.toFile().setWritable(false) && !Files.isWritable(pointDir),
        "directory permissions not enforced (root?)");
    int[] checks = {0};
    int[] checksWhileFaulty = {-1};
    Refold r;
    try {
      // Faulty for slots 101..140 (40 blocks), cleared before slot 141; 80 blocks in all.
      r =
          refold(
              dir,
              k,
              80,
              slot -> {
                checks[0]++;
                return slot - k;
              },
              0,
              pointDir,
              slot -> {
                if (slot == 141) {
                  checksWhileFaulty[0] = checks[0];
                  pointDir.toFile().setWritable(true);
                }
              });
    } finally {
      pointDir.toFile().setWritable(true);
    }
    // applyBlock never threw (refold would have propagated it). A retry per bound check, not per
    // block: 40 faulty blocks, bound 2k = 16 then every k/2 = 4 blocks => about 10 checks, far
    // below the 40 a per-block retry would make.
    assertTrue(checksWhileFaulty[0] >= 2, "retried after the fault, was " + checksWhileFaulty[0]);
    assertTrue(
        checksWhileFaulty[0] <= 12, "not retried on every block, was " + checksWhileFaulty[0]);
    // After the fault clears the window is bounded again and the checkpoint lands.
    assertTrue(r.finalDepth() <= 2 * k, "the window is bounded again, was " + r.finalDepth());
    assertTrue(r.flushedSlot() >= 100 + 80 - 2 * k, "the frontier follows once the fault clears");
    assertTrue(Files.exists(pointDir.resolve("overlay-point")), "the checkpoint was written");
  }

  /** The outcome of {@link #refold}. */
  private record Refold(
      int maxDepth, int finalDepth, long flushedSlot, Map<Transaction.Input, String> view) {}

  /**
   * Apply {@code blocks} chained one-tx blocks from slot 101 on, never calling {@code persistUpTo}
   * from outside; {@code durableTipAt} maps the slot just applied to the durable tip slot the
   * supplier reports ({@code null}: no window bound).
   */
  private static Refold refold(
      Path dir, int k, int blocks, java.util.function.LongUnaryOperator durableTipAt)
      throws Exception {
    return refold(dir, k, blocks, durableTipAt, 0, null, null);
  }

  /**
   * As above; then roll back {@code rollBack} blocks (asserting the target point is exactly
   * available) and read the view there. A non-null {@code pointDir} hosts the checkpoint file.
   */
  private static Refold refold(
      Path dir,
      int k,
      int blocks,
      java.util.function.LongUnaryOperator durableTipAt,
      int rollBack,
      Path pointDir,
      java.util.function.LongConsumer beforeBlock)
      throws Exception {
    Files.createDirectories(dir);
    Path tables = writeTables(dir);
    byte[] tag0Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
    byte[] tag2Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET);
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
    try (RawUtxoStore base = seedBase(dir.resolve("base"), tag0Conway, tag2Conway);
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm liveView =
          new SnapshotUtxoLsm(
              tables, NET, base, overlay, basePoint,
              k,
              1000,
              (pointDir == null ? dir : pointDir).resolve("overlay-point"));
      MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
      long[] applied = {basePoint.slot()};
      MultiForkUtxoSink sink =
          new MultiForkUtxoSink(
              forks,
              "main",
              liveView,
              basePoint,
              k,
              1000,
              durableTipAt == null ? null : () -> durableTipAt.applyAsLong(applied[0]));
      List<Transaction.Input> created = new ArrayList<>();
      Transaction.Input spend = new Transaction.Input(txid(0xAA), 0);
      int maxDepth = 0;
      for (long slot = 101; slot < 101 + blocks; slot++) {
        byte[] out = conwayTxOut(enterpriseAddr((int) slot), 1000 + slot);
        byte[] body = txBody(List.of(spend), List.of(out));
        spend = new Transaction.Input(com.zw3rk.bean.ledger.conway.ConwayTx.txId(body), 0);
        created.add(spend);
        if (beforeBlock != null) {
          beforeBlock.accept(slot);
        }
        applied[0] = slot;
        sink.applyBlock(new LedgerPoint(slot, hashFor(slot)), conwayBlockWithTx(body));
        maxDepth = Math.max(maxDepth, sink.volatileDepth());
      }
      if (rollBack > 0) {
        long targetSlot = 100 + blocks - rollBack;
        LedgerPoint target = new LedgerPoint(targetSlot, hashFor(targetSlot));
        assertTrue(sink.handleAt(target).isPresent(), "the rollback target is exactly available");
        sink.rollbackTo(target);
        assertTrue(sink.handleAt(target).isPresent(), "handleAt exact after the rollback");
      }
      created.add(new Transaction.Input(txid(0xAA), 0)); // spent by the first block
      created.add(new Transaction.Input(txid(0xBB), 1)); // untouched snapshot entry
      Map<Transaction.Input, String> view =
          hexValues(decodeUtxoMap(liveView.byTxIn(txInSetOf(created))));
      assertEquals(2, view.size(), "the chain tip output and the untouched entry are live");
      return new Refold(maxDepth, sink.volatileDepth(), liveView.highestFlushedSlot(), view);
    }
  }

  // ------------------------------------------------------------- block builders

  /** A raw Conway block [7, [header, [tx_body], [{}], {}, []]] carrying one valid transaction. */
  private static byte[] conwayBlockWithTx(byte[] txBody) {
    byte[] header = bareHeader();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(1) // transaction_bodies
        .writeEncoded(txBody)
        .writeArrayHeader(1) // transaction_witness_sets (one empty witness set)
        .writeMapHeader(0)
        .writeMapHeader(0) // auxiliary_data_set
        .writeArrayHeader(0) // invalid_transactions
        .toByteArray();
  }

  /**
   * A minimal but structurally-valid Conway header {@code [header_body(10), kes_signature(448B)]}
   * (its bytes are never read for UTxO — only the segregated body segments are folded), matching the
   * layout {@code BlockHeader.readPraosFields} parses. Mirrors {@code MultiPeerFollowerTest.bare}.
   */
  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(1) // 1 slot
        .writeBytes(new byte[32]) // 2 prev_hash
        .writeBytes(new byte[32]) // 3 issuer cold vkey
        .writeBytes(new byte[32]) // 4 vrf_vkey
        .writeArrayHeader(2) // 5 vrf_cert = [output, proof]
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1) // 6 block_body_size
        .writeBytes(new byte[32]) // 7 block_body_hash
        .writeArrayHeader(4) // 8 operational_cert
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2) // 9 protocol_version
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448]) // body_signature (kes)
        .toByteArray();
  }

  /** A tx body spending {@code spends} (key 0) and creating {@code outs} (key 1). */
  private static byte[] txBody(List<Transaction.Input> spends, List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0); // fee (D-BODYREQ: a required key)
    return w.toByteArray();
  }

  private static RawUtxoStore seedBase(Path dir, byte[] tag0Conway, byte[] tag2Conway)
      throws Exception {
    return RawUtxoStore.build(
        dir,
        List.of(
                new RawUtxoStore.Entry(txid(0xAA), 0, tag0Conway),
                new RawUtxoStore.Entry(txid(0xBB), 1, tag2Conway))
            .iterator());
  }

  // ---------------------------------------------------------------- CBOR helpers

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  private static byte[] hashFor(long slot) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (slot >>> (8 * i));
    }
    return h;
  }

  /** Write the snapshot UTxO-HD {@code tables} map into a {@code tables} file under {@code dir}. */
  private static Path writeTables(Path dir) throws Exception {
    Files.createDirectories(dir);
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(2);
    w.writeBytes(memPackTxIn(0xAA, 0)).writeBytes(TAG0);
    w.writeBytes(memPackTxIn(0xBB, 1)).writeBytes(TAG2);
    Path tables = dir.resolve("tables");
    Files.write(tables, w.toByteArray());
    return tables;
  }

  private static byte[] memPackTxIn(int fill, int ix) {
    byte[] key = new byte[34];
    Arrays.fill(key, 0, 32, (byte) fill);
    key[32] = (byte) (ix >>> 8);
    key[33] = (byte) ix;
    return key;
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] txInSetOf(Iterable<Transaction.Input> ins) {
    List<Transaction.Input> list = new ArrayList<>();
    ins.forEach(list::add);
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(list.size());
    for (Transaction.Input in : list) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  private static byte[] addrSet(byte[] addr) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(addr).toByteArray();
  }

  private static Map<Transaction.Input, byte[]> decodeUtxoMap(byte[] cbor) {
    Map<Transaction.Input, byte[]> m = new LinkedHashMap<>();
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    // Either container form: the served map is definite up to 23 entries and indefinite above,
    // matching the stock node (SnapshotUtxoLsm.encodeUtxoMap) — a definite-only reader silently
    // decoded a >23-entry reply as EMPTY.
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader();
      byte[] tx = r.readByteString().toArray(JAVA_BYTE);
      long ix = r.readUInt();
      byte[] outv = r.readRawItem().toArray(JAVA_BYTE);
      m.put(new Transaction.Input(tx, ix), outv);
    }
    return m;
  }

  private static byte[] addressOf(byte[] txOut) {
    CborReader r = new CborReader(MemorySegment.ofArray(txOut));
    r.readMapHeader();
    r.readUInt();
    return r.readByteString().toArray(JAVA_BYTE);
  }

  private static Map<Transaction.Input, String> hexValues(Map<Transaction.Input, byte[]> m) {
    Map<Transaction.Input, String> h = new HashMap<>();
    m.forEach((k, v) -> h.put(k, HEX.formatHex(v)));
    return h;
  }
}
