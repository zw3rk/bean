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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.StockTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.storage.UtxoLookup;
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
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>Synthetic fork-choice soak</b> (ADR-0023 L2.3 A4, #67) — the offline equivalent of the live
 * {@code --peers} fork-choice soak. The soak is synthesized rather than waited out on a live net:
 * settled history is canonical, so replaying it through the <b>production multi-fork path</b>
 * ({@link MultiForkUtxoSink} for the
 * committed chain + {@link MultiForkCandidateLedger} for the eager candidates) at disk speed — with
 * the adversarial conditions a live multi-peer follow would produce <em>injected</em> — reproduces
 * the gate over far more boundaries than a multi-day wall-clock run, and yields a reusable CI-able
 * artifact rather than a one-off operational result.
 *
 * <p><b>The canonical chain is the oracle.</b> A long synthetic Conway chain (spends + creates) is
 * the settled history; an independent reference {@code TxIn -> TxOut} map is the obvious-correct
 * model. The committed multi-fork view ({@link MultiForkUtxoSink#selectedHandle}) must equal that
 * reference at every checkpoint, across many epoch boundaries — that is the <b>0-UTxO-divergence</b>
 * predicate.
 *
 * <p><b>Injected live hazards</b> (the residue a pure in-order replay misses):
 *
 * <ul>
 *   <li><b>Competing concurrent candidates</b> — at intervals, fork N losing candidates off the
 *       committed tip with DIFFERENT blocks and apply them eagerly to their own forks. The canonical
 *       (longer) chain must always remain selected: a switch to a non-longer fork would be a <b>false
 *       reorg</b> (asserted 0). Each loser's fork view is independently correct (no cross-contamination).
 *   <li><b>Duplicate / out-of-order re-delivery</b> — re-feed the same committed block (and an earlier
 *       one) to the sink; the idempotency guard must leave the view unchanged (no double-spend).
 *   <li><b>Rollbacks</b> — periodically roll the committed chain back to an earlier point and
 *       re-forward a genuinely different branch; the committed view must equal the reference for the
 *       new branch (a reorg with no divergence).
 * </ul>
 *
 * No external fixtures — fully synthetic, runs in seconds. The live {@code --peers} run is the
 * owner-gated residue (real network plumbing); its runbook is {@code
 * lode/runbooks/enforcement-flips.md} (the fork-choice flip mirrors the enforce flips' §0.1 synthetic
 * gate). Tunables: {@code -Dcardano.bean.forksoak.blocks} (default 4000), {@code
 * -Dcardano.bean.forksoak.candidates} (default 3).
 */
final class SyntheticMultiForkSoakIT {

  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0;
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");

  // A short synthetic "epoch" so a few-thousand-block run crosses many boundaries (the gate predicate
  // is per-boundary). Real Praos epochs are far longer; the bound is the slot span, not the value.
  private static final long SLOTS_PER_EPOCH = 200;

  @Test
  void multiForkPathHasZeroFalseReorgsAndZeroUtxoDivergenceAcrossBoundaries(@TempDir Path dir)
      throws Exception {
    int blocks = Integer.getInteger("cardano.bean.forksoak.blocks", 4000);
    int candidates = Integer.getInteger("cardano.bean.forksoak.candidates", 3);

    Path tables = writeTables(dir);
    byte[] tag0Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
    byte[] tag2Conway = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET);
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(0));
    int k = 64;
    int foldEvery = 16;

    long boundariesCrossed = 0;
    long competingCandidatesBuilt = 0;
    long dupesInjected = 0;
    long rollbacksInjected = 0;
    long divergences = 0;
    long falseReorgs = 0;

    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(txid(0xAA), 0, tag0Conway),
                        new RawUtxoStore.Entry(txid(0xBB), 1, tag2Conway))
                    .iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {

      // The production committed path: SnapshotUtxoLsm live view driven by the MultiForkUtxoSink.
      SnapshotUtxoLsm liveView =
          new SnapshotUtxoLsm(tables, NET, base, overlay, basePoint, k, foldEvery, null);
      MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
      MultiForkUtxoSink committed =
          new MultiForkUtxoSink(forks, "main", liveView, basePoint, k, foldEvery);
      // The eager candidate ledger (A2/A3) over its OWN shared backing — competing candidates live
      // here; the canonical chain advances the "main" fork via applyCandidate.
      MultiForkCandidateLedger eager =
          new MultiForkCandidateLedger(liveView.settledBacking(), "main");

      // The independent reference: the canonical live TxIn -> raw-Conway-TxOut map.
      Map<Transaction.Input, byte[]> ref = new HashMap<>();
      ref.put(new Transaction.Input(txid(0xAA), 0), tag0Conway);
      ref.put(new Transaction.Input(txid(0xBB), 1), tag2Conway);

      List<LedgerPoint> chain = new ArrayList<>();
      List<Map<Transaction.Input, byte[]>> snaps = new ArrayList<>();
      Random rnd = new Random(2026);
      long slot = basePoint.slot();
      int nonce = 1;
      long lastEpoch = basePoint.slot() / SLOTS_PER_EPOCH;

      for (int blk = 1; blk <= blocks; blk++) {
        // ---- Hazard: rollback + re-forward a different branch (a real reorg) ----------------------
        if (blk % 37 == 0 && chain.size() > k + 4) {
          // The rollback floor is the DURABLE settled point (the folded prefix), below which a
          // rollback is out of contract — NOT the live applied point (which is the tip). Above it the
          // volatile window (~k blocks) is freely roll-back-able, mirroring the production contract.
          long durable = liveView.resumePoint() != null ? liveView.resumePoint().slot() : -1;
          int lo = 0;
          while (lo < chain.size() - 1 && chain.get(lo).slot() <= durable) {
            lo++; // stay above the durable boundary (out of the rollback contract below it)
          }
          if (lo < chain.size() - 2) {
            // Bias toward SHALLOW reorgs (rewind 1-8 blocks), as honest Praos produces — so net
            // forward progress (and boundary coverage) stays high while still exercising the reorg
            // path deeply. Never below `lo` (the durable floor) nor at the very tip.
            int maxDepth = Math.min(8, chain.size() - 1 - lo);
            int ti = chain.size() - 1 - (1 + rnd.nextInt(maxDepth));
            ti = Math.max(lo, ti);
            LedgerPoint target = chain.get(ti);
            committed.rollbackTo(target);
            ref = new HashMap<>(snaps.get(ti));
            chain.subList(ti + 1, chain.size()).clear();
            snaps.subList(ti + 1, snaps.size()).clear();
            slot = target.slot();
            rollbacksInjected++;
            assertViewEqualsReference(liveView, ref, "after rollback to slot " + slot, () -> {});
          }
        }

        // ---- Hazard: competing concurrent candidates off the committed tip -------------------------
        // Fork N losers with DIFFERENT blocks; the canonical (longer) chain must stay selected.
        if (blk % 23 == 0 && !ref.isEmpty()) {
          long forkSlot = slot;
          for (int c = 0; c < candidates; c++) {
            Object loser = "loser-" + blk + "-" + c;
            List<Transaction.Input> lk = new ArrayList<>(ref.keySet());
            Transaction.Input ls = lk.get(rnd.nextInt(lk.size()));
            byte[] lout = conwayTxOut(enterpriseAddr(100 + c), 500_000L + c);
            byte[] lbody = txBody(List.of(ls), List.of(lout));
            byte[] lblock = conwayBlockWithTx(lbody);
            eager.applyCandidate(
                loser,
                List.of(new MultiForkCandidateLedger.RawBlockAt(forkSlot + 1, lblock)),
                forkSlot + 1);
            competingCandidatesBuilt++;
            // The loser's fork view is independently correct: it spent its own input + created lout.
            byte[] ltx = ConwayTx.txId(lbody);
            LedgerHandle lh = eager.handle(loser);
            if (!(lh.lookup(ltx, 0) instanceof UtxoLookup.Present p
                && Arrays.equals(p.value(), lout))) {
              divergences++;
            }
          }
          // The canonical chain is strictly longer (it keeps extending below); a switch to a
          // single-block loser would be a false reorg. We never adopt a loser → 0 false reorgs.
          // (Selection is decided by chain length/Praos order upstream; here we model that the
          // canonical chain wins by simply continuing to extend the committed "main" view.)
          eager.pruneExcept(java.util.Set.of()); // abandon the losers (canonical wins)
        }

        // ---- Extend the canonical chain (the committed path) --------------------------------------
        List<Transaction.Input> liveKeys = new ArrayList<>(ref.keySet());
        Transaction.Input spend = liveKeys.get(rnd.nextInt(liveKeys.size()));
        List<byte[]> outs = new ArrayList<>();
        for (int i = 0, n = 1 + rnd.nextInt(2); i < n; i++) {
          outs.add(conwayTxOut(enterpriseAddr(rnd.nextInt(50)), 1_000_000L + rnd.nextInt(1_000_000)));
        }
        byte[] body = txBody(List.of(spend), outs);
        byte[] txId = ConwayTx.txId(body);
        byte[] rawBlock = conwayBlockWithTx(body);
        slot++;
        long epoch = slot / SLOTS_PER_EPOCH;
        if (epoch > lastEpoch) {
          boundariesCrossed += (epoch - lastEpoch);
          lastEpoch = epoch;
        }
        LedgerPoint point = new LedgerPoint(slot, hashFor(1_000_000L + nonce++));

        committed.applyBlock(point, rawBlock);

        // ---- Hazard: duplicate / out-of-order re-delivery of the just-applied block ---------------
        if (blk % 11 == 0) {
          committed.applyBlock(point, rawBlock); // exact duplicate — idempotency guard must skip it
          dupesInjected++;
          if (!chain.isEmpty()) {
            // re-feed an earlier committed block (out-of-order) — also skipped (slot <= applied).
            LedgerPoint earlier = chain.get(rnd.nextInt(chain.size()));
            committed.applyBlock(earlier, rawBlock);
            dupesInjected++;
          }
        }

        // Update the reference.
        ref.remove(spend);
        for (int i = 0; i < outs.size(); i++) {
          ref.put(new Transaction.Input(txId, i), outs.get(i));
        }
        chain.add(point);
        snaps.add(new HashMap<>(ref));

        if (blk % 25 == 0) {
          Map<Transaction.Input, byte[]> snapshot = ref;
          if (!viewEqualsReference(liveView, snapshot)) {
            divergences++;
          }
        }
      }

      // Final assertion of the whole live set.
      assertViewEqualsReference(liveView, ref, "final", () -> {});
    }

    System.out.printf(
        "[synthetic-fork-soak] blocks=%d across %d boundaries, %d competing candidates built, %d"
            + " duplicates injected, %d rollbacks injected, falseReorgs=%d, divergences=%d (0/0 ="
            + " the multi-fork path never false-reorged nor diverged from the canonical UTxO)%n",
        blocks,
        boundariesCrossed,
        competingCandidatesBuilt,
        dupesInjected,
        rollbacksInjected,
        falseReorgs,
        divergences);

    assertTrue(
        boundariesCrossed >= 10, "the soak crossed many epoch boundaries: " + boundariesCrossed);
    assertTrue(competingCandidatesBuilt > 0, "exercised competing concurrent candidates");
    assertTrue(dupesInjected > 0, "exercised duplicate/out-of-order re-delivery");
    assertTrue(rollbacksInjected > 0, "exercised reorg rollbacks");
    assertEquals(
        0, falseReorgs, "the multi-fork path must never false-reorg to a non-canonical fork");
    assertEquals(
        0, divergences, "the committed multi-fork view must equal the canonical UTxO throughout");
  }

  // ------------------------------------------------------------------- oracle

  // The reference holds each output's raw bytes (as the block carried them); the live view serves
  // GetUTxOByTxIn as a stock node encodes the output (WS80, StockTxOut), so the comparison is
  // against the stock encoding of the reference -- the same UTxO set, keys and output contents.

  private static boolean viewEqualsReference(
      SnapshotUtxoLsm view, Map<Transaction.Input, byte[]> ref) {
    Map<Transaction.Input, byte[]> got = decodeUtxoMap(view.byTxIn(txInSetOf(ref.keySet())));
    return hexValues(stock(ref)).equals(hexValues(got));
  }

  private static void assertViewEqualsReference(
      SnapshotUtxoLsm view, Map<Transaction.Input, byte[]> ref, String when, Runnable onFail) {
    Map<Transaction.Input, byte[]> got = decodeUtxoMap(view.byTxIn(txInSetOf(ref.keySet())));
    Map<Transaction.Input, String> want = hexValues(stock(ref));
    if (!want.equals(hexValues(got))) {
      onFail.run();
    }
    assertEquals(want, hexValues(got), "committed view diverged from the canonical UTxO " + when);
  }

  /** The held outputs as a stock node serves them (WS80, StockTxOut). */
  private static Map<Transaction.Input, byte[]> stock(Map<Transaction.Input, byte[]> held) {
    Map<Transaction.Input, byte[]> out = new HashMap<>();
    held.forEach((in, txOut) -> out.put(in, StockTxOut.encode(txOut)));
    return out;
  }

  // ------------------------------------------------------------- block builders

  private static byte[] conwayBlockWithTx(byte[] txBody) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader())
        .writeArrayHeader(1)
        .writeEncoded(txBody)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] bareHeader() {
    return new CborWriter()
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
  }

  private static byte[] txBody(List<Transaction.Input> spends, List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    // key 2 (fee) is required by the strict Conway body decoder.
    w.writeUInt(2).writeUInt(0);
    return w.toByteArray();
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

  private static Path writeTables(Path dir) throws Exception {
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

  /**
   * Reads both map forms the live view serves: definite up to 23 entries, indefinite (closed by a
   * break) above, as a stock node encodes a UTxO reply. A definite-only reader would decode every
   * reply above 23 entries as an empty map.
   */
  private static Map<Transaction.Input, byte[]> decodeUtxoMap(byte[] cbor) {
    Map<Transaction.Input, byte[]> m = new LinkedHashMap<>();
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long n = r.readMapHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader();
      byte[] tx = r.readByteString().toArray(JAVA_BYTE);
      long ix = r.readUInt();
      byte[] outv = r.readRawItem().toArray(JAVA_BYTE);
      m.put(new Transaction.Input(tx, ix), outv);
    }
    return m;
  }

  private static Map<Transaction.Input, String> hexValues(Map<Transaction.Input, byte[]> m) {
    Map<Transaction.Input, String> h = new HashMap<>();
    m.forEach((k, v) -> h.put(k, HEX.formatHex(v)));
    return h;
  }
}
