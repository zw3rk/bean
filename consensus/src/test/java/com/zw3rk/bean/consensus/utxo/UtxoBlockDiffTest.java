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

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link UtxoBlockDiff} is the pure block→forward-diff fold (ADR-0023 L2.3 A1): a Conway block
 * becomes the {@code Map<UtxoKey, UtxoLookup>} that {@code LedgerHandle.apply} consumes — every
 * created output a {@link UtxoLookup.Present} of its raw Conway bytes, every spent input a {@link
 * UtxoLookup.Tombstone}, folded in tx order (newest-wins) so the map is the block's net effect. It
 * honours the Conway {@code is_valid} flag exactly as {@link SnapshotUtxoLsm#apply} does: a valid
 * tx spends its inputs and creates its outputs, an invalid one consumes only its collateral inputs
 * and (if present) produces the collateral-return output at index {@code |outputs|}.
 */
class UtxoBlockDiffTest {

  // --------------------------------------------------------------- fixtures

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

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

  /** A tx body {@code { 0: [inputs], 1: [outputs], 2: 0 }} (raw output bytes verbatim). */
  private static byte[] body(List<Transaction.Input> inputs, List<byte[]> outputs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(inputs.size());
    for (Transaction.Input in : inputs) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    w.writeUInt(1).writeArrayHeader(outputs.size());
    for (byte[] o : outputs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0); // fee (D-BODYREQ: a required key)
    return w.toByteArray();
  }

  /**
   * A tx body with collateral inputs (key 13) and an optional collateral-return output (key 16) —
   * the shape an invalid (phase-2-failed) transaction is processed by.
   */
  private static byte[] collateralBody(
      List<Transaction.Input> regularInputs,
      List<byte[]> regularOutputs,
      List<Transaction.Input> collateralInputs,
      byte[] collateralReturn) {
    int entries = 3 + 1 + (collateralReturn != null ? 1 : 0);
    CborWriter w = new CborWriter().writeMapHeader(entries);
    w.writeUInt(0).writeArrayHeader(regularInputs.size());
    for (Transaction.Input in : regularInputs) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    w.writeUInt(1).writeArrayHeader(regularOutputs.size());
    for (byte[] o : regularOutputs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0); // fee (D-BODYREQ: a required key)
    w.writeUInt(13).writeArrayHeader(collateralInputs.size());
    for (Transaction.Input in : collateralInputs) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    if (collateralReturn != null) {
      w.writeUInt(16).writeEncoded(collateralReturn);
    }
    return w.toByteArray();
  }

  private static ConwayBlockBody.BlockTransaction validTx(
      List<Transaction.Input> inputs, List<byte[]> rawOutputs) {
    // The synthetic Transaction needs only its inputs (valid path consumes bt.tx().inputs()); the
    // outputs are read from the raw body bytes via ConwayTx.rawOutputs.
    Transaction tx = new Transaction(new byte[0], inputs, List.of(), 0);
    return new ConwayBlockBody.BlockTransaction(
        tx, body(inputs, rawOutputs), null, null, null, true);
  }

  private static ConwayBlockBody block(ConwayBlockBody.BlockTransaction... txs) {
    return new ConwayBlockBody(List.of(txs));
  }

  private static byte[] bodyTxId(ConwayBlockBody.BlockTransaction bt) {
    return ConwayTx.txId(bt.bodyBytes());
  }

  private static UtxoKey key(byte[] txId, long ix) {
    return new UtxoKey(txId, ix);
  }

  // ------------------------------------------------------------- positive

  @Test
  void createdOutputsBecomePresentWithExactRawBytes() {
    byte[] outA = conwayTxOut(enterpriseAddr(0xA1), 1_000_000);
    byte[] outB = conwayTxOut(enterpriseAddr(0xB2), 2_000_000);
    byte[] outC = conwayTxOut(enterpriseAddr(0xC3), 3_000_000);
    ConwayBlockBody.BlockTransaction bt = validTx(List.of(), List.of(outA, outB, outC));
    byte[] id = bodyTxId(bt);

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(block(bt));

    assertEquals(3, diff.size(), "three created outputs");
    assertPresentEquals(outA, diff.get(key(id, 0)));
    assertPresentEquals(outB, diff.get(key(id, 1)));
    assertPresentEquals(outC, diff.get(key(id, 2)));
  }

  @Test
  void spentInputsBecomeTombstones() {
    Transaction.Input s0 = new Transaction.Input(txId(0x10), 0);
    Transaction.Input s1 = new Transaction.Input(txId(0x11), 1);
    Transaction.Input s2 = new Transaction.Input(txId(0x12), 7);
    ConwayBlockBody.BlockTransaction bt = validTx(List.of(s0, s1, s2), List.of());

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(block(bt));

    assertEquals(3, diff.size(), "three spent inputs");
    assertSame(UtxoLookup.TOMBSTONE, diff.get(key(s0.txId(), s0.index())));
    assertSame(UtxoLookup.TOMBSTONE, diff.get(key(s1.txId(), s1.index())));
    assertSame(UtxoLookup.TOMBSTONE, diff.get(key(s2.txId(), s2.index())));
  }

  @Test
  void multipleTxsFoldIntoOneNetDiff() {
    // tx1 spends X, creates one output; tx2 spends Y, creates one output. Independent keys.
    Transaction.Input x = new Transaction.Input(txId(0x20), 0);
    Transaction.Input y = new Transaction.Input(txId(0x21), 0);
    byte[] out1 = conwayTxOut(enterpriseAddr(0x31), 11);
    byte[] out2 = conwayTxOut(enterpriseAddr(0x32), 22);
    ConwayBlockBody.BlockTransaction tx1 = validTx(List.of(x), List.of(out1));
    ConwayBlockBody.BlockTransaction tx2 = validTx(List.of(y), List.of(out2));

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(block(tx1, tx2));

    assertEquals(4, diff.size(), "2 tombstones + 2 creates");
    assertSame(UtxoLookup.TOMBSTONE, diff.get(key(x.txId(), x.index())));
    assertSame(UtxoLookup.TOMBSTONE, diff.get(key(y.txId(), y.index())));
    assertPresentEquals(out1, diff.get(key(bodyTxId(tx1), 0)));
    assertPresentEquals(out2, diff.get(key(bodyTxId(tx2), 0)));
  }

  // -------------------------------------------- Leios Endorser Block txs (#129)

  @Test
  void endorserBlockTxSpendsInputsAndCreatesOutputs() {
    // A ranking block with no txs of its own, plus an Endorser Block whose one tx spends an input
    // and creates an output — the shape of the magic-164 spend that lives ONLY in the EB (#129).
    Transaction.Input spent = new Transaction.Input(txId(0x71), 0);
    byte[] out = conwayTxOut(enterpriseAddr(0x72), 9_800_000_000L);
    byte[] ebTxBody = body(List.of(spent), List.of(out));
    byte[] ebTxId = ConwayTx.txId(ebTxBody);

    Map<UtxoKey, UtxoLookup> diff =
        UtxoBlockDiff.of(new ConwayBlockBody(List.of()), List.of(ebTxBody));

    assertEquals(2, diff.size(), "1 EB-tx spend + 1 EB-tx create");
    assertSame(
        UtxoLookup.TOMBSTONE,
        diff.get(key(spent.txId(), spent.index())),
        "the EB transaction's input is tombstoned — no more double-spend");
    assertPresentEquals(out, diff.get(key(ebTxId, 0)), "the EB transaction's output is created");
  }

  @Test
  void rankingAndEndorserFoldTogetherClosureFirst() {
    // G16: the closure folds onto the parent BEFORE the RB (ouroboros-consensus 840e789b
    // Forker.hs:676-687). An EB tx creates (ebId,0); the RB then spends it. Net: a Tombstone.
    byte[] ebOut = conwayTxOut(enterpriseAddr(0x80), 5_000_000);
    byte[] ebTxBody = body(List.of(new Transaction.Input(txId(0x81), 0)), List.of(ebOut));
    byte[] ebId = ConwayTx.txId(ebTxBody);
    ConwayBlockBody.BlockTransaction rbTx =
        validTx(List.of(new Transaction.Input(ebId, 0)), List.of());

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(block(rbTx), List.of(ebTxBody));

    assertEquals(2, diff.size(), "the closure's parent spend + the EB output, net-spent");
    assertSame(
        UtxoLookup.TOMBSTONE,
        diff.get(key(ebId, 0)),
        "an RB tx spending an EB-closure output nets to a Tombstone (closure first, then the RB)");
  }

  @Test
  void emptyEndorserListIsIdenticalToRankingBlockOnly() {
    Transaction.Input x = new Transaction.Input(txId(0x90), 0);
    byte[] out = conwayTxOut(enterpriseAddr(0x91), 7);
    ConwayBlockBody.BlockTransaction rbTx = validTx(List.of(x), List.of(out));

    Map<UtxoKey, UtxoLookup> rbOnly = UtxoBlockDiff.of(block(rbTx));
    Map<UtxoKey, UtxoLookup> rbEmptyEb = UtxoBlockDiff.of(block(rbTx), List.of());

    assertEquals(rbOnly.keySet(), rbEmptyEb.keySet(), "empty EB list ⇒ same diff as RB-only");
    assertEquals(rbOnly.size(), rbEmptyEb.size(), "empty EB list changes nothing");
  }

  // ------------------------------------------------------------- edge / negative

  @Test
  void emptyBlockIsAnEmptyDiff() {
    assertTrue(UtxoBlockDiff.of(new ConwayBlockBody(List.of())).isEmpty(), "no txs → no diff");
  }

  @Test
  void intraBlockCreateThenSpendNetsToTombstone() {
    // tx1 creates output (id1,0); tx2 spends (id1,0). Net: the key ends as a Tombstone (spent).
    byte[] out = conwayTxOut(enterpriseAddr(0x40), 5);
    ConwayBlockBody.BlockTransaction tx1 = validTx(List.of(), List.of(out));
    byte[] id1 = bodyTxId(tx1);
    ConwayBlockBody.BlockTransaction tx2 =
        validTx(List.of(new Transaction.Input(id1, 0)), List.of());

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(block(tx1, tx2));

    assertEquals(1, diff.size(), "the one key, net-spent");
    assertSame(
        UtxoLookup.TOMBSTONE, diff.get(key(id1, 0)), "create-then-spend in-block nets to spent");
  }

  @Test
  void invalidTxConsumesOnlyCollateralAndCollateralReturn() {
    // An invalid (phase-2-failed) tx: its regular inputs/outputs are ignored; only its collateral
    // inputs are spent and the collateral-return output is created at index |regular outputs|.
    Transaction.Input regularIn = new Transaction.Input(txId(0x50), 0);
    Transaction.Input collIn = new Transaction.Input(txId(0x51), 3);
    byte[] regularOut = conwayTxOut(enterpriseAddr(0x52), 99); // must NOT be created
    byte[] collReturn = conwayTxOut(enterpriseAddr(0x53), 7);

    byte[] bodyBytes =
        collateralBody(List.of(regularIn), List.of(regularOut), List.of(collIn), collReturn);
    // The synthetic Transaction must report its outputs (size 1) — that drives the return index —
    // and its collateral (the inputs + a return so isEmpty() is false).
    Transaction.Output dummyOut =
        new Transaction.Output(enterpriseAddr(0x52), null, 0, 0, null, null, null, 0);
    Transaction.Collateral collateral = new Transaction.Collateral(List.of(collIn), dummyOut, 7);
    Transaction tx =
        new Transaction(
            new byte[0],
            List.of(regularIn),
            List.of(dummyOut),
            0,
            0,
            0,
            Certificates.NONE,
            collateral);
    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(tx, bodyBytes, null, null, null, false);
    byte[] id = ConwayTx.txId(bodyBytes);

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(block(bt));

    assertEquals(2, diff.size(), "1 collateral spend + 1 collateral return");
    assertSame(
        UtxoLookup.TOMBSTONE,
        diff.get(key(collIn.txId(), collIn.index())),
        "collateral input spent");
    assertPresentEquals(
        collReturn, diff.get(key(id, 1)), "collateral return at index |outputs| (=1)");
    assertNull(diff.get(key(regularIn.txId(), regularIn.index())), "regular input NOT spent");
    assertNull(diff.get(key(id, 0)), "regular output NOT created");
  }

  @Test
  void invalidTxWithoutCollateralIsANoOp() {
    // valid=false and no collateral → nothing consumed, nothing created (the !col.isEmpty() guard).
    byte[] regularOut = conwayTxOut(enterpriseAddr(0x60), 1);
    Transaction tx = new Transaction(new byte[0], List.of(), List.of(), 0);
    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(
            tx, body(List.of(), List.of(regularOut)), null, null, null, false);

    assertTrue(UtxoBlockDiff.of(block(bt)).isEmpty(), "invalid tx without collateral → empty diff");
  }

  // ------------------------------------------------------------- helpers

  private static void assertPresentEquals(byte[] expected, UtxoLookup actual) {
    assertPresentEquals(expected, actual, "present value");
  }

  private static void assertPresentEquals(byte[] expected, UtxoLookup actual, String msg) {
    assertInstanceOf(UtxoLookup.Present.class, actual, msg + " — should be Present");
    assertArrayEquals(expected, ((UtxoLookup.Present) actual).value(), msg + " — raw bytes match");
  }
}
