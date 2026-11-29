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

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.StockTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression gate for the live-UTxO view corruption root-caused in {@code
 * lode/research/storage/utxo-reorg-view-corruption.md} (leios producer, 2026-07-21/22): the settled
 * LSM overlay runs are <b>never rolled back</b>. {@link MultiForkUtxoSink#rollbackTo} (the
 * production leios follow-path UTxO sink) only truncates the volatile {@link
 * com.zw3rk.bean.storage.LedgerHandle} layers — it never undoes the {@code put}/{@code
 * delete}(tombstone) writes settled into the {@link LsmUtxoStore} overlay by a fold. The old
 * <em>depth-triggered</em> inline fold ("settle the prefix ≥ maxHistory(=k) deep in the SELECTED
 * fork") folded on this fork's VOLATILE depth, which decouples from the canonical committed
 * frontier under churn: a private/orphaned fork's blocks settled once the sink's volatile window
 * crossed maxHistory even though they were &lt; k deep on the committed chain. The trusted-seed
 * deep re-anchor ({@code ChainDbReorgExecutor(allowDeepRollback=true)} → {@code
 * ReorgCoordinator.reorg(...,true)} → {@code sink.rollbackTo(ancestor below the folded frontier)})
 * then rolled back below that folded frontier and the orphaned creates/spends stayed permanently in
 * the runs — a funded UTxO silently read 0 until a genesis resync wiped the runs.
 *
 * <p><b>The fix (option 1 in the RCA).</b> The depth-triggered inline fold is removed; folding is
 * delegated entirely to {@link MultiForkUtxoSink#persistUpTo(long)}, bounded by the ChainDb's
 * DURABLE (immutable) tip. An un-committed fork's blocks are therefore never folded, so a deep
 * re-anchor's {@code truncateTo} fully reverts them.
 *
 * <p><b>Scale-invariant synthetic scaling (synthetic ground truth, no oracle).</b> The {@code
 * k}=2160 boundary is scaled to a durable tip of slot 101: the funded output {@code X} is created
 * on the committed common ancestor (101) and spent only on the private suffix (102), above the
 * durable tip. {@code persistUpTo(101)} folds {@code X}'s creation into the runs but NOT the
 * orphaned spend (102 is above the durable tip); the deep re-anchor to 101 then truncates the
 * volatile suffix, and {@code X} — settled at the committed tip — survives. The oracle is
 * hand-computed: the true canonical UTxO set at the rollback point is known by construction.
 * Contrast the existing {@code MultiForkUtxoSinkTest} equivalence gate, which pins its rollbacks to
 * stay "above the flushed boundary (out of the rollback contract below it)" — i.e. it deliberately
 * avoids exactly this region, which is why the gate never caught the bug.
 *
 * <p>Asserts the CORRECT invariant (the funded UTxO must survive a re-anchor to before it was spent
 * on the orphaned suffix). It FAILED on the pre-fix code (the depth-triggered fold settled the
 * orphaned spend at 102 and {@code rollbackTo} could not undo it → the UTxO read absent); with the
 * fix it passes, because the orphaned spend is never folded.
 */
final class Regression_utxo_reorg_below_fold_frontier_drops_utxo {

  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0; // testnet

  /**
   * Fold only up to the DURABLE tip (the committed common ancestor), leaving a private/orphaned
   * suffix in the volatile layers, then roll back (a trusted deep re-anchor) to that committed
   * ancestor; the funded output created at the ancestor — spent only on the now-orphaned suffix —
   * must stay live. Pre-fix it read absent (the depth-triggered fold settled the orphaned spend and
   * the run tombstone was never undone); with the durable-tip-bounded fold the orphaned spend is
   * never settled, so the re-anchor's {@code truncateTo} reverts it.
   */
  @Test
  void fundedUtxoSpentOnlyOnAnOrphanedSuffixSurvivesADeepReAnchor(@TempDir Path dir)
      throws Exception {
    // Two genesis-funded base UTxOs (the "faucet" funds), immutable off-heap base.
    byte[] aaOut = conwayTxOut(enterpriseAddr(0xA0), 10_000_000L);
    byte[] bbOut = conwayTxOut(enterpriseAddr(0xB0), 20_000_000L);
    Transaction.Input aa = new Transaction.Input(txid(0xAA), 0);
    Transaction.Input bb = new Transaction.Input(txid(0xBB), 1);

    // Small synthetic k (retained for call-site parity with SnapshotUtxoLsm's cadence — the sink
    // itself no longer folds autonomously). The faithful scaling of the k=2160 boundary here is the
    // DURABLE tip: the committed common ancestor is slot 101; the private suffix (102+) sits above
    // it (< k deep on the committed chain) and is therefore never durable — the exact production
    // shape (private fork < 2160 blocks below the committed frontier), at disk speed.
    int maxHistory = 3;
    int foldEvery = 1;
    long durableTip = 101; // the ChainDb DURABLE (immutable) tip: X's committed funding block
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));

    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(aa.txId(), aa.index(), aaOut),
                        new RawUtxoStore.Entry(bb.txId(), bb.index(), bbOut))
                    .iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {

      // The production leios wiring: a SnapshotUtxoLsm as the live N2C query view, driven by a
      // MultiForkUtxoSink over a MultiForkUtxo rooted on the snapshot's shared settled backing
      // (FullNodeMain § "ADR-0023 L2.3 A1"). tables=null: byTxIn only, no by-address scan needed.
      SnapshotUtxoLsm liveView =
          new SnapshotUtxoLsm(null, NET, base, overlay, basePoint, maxHistory, foldEvery, null);
      MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
      MultiForkUtxoSink sink =
          new MultiForkUtxoSink(forks, "main", liveView, basePoint, maxHistory, foldEvery);

      // --- The private/orphaned fork bean forged on (heavy churn), slots 101..105. ---------------
      // 101: FUND wallet X — spend base AA, create X. (X is on the canonical chain too: it is the
      //      block we will roll back TO. "Today's ~10,000 ADA funding.")
      byte[] xOut = conwayTxOut(enterpriseAddr(0x11), 9_500_000L);
      byte[] body101 = txBody(List.of(aa), List.of(xOut));
      Transaction.Input x = new Transaction.Input(ConwayTx.txId(body101), 0);
      LedgerPoint p101 = new LedgerPoint(101, hashFor(101));
      sink.applyBlock(p101, conwayBlockWithTx(body101));

      // 102: the "flood" spend of X on the orphaned fork — create Y from X. This spend exists ONLY
      //      on the orphaned suffix; the canonical chain never spends X.
      byte[] yOut = conwayTxOut(enterpriseAddr(0x22), 9_400_000L);
      byte[] body102 = txBody(List.of(x), List.of(yOut));
      Transaction.Input y = new Transaction.Input(ConwayTx.txId(body102), 0);
      sink.applyBlock(new LedgerPoint(102, hashFor(102)), conwayBlockWithTx(body102));

      // 103,104,105: the private/orphaned suffix above the durable tip (101). These extend the
      //      volatile window; none of them (nor the orphaned spend at 102) is durable, so the
      //      durable-tip fold below must leave them entirely in the volatile layers.
      byte[] zOut = conwayTxOut(enterpriseAddr(0x33), 9_300_000L);
      byte[] body103 = txBody(List.of(y), List.of(zOut));
      Transaction.Input z = new Transaction.Input(ConwayTx.txId(body103), 0);
      sink.applyBlock(new LedgerPoint(103, hashFor(103)), conwayBlockWithTx(body103));

      byte[] wOut = conwayTxOut(enterpriseAddr(0x44), 9_200_000L);
      byte[] body104 = txBody(List.of(z), List.of(wOut));
      Transaction.Input w = new Transaction.Input(ConwayTx.txId(body104), 0);
      sink.applyBlock(new LedgerPoint(104, hashFor(104)), conwayBlockWithTx(body104));

      byte[] vOut = conwayTxOut(enterpriseAddr(0x55), 19_000_000L);
      byte[] body105 = txBody(List.of(bb), List.of(vOut));
      sink.applyBlock(new LedgerPoint(105, hashFor(105)), conwayBlockWithTx(body105));

      // Fold bounded by the DURABLE tip (101) — the only fold path after the fix (the 60s
      // FullNodeMain checkpoint thread drives this live with chainDb.immutable().tipSlot()). It
      // settles X's creation (101) into the runs but NOT the orphaned spend at 102, which is above
      // the durable tip. On the PRE-FIX code the depth-triggered inline fold would instead have
      // already settled the orphaned spend at 102 (this assertion caught that: 102 != 101).
      sink.persistUpTo(durableTip);
      assertEquals(
          durableTip,
          liveView.highestFlushedSlot(),
          "the fold is bounded to the durable/committed tip (101); the orphaned spend of X (102) is"
              + " NOT settled into the runs");
      // Pre-condition: X is spent on the orphaned suffix (a volatile layer at 102), so the live
      // view
      // shows X absent before the re-anchor.
      assertFalse(has(liveView, x), "on the orphaned fork X is spent");

      // --- Trusted deep re-anchor onto the canonical chain: roll back to slot 101 (the committed
      // common ancestor). This is what ReorgCoordinator.reorg(...,allowDeepRollback=true) →
      // sink.rollbackTo(ancestor) does live. Pre-fix the fold frontier was AHEAD of this (at the
      // orphaned 102), so the rollback landed below it and could not undo the folded orphan spend;
      // with the fix the fold frontier is bounded to the durable tip (101), so the re-anchor lands
      // AT the frontier and the volatile orphan suffix (102+) is fully truncated away.
      sink.rollbackTo(p101);

      // The canonical chain re-applied above the ancestor does NOT spend X (the flood was
      // orphaned):
      // apply one canonical block that spends BB instead. X must remain untouched.
      byte[] wcOut = conwayTxOut(enterpriseAddr(0x66), 19_500_000L);
      byte[] body102c = txBody(List.of(bb), List.of(wcOut));
      Transaction.Input wc = new Transaction.Input(ConwayTx.txId(body102c), 0);
      sink.applyBlock(new LedgerPoint(102, hashFor(0x102C)), conwayBlockWithTx(body102c));

      // --- Oracle (hand-computed canonical state at slot 101 + one canonical block):
      // ---------------
      //   AA  : spent at 101                       → absent
      //   X   : funded at 101, never spent canonically → PRESENT (value xOut)  <-- the corruption
      //   BB  : spent by the canonical block 102c  → absent
      //   Wc  : created by the canonical block     → present
      Map<Transaction.Input, byte[]> view = byTxIn(liveView, List.of(aa, x, bb, wc));

      assertFalse(view.containsKey(aa), "AA is correctly spent at slot 101");
      assertTrue(view.containsKey(wc), "the canonical block's output is live");

      // THE CORRECTED INVARIANT: X was funded at slot 101 (the rollback point) and spent ONLY on
      // the
      // now-orphaned suffix (slot 102). Pre-fix, the depth-triggered fold settled that orphaned
      // spend
      // into the runs and rollbackTo could not undo a settled run, so the funded UTxO read absent
      // (a
      // wallet balance of 0) even though the node was on the correct chain — recoverable only by a
      // genesis resync (the observed live signature). With the fold bounded to the durable tip
      // (101),
      // the orphaned spend is never folded (it stays a volatile layer at 102), so the deep
      // re-anchor
      // truncates it away and X — settled at the committed tip — survives.
      assertEquals(
          HEX.formatHex(StockTxOut.encode(xOut)),
          view.containsKey(x) ? HEX.formatHex(view.get(x)) : "<ABSENT>",
          "X (funded at slot 101, spent only on the orphaned suffix) must be live after the deep"
              + " re-anchor to slot 101 — the orphan spend is above the durable tip so it is never"
              + " folded, and the re-anchor's truncateTo reverts it");
    }
  }

  // -------------------------------------------------------------------------- helpers

  private static boolean has(SnapshotUtxoLsm view, Transaction.Input in) {
    return byTxIn(view, List.of(in)).containsKey(in);
  }

  private static Map<Transaction.Input, byte[]> byTxIn(
      SnapshotUtxoLsm view, List<Transaction.Input> ins) {
    return decodeUtxoMap(view.byTxIn(txInSetOf(ins)));
  }

  /** A raw Conway block {@code [7, [header, [tx_body], [{}], {}, []]]} carrying one transaction. */
  private static byte[] conwayBlockWithTx(byte[] txBody) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader())
        .writeArrayHeader(1) // transaction_bodies
        .writeEncoded(txBody)
        .writeArrayHeader(1) // transaction_witness_sets (one empty witness set)
        .writeMapHeader(0)
        .writeMapHeader(0) // auxiliary_data_set
        .writeArrayHeader(0) // invalid_transactions
        .toByteArray();
  }

  /** A minimal structurally-valid Conway header (its bytes are never read for UTxO). */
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

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }

  private static byte[] txInSetOf(List<Transaction.Input> ins) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(ins.size());
    for (Transaction.Input in : ins) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.toByteArray();
  }

  private static Map<Transaction.Input, byte[]> decodeUtxoMap(byte[] cbor) {
    Map<Transaction.Input, byte[]> m = new LinkedHashMap<>();
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long n = r.readMapHeader();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader();
      byte[] tx = r.readByteString().toArray(JAVA_BYTE);
      long ix = r.readUInt();
      byte[] outv = r.readRawItem().toArray(JAVA_BYTE);
      m.put(new Transaction.Input(tx, ix), outv);
    }
    return m;
  }
}
