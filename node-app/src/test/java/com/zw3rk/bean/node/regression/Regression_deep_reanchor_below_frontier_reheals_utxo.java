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
import com.zw3rk.bean.node.ChainDbReorgExecutor;
import com.zw3rk.bean.node.ChainSelection;
import com.zw3rk.bean.node.DeepReanchorRederive;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * GREEN gate for the deep-re-anchor UTxO self-heal (RCA option 3, {@code
 * lode/research/storage/utxo-reorg-view-corruption.md}). It drives the <b>real</b> deep-re-anchor
 * seam — {@link ChainDbReorgExecutor}{@code (allowDeepRollback=true)} → {@link ReorgCoordinator} →
 * the production {@link MultiForkUtxoSink} / {@link SnapshotUtxoLsm} over a real {@link ChainDb} /
 * {@link ImmutableDb} — with the {@link DeepReanchorRederive} guard wired in, and asserts the live
 * UTxO view matches the hand-computed canonical oracle after the guard fires.
 *
 * <p><b>The bug this guards.</b> The production leios UTxO sink folds the volatile window's prefix
 * into the {@link SnapshotUtxoLsm} overlay's on-disk runs at its fold cadence; a rollback only
 * truncates the volatile {@code LedgerHandle} layers — it can never <em>value-undo</em> a write
 * already folded into the settled runs. A trusted-seed <b>deep re-anchor</b> ({@code
 * ReorgCoordinator.reorg(..., allowDeepRollback=true)}) deliberately rolls the chain back to an
 * ancestor that — because the overlay's fold frontier races ahead of the chain store's durable tip
 * on an orphaned fork — sits <b>below the overlay's flushed frontier</b>. The orphaned fork's
 * folded spend of a funded UTxO then stays permanently baked into the runs, and the live view reads
 * that funded UTxO as absent (a wallet balance of 0) even though the node is on the correct chain —
 * until a genesis resync wipes the runs (the observed live signature, 2026-07-21/22).
 *
 * <p><b>Scale-invariant synthetic scaling (synthetic ground truth, no oracle).</b> {@code
 * maxHistory} is the {@code k}=2160 fold/rollback boundary, here set to 3 so a handful of blocks
 * reproduce "fold a spend past the frontier, then re-anchor below it". The oracle is hand-computed:
 * after the deep re-anchor onto the canonical chain (which never spends {@code X}), the true UTxO
 * set is known by construction — {@code X} live, its base spend absent. Because the guard
 * re-derives from the local {@link ChainDb} (which is never rolled below its immutable/settled tip,
 * so it holds the canonical chain), the re-derive reproduces exactly that set.
 *
 * <p><b>RED / GREEN.</b> Without the guard invocation in {@link ChainDbReorgExecutor} the deep
 * re-anchor leaves the folded orphan spend in the runs and {@code X} reads absent — the assertion
 * fails (RED). With the guard the overlay is truncated and re-derived from the canonical local
 * chain, so {@code X} is live (GREEN). This test stays enabled: it is the gate that keeps the fix
 * from regressing.
 */
final class Regression_deep_reanchor_below_frontier_reheals_utxo {

  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0; // testnet

