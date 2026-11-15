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
package com.zw3rk.bean.consensus.utxo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * G16: a ranking block folded together with the Endorser-Block closure it certifies applies the
 * closure FIRST, onto the parent, and the ranking block's own transactions after it — upstream's
 * order (ouroboros-consensus {@code 840e789b} {@code Storage/LedgerDB/Forker.hs:676-687}: {@code
 * resolveAndApplyLeiosClosure ... ls}, then {@code tickThenApply evs cfg b extSt{ledgerState =
 * lcaStateAfterEB}}, returning {@code prependDiffs lcaClosureDiff blockDiff}). The UTxO fold used
 * to apply the ranking block first, so an output a closure transaction creates and a ranking-block
 * transaction spends ended {@code Present}: the closure's later put overwrote the spend and the
 * live view served (and could re-spend) an output the block consumed.
 */
final class Regression_g16_closure_folds_before_the_ranking_block {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  // (-) the defect: an RB spend of an output the closure creates must stay spent.
  @Test
  void aRankingBlockSpendOfAClosureOutputIsNotResurrected() {
    byte[] parentIn = id(0x11);
    byte[] ebOut = txOut(0x12, 4_000_000);
    byte[] ebBody = body(List.of(new Transaction.Input(parentIn, 0)), List.of(ebOut));
    byte[] ebId = ConwayTx.txId(ebBody);
    byte[] rbOut = txOut(0x13, 3_000_000);
    ConwayBlockBody rb = rankingBlock(List.of(new Transaction.Input(ebId, 0)), List.of(rbOut));
    byte[] rbId = ConwayTx.txId(rb.transactions().get(0).bodyBytes());

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(rb, List.of(ebBody));

    assertSame(
        UtxoLookup.TOMBSTONE,
        diff.get(new UtxoKey(ebId, 0)),
        "the closure creates ebId#0 onto the parent, the ranking block then spends it");
    assertSame(UtxoLookup.TOMBSTONE, diff.get(new UtxoKey(parentIn, 0)), "the closure's spend");
    assertPresent(rbOut, diff.get(new UtxoKey(rbId, 0)), "the ranking block's own output");
    assertEquals(3, diff.size());
  }

