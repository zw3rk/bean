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
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.ResumeUtxoReplay;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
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
 * Regression gate for the from-db resume that dropped the live UTxO's volatile window (RCA: {@code
 * lode/research/storage/utxo-resume-loses-volatile-window.md}; live 2026-07-22, bundle {@code
 * c556bbaa8}).
 *
 * <p><b>The bug.</b> On a <em>snapshot-less</em> (from-genesis) restart the off-heap LSM UTxO
 * overlay resumes only at its durable checkpoint (the settled tip), and the production {@link
 * MultiForkUtxoSink} is rooted there. σ and η are re-folded from the WHOLE local {@link ChainDb} on
 * boot, but nothing re-applies the UTxO's <b>volatile window</b> {@code (checkpoint, local-tip]}:
 * {@link com.zw3rk.bean.node.SettledSinkReplay} — the primitive that walks the local chain
 * (settled + volatile fragment) into the UTxO — runs only on the snapshot path, and the
 * from-genesis follow seeds at the LOCAL chain tip and validates forward, so it never re-delivers
 * that window. Every UTxO created in the last-{@code k} window (e.g. that day's 10,000-ADA wallet
 * funding) is therefore permanently absent from {@code query utxo} until a genesis resync. Fix (1)
 * ({@code 2a0f71ef7}) surfaced it: folding is now bounded to the durable tip, so the volatile
 * window is no longer settled into the runs and is consistently dropped on restart.
 *
 * <p><b>Scale-invariant synthetic scaling (synthetic ground truth, no oracle).</b> The {@code
 * k}=2160 boundary is scaled to a durable checkpoint of slot 102: the funded output {@code X} is
 * created at slot 104 — in the volatile window {@code (102, 105]}, so fix (1) never folds it into
 * the runs. The oracle is hand-computed: {@code X} is funded at 104 and never spent, so after the
 * resume re-applies the window {@code X} must be LIVE (value {@code xOut}).
 *
 * <p><b>RED / GREEN.</b> The test drives the <b>real</b> production stack — {@link ChainDb}/{@link
 * ImmutableDb}, {@link RawUtxoStore} base, {@link LsmUtxoStore} overlay, {@link SnapshotUtxoLsm}
 * query view, {@link MultiForkUtxo}, {@link MultiForkUtxoSink} — and simulates a genuine from-db
 * resume: {@code persistUpTo(102)} the durable checkpoint, then <b>close + reopen the base/overlay
 * from disk</b> so {@code SnapshotUtxoLsm.loadCheckpoint} resumes {@code currentPoint} at 102 and
 * the sink is rooted there (the runs hold {@code X} absent). It then invokes the real resume
 * rebuild path — {@link ResumeUtxoReplay#rebuild} over the local {@link ChainDb} — and a following
 * block. With the pre-fix no-op {@code rebuild} the window is not re-applied and {@code X} reads
 * absent (the assertion fails, RED); with the fix it replays {@code (102, 105]} and {@code X} is
 * live (GREEN).
 */
final class Regression_utxo_resume_loses_volatile_window {

  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0; // testnet
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  @Test
  void fromDbResumeReAppliesTheVolatileWindowSoRecentFundingIsLive(@TempDir Path dir)
      throws Exception {
    // Two genesis-funded base UTxOs (the "faucet" funds), immutable off-heap base.
    byte[] aaOut = conwayTxOut(enterpriseAddr(0xA0), 10_000_000L);
    byte[] bbOut = conwayTxOut(enterpriseAddr(0xB0), 20_000_000L);
    Transaction.Input aa = new Transaction.Input(txid(0xAA), 0);
    Transaction.Input bb = new Transaction.Input(txid(0xBB), 1);

    // Small synthetic k (parity with SnapshotUtxoLsm's cadence — the multi-fork sink no longer
    // folds
    // autonomously; persistUpTo(durableTip) is the only fold path after fix 1). The faithful
    // scaling
    // of the k=2160 boundary is the DURABLE checkpoint: the committed/settled tip is slot 102, and
    // the funding X (slot 104) sits in the volatile window (102, 105] above it — the exact
    // production shape (funding < k deep on the committed chain), at disk speed.
    int maxHistory = 3;
    int foldEvery = 1;
    long durableTip = 102; // the ChainDb DURABLE (immutable/settled) tip the checkpoint bounds to
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
    Path baseDir = dir.resolve("base");
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("utxo.point");

    // The canonical chain 101..105, chained by content-derived header hashes so a block's (slot,
    // hash) is stable across the "restart" and SettledSinkReplay re-applies it with the same point.
    //   101: spend AA → P      (settled ≤ 102, folded into the runs)
    //   102: spend P  → Q      (settled ≤ 102, folded into the runs) — the durable tip
    //   103: spend Q  → R      (VOLATILE — dropped on restart)
    //   104: spend R  → X      (VOLATILE — "today's 10,000-ADA funding"; must survive the resume)
    //   105: spend BB → S      (VOLATILE — dropped on restart)
    byte[] pOut = conwayTxOut(enterpriseAddr(0x11), 9_900_000L);
    byte[] body101 = txBody(List.of(aa), List.of(pOut));
    Transaction.Input p = new Transaction.Input(ConwayTx.txId(body101), 0);
    byte[] qOut = conwayTxOut(enterpriseAddr(0x22), 9_800_000L);
    byte[] body102 = txBody(List.of(p), List.of(qOut));
    Transaction.Input q = new Transaction.Input(ConwayTx.txId(body102), 0);
    byte[] rOut = conwayTxOut(enterpriseAddr(0x33), 9_700_000L);
    byte[] body103 = txBody(List.of(q), List.of(rOut));
    Transaction.Input r = new Transaction.Input(ConwayTx.txId(body103), 0);
    byte[] xOut = conwayTxOut(enterpriseAddr(0x44), 9_600_000L); // the funding output
    byte[] body104 = txBody(List.of(r), List.of(xOut));
    Transaction.Input x = new Transaction.Input(ConwayTx.txId(body104), 0);
    byte[] sOut = conwayTxOut(enterpriseAddr(0x55), 19_000_000L);
    byte[] body105 = txBody(List.of(bb), List.of(sOut));
    Transaction.Input s = new Transaction.Input(ConwayTx.txId(body105), 0);
    // 106: the first block the follow re-applies FORWARD after the resume (spend S → create T).
    byte[] tOut = conwayTxOut(enterpriseAddr(0x66), 18_900_000L);
    byte[] body106 = txBody(List.of(s), List.of(tOut));
    Transaction.Input t = new Transaction.Input(ConwayTx.txId(body106), 0);

    BlockHeader h101 = header(1, prevOf(basePoint));
    BlockHeader h102 = header(2, h101.headerHash());
    BlockHeader h103 = header(3, h102.headerHash());
    BlockHeader h104 = header(4, h103.headerHash());
    BlockHeader h105 = header(5, h104.headerHash());
    BlockHeader h106 = header(6, h105.headerHash());

    // The local chain store survives the "restart" (the ChainDb + its volatile-fragment; here an
    // ImmutableDb with k=2160, so 101..105 stay in the volatile fragment SettledSinkReplay walks).
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      chainDb.addBlock(stored(h101, conwayBlockWithTx(body101)));
      chainDb.addBlock(stored(h102, conwayBlockWithTx(body102)));
      chainDb.addBlock(stored(h103, conwayBlockWithTx(body103)));
      chainDb.addBlock(stored(h104, conwayBlockWithTx(body104)));
      chainDb.addBlock(stored(h105, conwayBlockWithTx(body105)));

      // --- Run 1: follow to the live tip 105, then Option-C persist bounded to the durable tip
      // 102.
      try (RawUtxoStore base =
              RawUtxoStore.build(
                  baseDir,
                  List.of(
                          new RawUtxoStore.Entry(aa.txId(), aa.index(), aaOut),
                          new RawUtxoStore.Entry(bb.txId(), bb.index(), bbOut))
                      .iterator());
          LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
        SnapshotUtxoLsm liveView =
            new SnapshotUtxoLsm(
                null, NET, base, overlay, basePoint, maxHistory, foldEvery, pointFile);
        MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
        MultiForkUtxoSink sink =
            new MultiForkUtxoSink(forks, "main", liveView, basePoint, maxHistory, foldEvery);

        sink.applyBlock(pointOf(h101), conwayBlockWithTx(body101));
        sink.applyBlock(pointOf(h102), conwayBlockWithTx(body102));
        sink.applyBlock(pointOf(h103), conwayBlockWithTx(body103));
        sink.applyBlock(pointOf(h104), conwayBlockWithTx(body104));
        sink.applyBlock(pointOf(h105), conwayBlockWithTx(body105));
        assertTrue(has(liveView, x), "X is live on the running node before the restart");

        // Option C (fix 1): fold + checkpoint bounded to the DURABLE tip (102). 101,102 settle into
        // the runs; X (104) stays a volatile layer, so a restart loses it from the runs.
        sink.persistUpTo(durableTip);
        assertEquals(
            durableTip,
            liveView.highestFlushedSlot(),
            "the durable checkpoint is bounded to the settled tip (102); X's funding block (104) is"
                + " NOT folded into the runs");
      } // close base + overlay — the "shutdown".

      // --- Run 2: resume from disk. loadCheckpoint resumes the overlay at the durable tip (102).
      try (RawUtxoStore base2 = RawUtxoStore.open(baseDir);
          LsmUtxoStore overlay2 = LsmUtxoStore.open(overlayDir, BPK)) {
        SnapshotUtxoLsm resumed =
            new SnapshotUtxoLsm(
                null, NET, base2, overlay2, basePoint, maxHistory, foldEvery, pointFile);
        assertEquals(
            durableTip,
            resumed.currentPoint().slot(),
            "the reopened overlay resumes at the durable checkpoint (102), below the local tip"
                + " (105)");
        MultiForkUtxo forks2 = new MultiForkUtxo(resumed.settledBacking(), "main");
        MultiForkUtxoSink sink2 =
            new MultiForkUtxoSink(
                forks2, "main", resumed, resumed.currentPoint(), maxHistory, foldEvery);

        // Pre-condition: the volatile window is gone from the runs, so X reads absent right after
        // the
        // resume (the funding that a from-db resume dropped to 0 on the live node).
        assertFalse(
            has(resumed, x), "X is absent right after the resume — the volatile window is gone");

        // --- The real resume rebuild path: re-apply the local ChainDb window (102, 105] into the
        // UTxO sink, then let the follow compose block 106 forward on top. Pre-fix ResumeUtxoReplay
        // .rebuild is a no-op (the from-genesis gap) → X stays absent; with the fix it replays
        // 103,104,105 from the local chain (settled + volatile fragment) → X is re-created.
        ResumeUtxoReplay.rebuild(chainDb, sink2, resumed.currentPoint());
        sink2.applyBlock(pointOf(h106), conwayBlockWithTx(body106)); // the follow, forward from 105

        // --- Oracle (hand-computed canonical state at the local tip + one follow block):
        //   AA : spent at 101                         → absent
        //   X  : funded at 104, never spent           → PRESENT (value xOut)   <-- the dropped
        // funding
        //   S  : created at 105, spent by 106         → absent
        //   T  : created by the follow block 106      → present
        Map<Transaction.Input, byte[]> view = byTxIn(resumed, List.of(aa, x, s, t));
        assertFalse(view.containsKey(aa), "AA is spent at slot 101");
        assertFalse(view.containsKey(s), "S is spent by the follow block 106");
        assertTrue(
            view.containsKey(t), "the follow block's output is live (forward apply composes)");
        assertEquals(
            HEX.formatHex(StockTxOut.encode(xOut)),
            view.containsKey(x) ? HEX.formatHex(view.get(x)) : "<ABSENT>",
            "X (funded at slot 104, in the volatile window (102,105], never spent) must be LIVE"
                + " after the from-db resume re-applies the window from the local chain — pre-fix"
                + " it read <ABSENT> (the volatile window was never re-applied on a from-genesis"
                + " resume)");
      }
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

  private static LedgerPoint pointOf(BlockHeader h) {
    return new LedgerPoint(h.slot(), h.headerHash());
  }

  private static byte[] prevOf(LedgerPoint base) {
    return base.hash();
  }

  /** A Conway header whose header-hash is content-derived (so blocks chain deterministically). */
  private static BlockHeader header(int n, byte[] prev) {
    byte[] raw = new byte[] {(byte) n, 0x5A, (byte) (n * 7)};
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        n,
        100L + n,
        prev,
        new byte[28],
        new byte[64],
        1L,
        new byte[32],
        0L,
        9L,
        0L,
        raw);
  }

  /** A {@link ChainDb.Block} carrying the real Conway {@code body}, keyed by the header's hash. */
  private static ChainDb.Block stored(BlockHeader h, byte[] body) {
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), h.rawHeader(), body);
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
    for (Transaction.Input sp : spends) {
      w.writeArrayHeader(2).writeBytes(sp.txId()).writeUInt(sp.index());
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