  @Test
  void deepReAnchorBelowTheFoldedFrontierReHealsTheFundedUtxo(@TempDir Path dir) throws Exception {
    // Two genesis-funded base UTxOs (the "faucet" funds), immutable off-heap base.
    byte[] aaOut = conwayTxOut(enterpriseAddr(0xA0), 10_000_000L);
    byte[] bbOut = conwayTxOut(enterpriseAddr(0xB0), 20_000_000L);
    Transaction.Input aa = new Transaction.Input(txid(0xAA), 0);
    Transaction.Input bb = new Transaction.Input(txid(0xBB), 1);

    // Small synthetic k: fold once a block is > 3 deep on the selected fork (foldEvery=1 checks
    // every
    // apply) — the faithful scaling of the k=2160 fold/rollback boundary.
    int maxHistory = 3;
    int foldEvery = 1;
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));

    // The canonical block bodies. Block 101 funds X (spend AA, create X) — shared by BOTH forks (it
    // is the block we re-anchor TO). The orphaned suffix spends X; the canonical suffix never does.
    byte[] xOut = conwayTxOut(enterpriseAddr(0x11), 9_500_000L);
    byte[] body101 = txBody(List.of(aa), List.of(xOut)); // spend AA, create X
    Transaction.Input x = new Transaction.Input(ConwayTx.txId(body101), 0);
    byte[] fund101 = conwayBlockWithTx(body101);

    // Orphaned suffix (drives the overlay corruption): 102 spends X; 103..105 are the volatile tail
    // above the folded frontier that the deep re-anchor rolls back.
    byte[] body102 = txBody(List.of(x), List.of(conwayTxOut(enterpriseAddr(0x22), 9_400_000L)));
    Transaction.Input y = new Transaction.Input(ConwayTx.txId(body102), 0);
    byte[] spend102 = conwayBlockWithTx(body102);
    byte[] body103 = txBody(List.of(y), List.of(conwayTxOut(enterpriseAddr(0x33), 9_300_000L)));
    Transaction.Input z = new Transaction.Input(ConwayTx.txId(body103), 0);
    byte[] spend103 = conwayBlockWithTx(body103);
    byte[] body104 = txBody(List.of(z), List.of(conwayTxOut(enterpriseAddr(0x44), 9_200_000L)));
    byte[] spend104 = conwayBlockWithTx(body104);
    byte[] spend105 =
        conwayBlockWithTx(
            txBody(List.of(bb), List.of(conwayTxOut(enterpriseAddr(0x55), 19_000_000L))));

    // Canonical suffix above the ancestor: 102c spends BB (create Wc). It NEVER spends X.
    byte[] wcOut = conwayTxOut(enterpriseAddr(0x66), 19_500_000L);
    byte[] body102c = txBody(List.of(bb), List.of(wcOut));
    Transaction.Input wc = new Transaction.Input(ConwayTx.txId(body102c), 0);
    byte[] canon102 = conwayBlockWithTx(body102c);

    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(aa.txId(), aa.index(), aaOut),
                        new RawUtxoStore.Entry(bb.txId(), bb.index(), bbOut))
                    .iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
        ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {

      // The production leios wiring: a SnapshotUtxoLsm as the live N2C query view, driven by a
      // MultiForkUtxoSink over a MultiForkUtxo rooted on the snapshot's shared settled backing.
      SnapshotUtxoLsm liveView =
          new SnapshotUtxoLsm(null, NET, base, overlay, basePoint, maxHistory, foldEvery, null);
      MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
      MultiForkUtxoSink sink =
          new MultiForkUtxoSink(forks, "main", liveView, basePoint, maxHistory, foldEvery);

      // --- Phase 1: drive the sink through the ORPHANED fork, then SETTLE 101+102 into the runs.
      // ---
      sink.applyBlock(new LedgerPoint(101, hashFor(101)), fund101);
      sink.applyBlock(new LedgerPoint(102, hashFor(102)), spend102);
      sink.applyBlock(new LedgerPoint(103, hashFor(103)), spend103);
      sink.applyBlock(new LedgerPoint(104, hashFor(104)), spend104);
      sink.applyBlock(new LedgerPoint(105, hashFor(105)), spend105);
      // The inline depth-triggered fold was removed by the complementary option-1 fix (folding is
      // now
      // bounded by the chain store's durable tip via persistUpTo). Settle the prefix up to slot 102
      // explicitly, constructing exactly the pre-corrupted overlay this guard must repair: the
      // orphaned spend of X (slot 102) is now baked into the settled runs (frontier = 102), above
      // the
      // slot-101 ancestor the deep re-anchor rolls back to.
      sink.persistUpTo(102);
      assertEquals(
          102,
          liveView.highestFlushedSlot(),
          "101 and 102 (incl. the orphaned spend of X) are settled into the runs");
      assertFalse(has(liveView, x), "on the orphaned fork X is spent — the pre-condition");

      // --- Phase 2: the chain store holds the ORPHANED chain (101..105) the follow committed.
      // -------
      // Real Conway bodies so the guard's SettledSinkReplay can re-fold them; header-derived hashes
      // chain the blocks. The canonical block 101 (fund X) is SHARED — it is the re-anchor
      // ancestor.
      BlockHeader h101 = header(1, 0, new byte[0]); // block 101, the shared ancestor (funds X)
      BlockHeader h102o = header(2, 9, h101.headerHash()); // orphan 102 (spends X)
      BlockHeader h103o = header(3, 9, h102o.headerHash());
      BlockHeader h104o = header(4, 9, h103o.headerHash());
      BlockHeader h105o = header(5, 9, h104o.headerHash());
      chainDb.addBlock(stored(h101, fund101));
      chainDb.addBlock(stored(h102o, spend102));
      chainDb.addBlock(stored(h103o, spend103));
      chainDb.addBlock(stored(h104o, spend104));
      chainDb.addBlock(stored(h105o, spend105));

      // The trusted seed's CANONICAL branch: the shared block 101, then 102c (spends BB, not X).
      BlockHeader h102c = header(2, 0, h101.headerHash());
      List<BlockHeader> canonicalBranch = List.of(h101, h102c);
      Map<String, byte[]> bodyByHeaderHash =
          Map.of(HEX.formatHex(h102c.headerHash()), canon102); // the suffix builder's body source
      ChainDbReorgExecutor.BranchBuilder builder =
          headers -> {
            List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
            for (BlockHeader h : headers) {
              byte[] body = bodyByHeaderHash.get(HEX.formatHex(h.headerHash()));
              out.add(
                  new ReorgCoordinator.ForkBlock(
                      new ChainDb.Block(
                          h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), h.rawHeader(), body),
                      new LedgerPoint(h.slot(), h.headerHash()),
                      body));
            }
            return Optional.of(out);
          };

      // The deep-re-anchor executor WITH the RCA-option-3 self-heal guard. The guard resets the
      // UTxO
      // to the base and re-derives it from the local ChainDb (reusing SettledSinkReplay), the
      // in-node
      // equivalent of the genesis resync that recovers today.
      DeepReanchorRederive guard =
          new DeepReanchorRederive(liveView, sink, sink, chainDb, basePoint);
      ChainDbReorgExecutor deep =
          new ChainDbReorgExecutor(
              chainDb,
              new ReorgCoordinator(chainDb, sink),
              builder,
              /* allowDeepRollback= */ true,
              guard);

      // Re-anchor onto the canonical chain: the common ancestor is block 101 (slot 101) — BELOW the
      // folded frontier (102). This rolls the chain store back to 101 and applies 102c.
      ChainDbReorgExecutor.ExecReport report =
          deep.executeReport(h101.headerHash(), canonicalBranch);
      assertEquals(
          ChainSelection.Outcome.SWITCHED, report.outcome(), "the deep re-anchor must commit");
      assertEquals(
          2, chainDb.tip().orElseThrow().blockNo(), "the chain store is on the canonical tip");

      // --- Oracle (hand-computed canonical state after the re-anchor):
      // --------------------------------
      //   AA  : spent at 101                            → absent
      //   X   : funded at 101, never spent canonically  → PRESENT (value xOut)  <-- the corruption
      //   BB  : spent by the canonical block 102c       → absent
      //   Wc  : created by 102c                         → present
      //   Y   : the orphaned spend's output — gone      → absent
      Map<Transaction.Input, byte[]> view = byTxIn(liveView, List.of(aa, x, bb, wc, y));
      assertFalse(view.containsKey(aa), "AA is spent at slot 101");
      assertFalse(view.containsKey(bb), "BB is spent by the canonical block 102c");
      assertFalse(view.containsKey(y), "the orphaned fork's output is gone after the re-anchor");
      assertTrue(view.containsKey(wc), "the canonical block's output is live");
      assertEquals(
          HEX.formatHex(StockTxOut.encode(xOut)),
          view.containsKey(x) ? HEX.formatHex(view.get(x)) : "<ABSENT>",
          "X (funded at 101, spent only on the orphaned suffix) must be LIVE after the deep"
              + " re-anchor — the guard re-derived it from the canonical local chain");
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

  /** A Conway header whose header-hash is content-derived (so blocks chain deterministically). */
  private static BlockHeader header(int n, int variant, byte[] prev) {
    byte[] raw = new byte[] {(byte) n, (byte) variant, 0x5A};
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