  // (-) the same through the live view and its rollback undo.
  @Test
  void theLiveViewServesTheSpendAndARollbackRestoresTheParent(@TempDir Path dir) throws Exception {
    byte[] seed = id(0x21);
    byte[] ebOut = txOut(0x22, 4_000_000);
    byte[] ebBody = body(List.of(new Transaction.Input(seed, 0)), List.of(ebOut));
    byte[] ebId = ConwayTx.txId(ebBody);
    byte[] rbOut = txOut(0x23, 3_000_000);
    ConwayBlockBody rb = rankingBlock(List.of(new Transaction.Input(ebId, 0)), List.of(rbOut));
    byte[] rbId = ConwayTx.txId(rb.transactions().get(0).bodyBytes());
    LedgerPoint basePoint = new LedgerPoint(50, new byte[32]);

    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(seed, 0, txOut(0x20, 5_000_000))).iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 2160, null);

      utxo.apply(new LedgerPoint(100, new byte[] {1}), rb, List.of(ebBody));

      assertEquals(0, served(utxo, seed), "the seed is spent by the closure");
      assertEquals(0, served(utxo, ebId), "the closure output is spent by the ranking block");
      assertEquals(1, served(utxo, rbId), "the ranking block's output is live");

      utxo.rollbackTo(basePoint);

      assertEquals(1, served(utxo, seed), "rollback restores the parent's seed");
      assertEquals(0, served(utxo, ebId), "rollback leaves the closure output absent");
      assertEquals(0, served(utxo, rbId), "rollback removes the ranking block's output");
    }
  }

  // (-) the collateral recorder walks the same order: a ranking-block tx forfeiting a closure
  // output as collateral resolves it from the closure (it is in no parent UTxO).
  @Test
  void aRankingBlockCollateralCreatedByTheClosureResolves() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    try {
      byte[] addr = DijkstraSubTxWire.enterpriseAddress();
      byte[] closureBody =
          DijkstraSubTxWire.body(
              Map.of(
                  0, DijkstraSubTxWire.inputSet(DijkstraSubTxWire.filled(32, 0x31), 0),
                  1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(addr, 6_000_000L)),
                  2, uint(0)));
      byte[] closureEntry =
          TxEnvelope.blockInclusion(
              closureBody, DijkstraSubTxWire.emptyWitnessSet(), null, /* valid */ true);
      byte[] forfeitingBody =
          DijkstraSubTxWire.body(
              Map.of(
                  0, DijkstraSubTxWire.inputSet(DijkstraSubTxWire.filled(32, 0x7F), 0),
                  1, DijkstraSubTxWire.outputs(),
                  2, uint(0),
                  13, DijkstraSubTxWire.inputSet(ConwayTx.txId(closureBody), 0)));
      ConwayBlockBody.BlockTransaction invalidRbTx =
          ConwayBlockBody.decodeBlockTransaction(
              TxEnvelope.blockInclusion(
                  forfeitingBody, DijkstraSubTxWire.emptyWitnessSet(), null, /* valid */ false),
              TxLevelProjection.active());
      CollateralFeeRecorder.CoinLookup noParentUtxo = input -> OptionalLong.empty();

      CollateralFeeRecorder.Balances balances =
          CollateralFeeRecorder.balances(
              new ConwayBlockBody(List.of(invalidRbTx)),
              List.of(closureEntry),
              TxLevelProjection.active(),
              noParentUtxo);

      assertEquals(List.of(), balances.unresolved(), "the collateral is the closure's output");
      assertEquals(1, balances.fees().size());
      assertArrayEquals(ConwayTx.txId(forfeitingBody), balances.fees().get(0).txId());
      assertEquals(6_000_000L, balances.fees().get(0).coin());
    } finally {
      LeiosPrototype.resetForTesting();
    }
  }

  // (+) the reverse dependency: a closure entry spending an output this ranking block creates.
  // Upstream resolves the closure against the PARENT, which does not hold the ranking block's
  // outputs, so no chain upstream accepts carries it; folded closure-first the spend is of a key
  // the parent lacks, and the ranking block's output it did not see stays Present.
  @Test
  void aClosureEntryNeverSeesTheRankingBlocksOutputs() {
    byte[] rbOut = txOut(0x41, 2_000_000);
    ConwayBlockBody rb = rankingBlock(List.of(new Transaction.Input(id(0x40), 0)), List.of(rbOut));
    byte[] rbId = ConwayTx.txId(rb.transactions().get(0).bodyBytes());
    byte[] ebBody = body(List.of(new Transaction.Input(rbId, 0)), List.of());

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(rb, List.of(ebBody));

    assertPresent(rbOut, diff.get(new UtxoKey(rbId, 0)), "folded after the closure");
  }

  // (+) a ranking block and a closure that touch disjoint keys: the union, every key as before.
  @Test
  void independentClosureAndRankingBlockTransactionsBothApply() {
    byte[] ebIn = id(0x51);
    byte[] rbIn = id(0x52);
    byte[] ebOut = txOut(0x53, 1_000_000);
    byte[] rbOut = txOut(0x54, 1_500_000);
    byte[] ebBody = body(List.of(new Transaction.Input(ebIn, 0)), List.of(ebOut));
    ConwayBlockBody rb = rankingBlock(List.of(new Transaction.Input(rbIn, 0)), List.of(rbOut));
    byte[] rbId = ConwayTx.txId(rb.transactions().get(0).bodyBytes());

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(rb, List.of(ebBody));

    assertEquals(4, diff.size());
    assertSame(UtxoLookup.TOMBSTONE, diff.get(new UtxoKey(ebIn, 0)));
    assertSame(UtxoLookup.TOMBSTONE, diff.get(new UtxoKey(rbIn, 0)));
    assertPresent(ebOut, diff.get(new UtxoKey(ConwayTx.txId(ebBody), 0)), "closure output");
    assertPresent(rbOut, diff.get(new UtxoKey(rbId, 0)), "ranking-block output");
  }

  // ------------------------------------------------------------------ fixtures

  private static byte[] id(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) 0x16;
    id[31] = (byte) seed;
    return id;
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  /** A Conway ada-only TxOut {@code {0: address, 1: coin}}. */
  private static byte[] txOut(int fill, long coin) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    java.util.Arrays.fill(addr, 1, 29, (byte) fill);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A bare tx body {@code {0: [inputs], 1: [outputs], 2: 0}} (raw outputs verbatim). */
  private static byte[] body(List<Transaction.Input> inputs, List<byte[]> outputs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(inputs.size());
    for (Transaction.Input in : inputs) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    w.writeUInt(1).writeArrayHeader(outputs.size());
    for (byte[] o : outputs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0);
    return w.toByteArray();
  }

  /** A ranking block of one valid transaction spending {@code inputs}, creating {@code outputs}. */
  private static ConwayBlockBody rankingBlock(
      List<Transaction.Input> inputs, List<byte[]> outputs) {
    Transaction tx = new Transaction(new byte[0], inputs, List.of(), 0);
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, body(inputs, outputs), null, null, null, true)));
  }

  private static void assertPresent(byte[] expected, UtxoLookup actual, String msg) {
    UtxoLookup.Present present = assertInstanceOf(UtxoLookup.Present.class, actual, msg);
    assertArrayEquals(expected, present.value(), msg);
  }

  /** How many outputs the live view serves for {@code (txId, 0)} (0 or 1). */
  private static int served(SnapshotUtxoLsm utxo, byte[] txId) {
    byte[] query =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(0)
            .toByteArray();
    CborReader r = new CborReader(MemorySegment.ofArray(utxo.byTxIn(query)));
    long n = r.readMapHeader();
    assertTrue(n >= 0, "a definite map for a one-key query");
    return (int) n;
  }
}
