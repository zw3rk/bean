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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * S6: the collateral return is an output of the transaction for the max-value-size rule.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code babbageUtxoValidation} runs {@code
 * Alonzo.validateOutputTooBigUTxO pp allOutputs} with {@code allOutputs = fmap sizedValue
 * allSizedOutputs} ({@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:399-404}),
 * and {@code allSizedOutputsTxBodyF} is the body's outputs followed by its collateral return
 * ({@code eras/babbage/impl/src/Cardano/Ledger/Babbage/TxBody.hs:241-249}). The test fails an
 * output whose re-serialized value is longer than {@code maxValSize} ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:425-444}) with {@code OutputTooBigUTxO}.
 * It is a UTXO rule: no redeemer gate, and above the is_valid split.
 *
 * <p>bean measured the regular outputs only. The fixture value is {@code [2000000, {policy28:
 * {name: 1}}]}: 44 bytes with a 4-byte name, 43 with a 3-byte one, against {@code maxValSize = 43}.
 */
final class Regression_s6_collateral_return_max_value_size {

  private static final int MAX_VAL_SIZE = 43;
  private static final long FUNDED = 10_000_000L;
  private static final long RETURN_COIN = 2_000_000L;

  private static final byte[] TX_ID = filled(32, 0x5A);
  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final byte[] ADDRESS = address();
  private static final byte[] POLICY = filled(28, 0x77);

