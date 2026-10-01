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

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.StockTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression — the SINGLE-PEER {@link SnapshotUtxoLsm} follow path (the {@code NodeFollower} ledger
 * sink; NOT the leios {@code MultiForkUtxoSink}) corrupts the live UTxO view on an in-window reorg
 * that reaches <b>below the folded frontier</b>.
 *
 * <p><b>The bug (RCA candidate (a), {@code
 * lode/research/storage/utxo-reorg-view-corruption.md}).</b> {@link SnapshotUtxoLsm#rollbackTo}
 * used to be a <em>no-op</em> whenever the target was not a volatile point / the settled point /
 * the base point — i.e. a real block that had already been folded into the settled overlay runs.
 * The volatile layers support value-undo-free rollback (drop layers), but a folded spend/create is
 * never undone, and the no-op also left {@link SnapshotUtxoLsm#currentPoint()} at the (higher)
 * pre-rollback tip, so {@code applyDiff}'s slot-based idempotency guard then SILENTLY SKIPPED every
 * re-applied block of the winning branch — the view froze on the orphaned fork's state (the
 * ep17-class "view frozen" failure, but for the UTxO).
 *
 * <p><b>The scenario (mirrors the primary RCA repro, but on the real single-peer engine).</b> A
 * genesis-funded UTxO {@code X} is created at slot 101 (on both forks) and spent at slot 102 (a
 * spend that exists <em>only</em> on the orphaned suffix); filler blocks 103–105 push 101 and 102
 * {@code > maxHistory} deep so they FOLD into the overlay runs — the orphaned spend of {@code X} is
 * now settled. A deep re-anchor {@code rollbackTo(101)} then rolls back <em>below</em> the folded
 * frontier (102). The hand-computed canonical state at slot 101 is: base {@code AA} spent, {@code
 * X} <b>live</b> (its 102 spend was orphaned), the 102 output gone. The engine must restore exactly
 * that, and must not skip the re-applied canonical branch.
 *
 * <p>RED before the fix ({@code X} reads {@code <ABSENT>} — the folded orphan spend is never rolled
 * back, and the re-applied canonical block is skipped by the stale tip); GREEN after.
 */
final class Regression_single_peer_reorg_utxo_rollback {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  @Test
  void fundedUtxoSpentOnlyOnAnOrphanedSuffixSurvivesADeepReAnchor(@TempDir Path dir)
      throws Exception {
    byte[] txidA = txId(0xAA); // a genesis-funded base UTxO, spent at 101 on BOTH forks
    byte[] txidB = txId(0xBB); // a second base UTxO the canonical re-apply spends
    byte[] addrX = enterpriseAddr(0x11);
    byte[] xOut = conwayTxOut(addrX, 9_500_000);

    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(
                            txidA, 0, conwayTxOut(enterpriseAddr(0xAA), 5_000_000)),
                        new RawUtxoStore.Entry(
                            txidB, 0, conwayTxOut(enterpriseAddr(0xBB), 3_000_000)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
      // A small rollback window (maxHistory=3) + eager flush (flushEvery=1): the faithful scaling
      // of
      // the k=2160 fold boundary — the bug is scale-invariant.
      SnapshotUtxoLsm impl = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 3, 1, null);

      // 1) fund X at slot 101 — spend base AA, create X (X is on BOTH forks).
      ConwayBlockBody b101 = spendAndCreate(txidA, xOut);
      byte[] txidX = bodyTxId(b101);
      impl.apply(new LedgerPoint(101, hashFor(101)), b101);

      // 2) spend X at slot 102 — a spend that exists ONLY on the orphaned suffix.
      ConwayBlockBody b102 = spendAndCreate(txidX, conwayTxOut(enterpriseAddr(0x22), 9_400_000));
      byte[] txid102 = bodyTxId(b102);
      impl.apply(new LedgerPoint(102, hashFor(102)), b102);

      // 3) filler 103–105 so 101 and 102 fall > maxHistory deep and FOLD into the overlay runs.
      byte[] txid102out = txid102; // each filler spends the previous block's created output
      ConwayBlockBody b103 =
          spendAndCreate(txid102out, conwayTxOut(enterpriseAddr(0x33), 9_300_000));
      byte[] txid103 = bodyTxId(b103);
      impl.apply(new LedgerPoint(103, hashFor(103)), b103);
      ConwayBlockBody b104 = spendAndCreate(txid103, conwayTxOut(enterpriseAddr(0x44), 9_200_000));
      byte[] txid104 = bodyTxId(b104);
      impl.apply(new LedgerPoint(104, hashFor(104)), b104);
      ConwayBlockBody b105 = spendAndCreate(txid104, conwayTxOut(enterpriseAddr(0x55), 9_100_000));
      impl.apply(new LedgerPoint(105, hashFor(105)), b105);

      // The orphaned spend of X (block 102) is now settled: the frontier is at slot 102.
      assertEquals(102, impl.resumePoint().slot(), "blocks 101 and 102 folded — frontier at 102");
      assertEquals(
          0,
          mapSize(impl.byTxIn(txInQuery(txidX, 0))),
          "X is spent on the orphaned suffix before the rollback");

      // 4) deep re-anchor: roll back to slot 101 — BELOW the folded frontier (102).
      impl.rollbackTo(new LedgerPoint(101, hashFor(101)));

      // Oracle (hand-computed canonical state at slot 101): AA spent, X LIVE, the 102 output gone.
      assertEquals(
          0,
          mapSize(impl.byTxIn(txInQuery(txidA, 0))),
          "base AA stays spent (it was spent at 101 on both forks)");
      assertEquals(
          1,
          mapSize(impl.byTxIn(txInQuery(txidX, 0))),
          "X (funded at 101, spent only on the orphaned suffix) must be LIVE after the deep"
              + " re-anchor — the folded orphan spend must be rolled back");
      assertArrayEquals(
          StockTxOut.encode(xOut),
          firstTxOut(impl.byTxIn(txInQuery(txidX, 0))),
          "the restored X TxOut is byte-exact");
      assertEquals(
          1,
          mapSize(impl.byAddress(addrQuery(addrX))),
          "X is live over the by-address surface too");
      assertEquals(
          0, mapSize(impl.byTxIn(txInQuery(txid102, 0))), "the orphaned block-102 output is gone");
      assertEquals(
          new LedgerPoint(101, hashFor(101)), impl.currentPoint(), "applied point rewound to 101");

      // 5) re-apply a canonical block that does NOT touch X, at a slot ≤ the old tip (105): the
      //    idempotency guard must NOT skip it (currentPoint must have been rewound to 101, not left
      //    at 105) — otherwise the winning branch would be silently dropped (the "view frozen"
      // facet).
      ConwayBlockBody canonical =
          spendAndCreate(txidB, conwayTxOut(enterpriseAddr(0x66), 2_900_000));
      byte[] txidCanonical = bodyTxId(canonical);
      impl.apply(new LedgerPoint(103, hashFor(0x103b)), canonical);

      assertEquals(
          1,
          mapSize(impl.byTxIn(txInQuery(txidCanonical, 0))),
          "the re-applied canonical output must be live — not skipped by a stale currentPoint");
      assertEquals(
          0, mapSize(impl.byTxIn(txInQuery(txidB, 0))), "the canonical block spent base BB");
      assertEquals(
          1,
          mapSize(impl.byTxIn(txInQuery(txidX, 0))),
          "X remains live after the canonical re-apply");
    }
  }

  // ------------------------------------------------------------------ helpers (mirror
  // SnapshotUtxoLsmTest)

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  /** A distinct 32-byte header hash per slot. */
  private static byte[] hashFor(int seed) {
    byte[] h = new byte[32];
    h[0] = (byte) (seed >>> 8);
    h[1] = (byte) seed;
    return h;
  }

  /** A Conway ada-only TxOut {@code {0: address, 1: coin}}. */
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
    a[0] = 0x60; // enterprise, testnet
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] txInQuery(byte[] txid, long ix) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txid)
        .writeUInt(ix)
        .toByteArray();
  }

  private static byte[] addrQuery(byte[] addr) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(addr).toByteArray();
  }

  private static int mapSize(byte[] utxoMapCbor) {
    return (int) new CborReader(MemorySegment.ofArray(utxoMapCbor)).readMapHeader();
  }

  /**
   * The first TxOut value in a {@code { [txid, ix] => txOut }} map, verbatim (or null if empty).
   */
  private static byte[] firstTxOut(byte[] utxoMapCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(utxoMapCbor));
    if (r.readMapHeader() <= 0) {
      return null;
    }
    r.readArrayHeader(); // [txid, ix]
    r.readByteString(); // txid
    r.readUInt(); // ix
    return r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // the TxOut value, byte-for-byte
  }

  /** A block: one valid tx spending {@code (spendTxid, 0)} and creating {@code newTxOut}. */
  private static ConwayBlockBody spendAndCreate(byte[] spendTxid, byte[] newTxOut) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spendTxid)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(spendTxid, 0)), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }

  private static byte[] bodyTxId(ConwayBlockBody block) {
    return ConwayTx.txId(block.transactions().get(0).bodyBytes());
  }
}
