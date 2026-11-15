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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression: the SUBLEDGERS ordering semantics are CONFIRMED <b>FORBIDDEN</b> for intra-parent
 * output chaining (M9.2 P1, plan §5.2). A later {@code sub_transaction} must NOT be able to spend
 * an earlier sibling sub-tx's freshly-produced output within the same parent.
 *
 * <p><b>Why this regression exists.</b> The reference {@code Rules/SubLedgers.hs} applies the
 * sub-transactions as a sequential {@code foldM} (lines 128-135) that threads a working {@code
 * LedgerState}. A future maintainer, reading only the fold, might "align" bean to a permissive
 * sequential working-view fold and thereby start accepting intra-parent chaining — a silent
 * over-acceptance. It is forbidden because {@code Rules/SubUtxo.hs}:252 checks every input against
 * the constant pre-fold {@code originalUtxo} (not the working state); a sibling's newly-created
 * output is never in {@code originalUtxo}, so the reference rejects it as {@code SubBadInputsUTxO}.
 * bean resolves every level against the same read-only original view, reproducing that rejection.
 * This test fails closed the moment bean starts accepting a chained sub-tx input, guarding the
 * confirmed semantics against an accidental loosening.
 */
final class Regression_dijkstra_subledger_ordering {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  @Test
  void chainedSubTransactionInputStaysRejected() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] parentIn = filled(32, 0xA1);
    byte[] subInA = filled(32, 0xB2);

    byte[] subABody = subTransactionBody(subInA, 500_000);
    byte[] subAId = Blake2b.hash256(subABody); // keys A's produced outputs
    byte[] subA = tx3(subABody, vkeyWitnessSet(vkey, subAId));

    // B spends (subAId, 0) — A's freshly-produced output, deliberately absent from the view.
    byte[] subBBody = subTransactionBody(subAId, 500_000);
    byte[] subB = tx3(subBBody, vkeyWitnessSet(vkey, Blake2b.hash256(subBBody)));

    byte[] rawBody = bodyWithTwoSubTransactions(parentIn, 800_000, 200_000, subA, subB);
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(parentIn, 0), new UtxoEntry(1_000_000, payCred, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subInA, 0), new UtxoEntry(500_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)));
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(
        e.getMessage().contains("input not found in UTxO"),
        "intra-parent sub-tx output chaining must stay a BadInputsUTxO rejection, was: "
            + e.getMessage());
  }

  // ---- minimal self-contained wire builders (regression tests avoid cross-test helpers) ---------

  private static byte[] subTransactionBody(byte[] inputTxId, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(ADDRESS)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] bodyWithTwoSubTransactions(
      byte[] inputTxId, long coin, long fee, byte[] subA, byte[] subB) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(ADDRESS)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .writeUInt(23)
        .writeTag(258)
        .writeArrayHeader(2)
        .writeEncoded(subA)
        .writeEncoded(subB)
        .toByteArray();
  }

  private static byte[] tx3(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
