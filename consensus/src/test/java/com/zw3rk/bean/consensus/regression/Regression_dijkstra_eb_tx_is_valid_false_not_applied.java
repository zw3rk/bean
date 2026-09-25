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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>P2b — the Dijkstra decode contract for an Endorser-Block closure entry</b> ({@code
 * lode/plan/leios-fork-recovery.md}; evidence {@code lode/research/leios/eb-park-cascade.md}
 * §"Three further confirmed holes", hole 1).
 *
 * <p>Gate B decoded a closure entry with {@code DijkstraTx.decodeTransaction}, which rejects the
 * 4-element form when {@code is_valid == false}; the UTxO fold decoded it with {@code
 * ConwayTx.decodeTransaction}, which <em>honours</em> the flag and applies the Babbage
 * collateral-spend + collateral-return path. So such a payload was <b>applied by the fold and
 * skipped by the gate</b> — a live false-reject source, and a state divergence in the fold.
 *
 * <p>The vendored Dijkstra CDDL settles it ({@code
 * ledger-dijkstra/src/test/resources/golden/dijkstra.cddl}, provenance pinned in {@code
 * PinnedCddl}):
 *
 * <pre>{@code
 * transaction = [transaction_body, transaction_witness_set, auxiliary_data/ nil]
 * transaction_mempool =
 *   transaction
 *   / [transaction_body, transaction_witness_set, true, auxiliary_data/ nil]
 * }</pre>
 *
 * <p>Only the literal {@code true} is admissible; {@code false} appears in no Dijkstra rule, and
 * phase-2 invalidity moved to a block-level {@code invalid_transactions} index set. So an EB closure
 * entry carrying {@code is_valid = false} is <b>not a Dijkstra transaction at all</b> and must be
 * skipped exactly like any other unparseable payload (#172-B) — never applied through Conway's
 * collateral rule.
 */
final class Regression_dijkstra_eb_tx_is_valid_false_not_applied {

  private static byte[] txId(int seed) {
    byte[] b = new byte[32];
    java.util.Arrays.fill(b, (byte) seed);
    return b;
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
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

  /** A body with regular inputs/outputs, a zero fee, collateral inputs and a collateral return. */
  private static byte[] collateralBody(
      Transaction.Input regularInput,
      byte[] regularOutput,
      Transaction.Input collateralInput,
      byte[] collateralReturn) {
    CborWriter w = new CborWriter().writeMapHeader(5);
    w.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(regularInput.txId())
        .writeUInt(regularInput.index());
    w.writeUInt(1).writeArrayHeader(1).writeEncoded(regularOutput);
    w.writeUInt(2).writeUInt(0); // fee (D-BODYREQ: a required key)
    w.writeUInt(13)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(collateralInput.txId())
        .writeUInt(collateralInput.index());
    w.writeUInt(16).writeEncoded(collateralReturn);
    return w.toByteArray();
  }

  /** The 4-element standalone wire form with an explicit {@code is_valid} flag. */
  private static byte[] standaloneTx(byte[] rawBody, boolean isValid) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeMapHeader(0)
        .writeBool(isValid)
        .writeNull()
        .toByteArray();
  }

  private static UtxoKey key(byte[] id, long ix) {
    return new UtxoKey(id, ix);
  }

  @Test
  void anEbClosureEntryWithIsValidFalseIsSkippedNotCollateralApplied() {
    Transaction.Input regular = new Transaction.Input(txId(0x41), 0);
    Transaction.Input collateral = new Transaction.Input(txId(0x42), 3);
    byte[] out = conwayTxOut(enterpriseAddr(0x43), 5_000_000);
    byte[] ret = conwayTxOut(enterpriseAddr(0x44), 1_000_000);
    byte[] rawBody = collateralBody(regular, out, collateral, ret);
    byte[] ebTx = standaloneTx(rawBody, false);

    Map<UtxoKey, UtxoLookup> diff =
        UtxoBlockDiff.of(new ConwayBlockBody(List.of()), List.of(ebTx));

    assertTrue(
        diff.isEmpty(),
        "is_valid=false is not an admissible Dijkstra transaction — the EB fold must skip it"
            + " entirely, not spend its collateral and create a collateral return");
    assertEquals(null, diff.get(key(collateral.txId(), collateral.index())));
    assertEquals(null, diff.get(key(ConwayTx.txId(rawBody), 1)));
  }

  @Test
  void theSameEntryWithIsValidTrueStillApplies() {
    // (+) the admissible 4-element transaction_mempool form: is_valid == true. It applies exactly
    // like the 3-element form — inputs tombstoned, outputs created.
    Transaction.Input regular = new Transaction.Input(txId(0x51), 0);
    Transaction.Input collateral = new Transaction.Input(txId(0x52), 3);
    byte[] out = conwayTxOut(enterpriseAddr(0x53), 5_000_000);
    byte[] ret = conwayTxOut(enterpriseAddr(0x54), 1_000_000);
    byte[] rawBody = collateralBody(regular, out, collateral, ret);
    byte[] ebTx = standaloneTx(rawBody, true);

    Map<UtxoKey, UtxoLookup> diff =
        UtxoBlockDiff.of(new ConwayBlockBody(List.of()), List.of(ebTx));

    assertEquals(2, diff.size(), "the regular spend + the regular create");
    assertSame(UtxoLookup.TOMBSTONE, diff.get(key(regular.txId(), regular.index())));
    assertTrue(diff.get(key(ConwayTx.txId(rawBody), 0)) instanceof UtxoLookup.Present);
    assertEquals(
        null,
        diff.get(key(collateral.txId(), collateral.index())),
        "a valid transaction never consumes its collateral");
  }
}
