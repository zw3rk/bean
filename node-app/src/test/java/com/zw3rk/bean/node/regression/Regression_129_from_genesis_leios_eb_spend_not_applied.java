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

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.localclient.SnapshotUtxoLsm;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression #129 — the from-genesis UTxO must remove a coin spent by a Leios <b>Endorser Block</b>
 * transaction, not just by a ranking block's own {@code tx_bodies}.
 *
 * <p><b>The bug (proven on magic-164).</b> On the Linear-Leios testnet the producer built and
 * diffused the BEAN2 pool-registration transaction spending {@code
 * 01c5d93d0d819cc846211e0503e562014ae8458be55c07a78145e7da6d416a8d#0} (a 10 000-ADA BEAN1 change
 * output, created by ranking block 100609). A stock {@code cardano-node 11.0.1.164} on the same
 * chain had that input <b>spent since ranking block 100700 / slot 2 149 134</b> — by a transaction
 * carried in the Endorser Block that block 100700 announces ({@code announced_eb ed1ce3a8…}, 28 407
 * B), <em>not</em> in any ranking block's {@code tx_bodies}. An exhaustive scan of bean's whole
 * ImmutableDB (125 k blocks) finds the input spent in <b>zero</b> ranking blocks. Bean's live UTxO
 * folds only ranking blocks ({@link SnapshotUtxoLsm#applyBlock(LedgerPoint, byte[])} → {@code
 * UtxoBlockDiff.of} over the four Conway segments) and never applies the announced/certified EB's
 * transactions, so it served the input as unspent and forged the double-spend the network rejected.
 * This affects a whole transaction <em>class</em> — every EB-only spend — a broad from-genesis UTxO
 * correctness gap for Leios.
 *
 * <p><b>The fix.</b> {@link SnapshotUtxoLsm#applyBlock(LedgerPoint, byte[], List)} applies the
 * ranking block together with its Endorser Block's transaction bodies (fetched by hash over the
 * Leios protocol), so an EB spend tombstones its input. This test replays exactly that shape: a
 * ranking block whose {@code tx_bodies} does <em>not</em> touch the input, plus an EB transaction
 * that spends it — and asserts the input is gone. The prior RB-only path (asserted first) leaves it
 * present: that is the bug.
 */
final class Regression_129_from_genesis_leios_eb_spend_not_applied {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  /** The exact input the BEAN2 double-spend consumed on magic-164. */
  private static final byte[] TARGET_TXID =
      HexFormat.of().parseHex("01c5d93d0d819cc846211e0503e562014ae8458be55c07a78145e7da6d416a8d");

  private static final long TARGET_IX = 0;

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, testnet
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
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

  /** A minimal valid tx body {@code {0:[[txid,ix]], 1:[out], 2:fee}} spending one input. */
  private static byte[] spendBody(byte[] spendTxid, long spendIx, byte[] out, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spendTxid)
        .writeUInt(spendIx)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(out)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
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

  private static int mapSize(byte[] utxoMapCbor) {
    return (int) new CborReader(MemorySegment.ofArray(utxoMapCbor)).readMapHeader();
  }

  private static byte[] loadDijkstraRb() throws Exception {
    try (java.io.InputStream in =
        Regression_129_from_genesis_leios_eb_spend_not_applied.class.getResourceAsStream(
            "/leios/rb-81117-dijkstra.cbor")) {
      return in.readAllBytes();
    }
  }

  private static SnapshotUtxoLsm withTargetPresent(Path dir) throws Exception {
    // Seed the base UTxO with the target output present (the 10 000-ADA BEAN1 change).
    RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(
                    new RawUtxoStore.Entry(
                        TARGET_TXID, TARGET_IX, conwayTxOut(enterpriseAddr(0x1f), 10_000_000_000L)))
                .iterator());
    LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK);
    // basePoint at origin; the RB is applied at rb-81117's slot (a Dijkstra ranking block).
    return new SnapshotUtxoLsm(
        null, 0, base, overlay, new LedgerPoint(0, new byte[32]), 2160, null);
  }

  @Test
  void rankingBlockAloneLeavesTheEbSpentInputPresent(@TempDir Path dir) throws Exception {
    // The deployed follow path: applyBlock(point, rankingBlock) — no Endorser Block transactions.
    byte[] rb = loadDijkstraRb();
    SnapshotUtxoLsm utxo = withTargetPresent(dir);
    assertEquals(
        1, mapSize(utxo.byTxIn(txInQuery(TARGET_TXID, TARGET_IX))), "target present before");

    utxo.applyBlock(new LedgerPoint(1_689_116, new byte[32]), rb);

    // THE BUG: the ranking block did not carry the spend (it lived only in the announced EB), so
    // bean still serves the coin as unspent — and would build the double-spend the network rejects.
    assertEquals(
        1,
        mapSize(utxo.byTxIn(txInQuery(TARGET_TXID, TARGET_IX))),
        "ranking-block-only apply leaves the EB-spent input present (the #129 double-spend bug)");
  }

  @Test
  void rankingBlockWithEndorserBlockTxRemovesTheSpentInput(@TempDir Path dir) throws Exception {
    // The fix: applyBlock(point, rankingBlock, endorserBlockTxBodies) — the EB's spend is applied.
    byte[] rb = loadDijkstraRb();
    byte[] ebSpend =
        spendBody(
            TARGET_TXID,
            TARGET_IX,
            conwayTxOut(enterpriseAddr(0x2a), 9_800_000_000L),
            200_000_000L);
    SnapshotUtxoLsm utxo = withTargetPresent(dir);
    assertEquals(
        1, mapSize(utxo.byTxIn(txInQuery(TARGET_TXID, TARGET_IX))), "target present before");

    utxo.applyBlock(new LedgerPoint(1_689_116, new byte[32]), rb, List.of(ebSpend));

    assertEquals(
        1_689_116, utxo.currentPoint().slot(), "the ranking block was applied (point advanced)");
    assertEquals(
        0,
        mapSize(utxo.byTxIn(txInQuery(TARGET_TXID, TARGET_IX))),
        "the Endorser Block transaction's spend tombstones the input — no more double-spend");
  }
}