  /** One token under {@link #POLICY}: the value encodes to {@code 40 + nameLength} bytes. */
  private static MultiAsset token(int nameLength) {
    return new MultiAsset(Map.of(new AssetId(POLICY, filled(nameLength, 0x41)), BigInteger.ONE));
  }

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) Admission: a return whose value is one byte over the cap, with no redeemer in sight. */
  @Test
  void admissionRefusesACollateralReturnValueOverTheCap() {
    LedgerValidator validator = validator(4);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(tx(4, 44), new WitnessSet(List.of())));
    ConwayApplyTxErr.OutputTooBig failure =
        assertInstanceOf(
            ConwayApplyTxErr.OutputTooBig.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
    assertEquals(1, failure.outputs().size());
    assertEquals(RETURN_COIN, failure.outputs().get(0).coin());
    assertEquals(token(4), failure.outputs().get(0).assets());
    assertTrue(validator.contains(SPENT), "a refused transaction spends nothing");
  }

  /** (−) A followed block: the rule sits above the is_valid split, so both arms refuse. */
  @Test
  void aFollowedTransactionWithACollateralReturnValueOverTheCapIsRefused() {
    for (boolean valid : new boolean[] {true, false}) {
      LedgerValidator validator = validator(4);
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () -> validator.applyBlockTransaction(blockTx(4, 44, valid)),
              "is_valid=" + valid);
      assertInstanceOf(
          ConwayApplyTxErr.OutputTooBig.class,
          refused.structuredError().orElse(null),
          refused.getMessage());
      assertTrue(validator.contains(COLLATERAL), "is_valid=" + valid + ": nothing is consumed");
      assertFalse(
          validator.contains(new Transaction.Input(TX_ID, 1)),
          "is_valid=" + valid + ": the oversized return never enters the UTxO");
    }
  }

  /** (−) The size measured is the decoded return's own value: 44 bytes on the wire. */
  @Test
  void theDecodedReturnValueIsMeasured() {
    Transaction tx = ConwayTx.decodeBody(body(4));
    assertEquals(44, tx.collateral().returnOutput().valueSize());
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator(4).applyTransaction(tx, new WitnessSet(List.of())));
    assertInstanceOf(
        ConwayApplyTxErr.OutputTooBig.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A return whose value is exactly at the cap is accepted on every path. */
  @Test
  void aCollateralReturnValueAtTheCapIsAccepted() {
    LedgerValidator admitting = validator(3);
    assertDoesNotThrow(() -> admitting.applyTransaction(tx(3, 43), new WitnessSet(List.of())));
    assertFalse(admitting.contains(SPENT), "the transaction is admitted");

    LedgerValidator followed = validator(3);
    assertDoesNotThrow(() -> followed.applyBlockTransaction(blockTx(3, 43, true)));
    assertFalse(followed.contains(SPENT), "the chain-valid transaction is applied");

    LedgerValidator invalid = validator(3);
    assertDoesNotThrow(() -> invalid.applyBlockTransaction(blockTx(3, 43, false)));
    assertTrue(invalid.contains(SPENT), "a chain-invalid transaction spends its collateral only");
    assertFalse(invalid.contains(COLLATERAL));
    assertTrue(invalid.contains(new Transaction.Input(TX_ID, 1)), "and its return enters the UTxO");
  }

  /**
   * (+) A value padded over the cap on the wire but within it once re-serialized is accepted: the
   * Haskell node measures {@code serialize v}, not the transmitted bytes.
   */
  @Test
  void aReturnValuePaddedOnTheWireButCanonicallyWithinTheCapIsAccepted() {
    LedgerValidator validator = validator(3);
    assertDoesNotThrow(() -> validator.applyTransaction(tx(3, 60), new WitnessSet(List.of())));
    assertFalse(validator.contains(SPENT));
  }

  /** (+) The decoded return with a 43-byte value is admitted. */
  @Test
  void theDecodedReturnValueAtTheCapIsAccepted() {
    Transaction tx = ConwayTx.decodeBody(body(3));
    assertEquals(43, tx.collateral().returnOutput().valueSize());
    LedgerValidator validator = validator(3);
    assertDoesNotThrow(() -> validator.applyTransaction(tx, new WitnessSet(List.of())));
    assertFalse(validator.contains(SPENT));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /**
   * One spendable input and one collateral input that holds the token the return takes back (the
   * collateral balance of a chain-invalid transaction must be ada-only).
   */
  private static LedgerValidator validator(int nameLength) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, new UtxoEntry(5_000_000L, null, token(nameLength)));
    return new LedgerValidator(
        utxo, new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, MAX_VAL_SIZE, 0, 0, 0));
  }

  /**
   * A balanced transaction whose collateral return holds one token with a name of {@code
   * nameLength} bytes; {@code wireValueSize} is the size its value had on the wire.
   */
  private static Transaction tx(int nameLength, int wireValueSize) {
    Transaction.Output returned =
        new Transaction.Output(
            ADDRESS, new Transaction.Value(RETURN_COIN, token(nameLength)), 80, wireValueSize);
    return new Transaction(
        TX_ID,
        List.of(SPENT),
        List.of(new Transaction.Output(ADDRESS, Transaction.Value.ada(FUNDED), 40, 5)),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(COLLATERAL), returned, 0));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(
      int nameLength, int wireValueSize, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx(nameLength, wireValueSize),
        filled(20, 0),
        new WitnessSet(List.of()),
        filled(10, 0),
        null,
        valid);
  }

  /**
   * A Conway transaction body: one input, one 10 ADA output, no fee, one collateral input (key 13)
   * and a collateral return (key 16) holding 2 ADA and one token with a {@code nameLength}-byte
   * name.
   */
  private static byte[] body(int nameLength) {
    return new CborWriter()
        .writeMapHeader(5)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x01))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(ADDRESS)
        .writeUInt(1)
        .writeUInt(FUNDED)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(13)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x02))
        .writeUInt(0)
        .writeUInt(16)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(ADDRESS)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(RETURN_COIN)
        .writeMapHeader(1)
        .writeBytes(POLICY)
        .writeMapHeader(1)
        .writeBytes(filled(nameLength, 0x41))
        .writeUInt(1)
        .toByteArray();
  }

  /** An enterprise key address on testnet: header {@code 0x60} and a 28-byte hash. */
  private static byte[] address() {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = 0x60;
    return address;
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
