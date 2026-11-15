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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (issue #120), belt-and-suspenders: the tx bean's mempool stores after reshaping a
 * Conway 4-element submission on a Dijkstra chain must pass bean's <em>own</em> {@link
 * DijkstraLedgerValidator} — the same validator the root-cause tool used to prove a 4-element tx is
 * rejected outright and the 3-element form is accepted.
 *
 * <p>This ties the reshape end to end: (1) a Conway 4-element {@code [body, wits, is_valid=true,
 * aux]} decodes through {@link DijkstraTx#decodeTransaction} — bean #123 accepts the 4-element
 * {@code is_valid == true} mempool form (it is in {@code transaction_mempool}) and passes it
 * phase-1 directly; (2) {@code Mempool.Tx.standaloneCborDijkstra()} additionally re-wraps it to the
 * native 3-element diffusion shape; (3) that reshaped tx <em>also</em> decodes AND passes full
 * phase-1 {@link DijkstraLedgerValidator#validate} (UTXO + UTXOW + value conservation), because the
 * body — hence the txid and the vkey witness over it — is untouched. So a cert / pool-registration
 * tx built by the vendored Conway cli, submitted over N2C and reshaped, is exactly the tx a
 * Dijkstra producer will forge and adopt.
 */
final class Regression_120_reshaped_conway_tx_passes_dijkstra_validator {

  private static final byte[] SEED = filled(32, 0x42);

  @Test
  void reshapedFourElementConwayTxPassesDijkstraValidator() {
    // A valid, signed, value-conserving tx (1_170_000 in = 1_000_000 out + 170_000 fee), key-locked
    // by the witness's own key hash — the same passing shape as
    // DijkstraLedgerValidatorTest.appliesValidConwayShapedDijkstraTransaction.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] rawBody = conwayShapedBody(inputTxId, 0, address, 1_000_000, 170_000);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] rawWits = vkeyWitnessSet(vkey, bodyId);

    // What a Conway cardano-cli submits over N2C: the 4-element envelope with is_valid=true.
    byte[] conway4 =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(true)
            .writeNull()
            .toByteArray();

    // (1) bean's Dijkstra decode gate ACCEPTS the 4-element is_valid==true mempool form (bean #123)
    // and the decoded tx passes the full phase-1 validator directly — the body/witnesses are
    // era-shared, so the tx is admissible as-submitted, not only after reshaping.
    DijkstraLedgerValidator preReshapeValidator =
        new DijkstraLedgerValidator(
            viewOf(
                utxoWith(
                    new Transaction.Input(inputTxId, 0),
                    new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY))));
    assertDoesNotThrow(
        () -> preReshapeValidator.validate(DijkstraTx.decodeTransaction(conway4)),
        "the 4-element is_valid==true tx decodes and passes phase-1 (bean #123)");

    // (2) reshape to the native 3-element Dijkstra shape (drop is_valid) for canonical diffusion.
    byte[] reshaped =
        Mempool.Tx.decode(conway4)
            .standaloneCborDijkstra()
            .orElseThrow(() -> new AssertionError("must reshape"));

    // It equals the natively-built 3-element tx byte-for-byte.
    byte[] native3 =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeNull()
            .toByteArray();
    assertArrayEquals(native3, reshaped, "reshaped tx is the native 3-element Dijkstra shape");

    // (3) the reshaped tx passes the FULL Dijkstra phase-1 validator (UTXO + UTXOW + conservation).
    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));
    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(
        () -> validator.validate(DijkstraTx.decodeTransaction(reshaped)),
        "the reshaped tx passes bean's DijkstraLedgerValidator");
  }

  // ---- wire builders (mirrors DijkstraLedgerValidatorTest) ------------------

  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0) // inputs
        .writeTag(258) // set
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2) // post-alonzo output {0: addr, 1: value}
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2) // fee
        .writeUInt(fee)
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

  private static DijkstraLedgerValidator.UtxoView viewOf(Map<Transaction.Input, UtxoEntry> utxo) {
    return input -> Optional.ofNullable(utxo.get(input));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(
      Transaction.Input input, UtxoEntry entry) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, entry);
    return utxo;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
