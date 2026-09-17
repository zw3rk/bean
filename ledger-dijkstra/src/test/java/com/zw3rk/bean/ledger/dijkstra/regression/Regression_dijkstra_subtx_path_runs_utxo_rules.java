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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * A-HIGH-11 — the Dijkstra <b>sub-transaction</b> path must still run the per-level UTXO admission
 * rules, for the parent as well as for every sub-transaction.
 *
 * <p>{@code validateWithSubTransactions} ran only {@code requireFeeAndSize} (parent) + {@code
 * requireInputsAndWitnesses} (per level) + the cross-level double-spend + aggregate conservation.
 * It never reached Conway's {@code applyTransaction}, and Conway's own {@code
 * requireInputsAndWitnesses} javadoc is explicit that it runs "without value conservation, the
 * size/min-UTxO/network admission rules". So min-UTxO, {@code maxValueSize} and the output / body
 * network-id checks ran for <b>no level, including the parent</b>: a parent transaction with one
 * below-min-UTxO (or wrong-network) output was ACCEPTED as soon as it carried a {@code
 * sub_transactions} key, while the very same parent WITHOUT that key was rejected. Attaching a
 * throwaway sub-transaction was a rule-set bypass.
 *
 * <p>The rule sets are the reference ones at {@code PinnedCddl#COMMIT}: {@code
 * Dijkstra/Rules/Utxo.hs} {@code dijkstraUtxoTransition} for the top level (min-UTxO, outputTooBig,
 * wrongNetwork, wrongNetworkInTxBody, exUnits, tooManyCollateralInputs, …) and {@code
 * Dijkstra/Rules/SubUtxo.hs} {@code dijkstraSubUtxoTransition} for each sub level (the same output
 * rules, and deliberately <em>no</em> fee/size, ex-unit or collateral rule — those are the
 * parent's).
 *
 * <p><b>Teeth:</b> drop the {@code requireLevelAdmissionRules} calls from {@code
 * validateWithSubTransactions} and every negative below stops failing.
 */
final class Regression_dijkstra_subtx_path_runs_utxo_rules {

  private static final byte[] SEED = filled(32, 0x42);

  /** A network-0 (testnet) payment address. */
  private static final byte[] ADDRESS = address(0);

  /** min-fee/max-size off, {@code coinsPerUtxoByte = 5000} so min-UTxO is ~1 ADA per output. */
  private static final ProtocolParams PP = new ProtocolParams(0, 0, 0, 0, 0, 5_000);

  private static final long TESTNET = 0;

  // ---- (-) a below-min-UTxO PARENT output is rejected even with a sub-tx ------

  @Test
  void belowMinUtxoParentOutputIsRejectedWithSubTransaction() {
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    // The sub-tx output is comfortably above min-UTxO, so the parent's 500_000 output is the sole
    // offender. Aggregate conserves: 500_000 + 2_000_000 in == 500_000 + 2_000_000 out + 0 fee.
    byte[] sub = subTransaction(subBody(subIn, ADDRESS, 2_000_000));
    byte[] rawBody = parentBody(parentIn, ADDRESS, 500_000, 0, List.of(sub));
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), Blake2b.hash256(rawBody)));

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                validator(parentIn, 500_000, subIn, 2_000_000)
                    .validate(DijkstraTx.decodeTransaction(tx)),
            "a below-min-UTxO parent output must not become admissible by attaching a sub-tx");
    assertTrue(
        e.getMessage().contains("below min-UTxO"),
        "expected the Babbage min-UTxO rejection, was: " + e.getMessage());
  }

  @Test
  void theSameParentWithoutASubTransactionIsAlsoRejected() {
    // The control that makes the asymmetry visible: identical parent, no key 23 — the single-level
    // Conway path always rejected this. Both shapes must now agree.
    byte[] parentIn = filled(32, 0xA1);
    byte[] rawBody = parentBody(parentIn, ADDRESS, 500_000, 0, List.of());
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), Blake2b.hash256(rawBody)));

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator(parentIn, 500_000, null, 0).validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(
        e.getMessage().contains("below min-UTxO"),
        "expected the Babbage min-UTxO rejection, was: " + e.getMessage());
  }

  // ---- (-) a wrong-network PARENT output is rejected even with a sub-tx -------

  @Test
  void wrongNetworkParentOutputIsRejectedWithSubTransaction() {
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);
    byte[] mainnetAddress = address(1); // network 1 while the validator expects 0

    byte[] sub = subTransaction(subBody(subIn, ADDRESS, 2_000_000));
    byte[] rawBody = parentBody(parentIn, mainnetAddress, 2_000_000, 0, List.of(sub));
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), Blake2b.hash256(rawBody)));

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                validator(parentIn, 2_000_000, subIn, 2_000_000)
                    .validate(DijkstraTx.decodeTransaction(tx)),
            "a wrong-network parent output must not become admissible by attaching a sub-tx");
    assertTrue(
        e.getMessage().contains("wrong network"),
        "expected the WrongNetwork rejection, was: " + e.getMessage());
  }

  // ---- (-) a below-min-UTxO SUB-TRANSACTION output is rejected too -----------

  @Test
  void belowMinUtxoSubTransactionOutputIsRejected() {
    // SubUtxo.hs runs Babbage.validateOutputTooSmallUTxO on every sub level's outputs too.
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    byte[] sub = subTransaction(subBody(subIn, ADDRESS, 500_000));
    byte[] rawBody = parentBody(parentIn, ADDRESS, 2_000_000, 0, List.of(sub));
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), Blake2b.hash256(rawBody)));

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                validator(parentIn, 2_000_000, subIn, 500_000)
                    .validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(
        e.getMessage().contains("below min-UTxO"),
        "expected the Babbage min-UTxO rejection at the sub level, was: " + e.getMessage());
  }

  // ---- (+) a valid parent + sub-transaction still passes ---------------------

  @Test
  void validParentAndSubTransactionStillPass() {
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    byte[] sub = subTransaction(subBody(subIn, ADDRESS, 2_000_000));
    byte[] rawBody = parentBody(parentIn, ADDRESS, 2_000_000, 0, List.of(sub));
    byte[] tx = tx3(rawBody, vkeyWitnessSet(vkey(), Blake2b.hash256(rawBody)));

    assertDoesNotThrow(
        () ->
            validator(parentIn, 2_000_000, subIn, 2_000_000)
                .validate(DijkstraTx.decodeTransaction(tx)),
        "the added rule set must not cost a well-formed hierarchy (no false-reject)");
  }

  // ---- fixtures --------------------------------------------------------------

  /** A validator with pparams (min-UTxO live) and network 0 (the output-network check live). */
  private static DijkstraLedgerValidator validator(
      byte[] parentIn, long parentCoin, byte[] subIn, long subCoin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(parentIn, 0), new UtxoEntry(parentCoin, payCred(), MultiAsset.EMPTY));
    if (subIn != null) {
      utxo.put(
          new Transaction.Input(subIn, 0), new UtxoEntry(subCoin, payCred(), MultiAsset.EMPTY));
    }
    return new DijkstraLedgerValidator(
        input -> Optional.ofNullable(utxo.get(input)), PP, (int) TESTNET);
  }

  /** A parent body {0: inputs, 1: outputs, 2: fee[, 23: sub_transactions]}. */
  private static byte[] parentBody(
      byte[] input, byte[] outputAddress, long coin, long fee, List<byte[]> subTxs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(subTxs.isEmpty() ? 3 : 4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(outputAddress, coin))
            .writeUInt(2)
            .writeUInt(fee);
    if (!subTxs.isEmpty()) {
      w.writeUInt(23).writeTag(258).writeArrayHeader(subTxs.size());
      for (byte[] subTx : subTxs) {
        w.writeEncoded(subTx);
      }
    }
    return w.toByteArray();
  }

  /** {@code sub_transaction_body} {0: inputs, 1: outputs} — a sub-tx carries no fee. */
  private static byte[] subBody(byte[] input, byte[] outputAddress, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(outputAddress, coin))
        .toByteArray();
  }

  private static byte[] subTransaction(byte[] subBody) {
    return tx3(subBody, vkeyWitnessSet(vkey(), Blake2b.hash256(subBody)));
  }

  private static byte[] txOut(byte[] outputAddress, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(outputAddress)
        .writeUInt(1)
        .writeUInt(coin)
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

  private static byte[] vkey() {
    return Ed25519.derivePublicKey(SEED);
  }

  private static Credential payCred() {
    return Credential.keyHash(Blake2b.hash224(vkey()));
  }

  /** A 29-byte CIP-19 enterprise payment address on the given network. */
  private static byte[] address(int networkId) {
    byte[] a = filled(29, 0x61);
    a[0] = (byte) (0x60 | (networkId & 0x0F));
    return a;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
