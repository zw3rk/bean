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
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * S5: the collateral return is an output of the transaction for the min-UTxO rule.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code babbageUtxoValidation} runs {@code
 * validateOutputTooSmallUTxO pp allSizedOutputs} with {@code allSizedOutputs = txBody ^.
 * allSizedOutputsTxBodyF} ({@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:
 * 399-400}, the test itself at {@code :318-337}), and that getter is the body's outputs followed by
 * its collateral return ({@code allSizedOutputsBabbageTxBodyF}, {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/TxBody.hs:241-249}; Conway reuses it, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:453}, as its UTXO rule reuses {@code
 * babbageUtxoValidation}, {@code Conway/Rules/Utxo.hs:253}). The minimum is {@code (160 + sizedSize
 * txOut) * coinsPerUTxOByte} ({@code babbageMinUTxOValue}, {@code Babbage/TxOut.hs:669-693}) over
 * the return's transmitted bytes (body key 16 is a {@code Sized (TxOut era)}, {@code
 * Conway/TxBody.hs:128, 234}). It is a UTXO rule: it binds whether or not the transaction carries
 * redeemers, and on a chain-invalid transaction too.
 *
 * <p>bean priced the regular outputs only, so a collateral return of any coin passed, and a
 * chain-invalid transaction put it in the UTxO.
 */
final class Regression_s5_collateral_return_min_utxo {

  private static final long COINS_PER_UTXO_BYTE = 4_310;
  private static final int RETURN_SIZE = 40;
  private static final long RETURN_MINIMUM = (160 + RETURN_SIZE) * COINS_PER_UTXO_BYTE; // 862_000
  private static final long FUNDED = 10_000_000L;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final byte[] ADDRESS = address();

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) Admission: a return one lovelace under its minimum, with no redeemer in sight. */
  @Test
  void admissionRefusesACollateralReturnBelowItsMinimum() {
    LedgerValidator validator = validator();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator.applyTransaction(
                    tx(RETURN_MINIMUM - 1, true), new WitnessSet(List.of())));
    ConwayApplyTxErr.BabbageOutputTooSmall failure =
        assertInstanceOf(
            ConwayApplyTxErr.BabbageOutputTooSmall.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
    assertEquals(1, failure.entries().size());
    assertEquals(RETURN_MINIMUM - 1, failure.entries().get(0).output().coin());
    assertEquals(RETURN_MINIMUM, failure.entries().get(0).minimumRequired());
    assertTrue(validator.contains(SPENT), "a refused transaction spends nothing");
  }

  /** (−) A followed block: the rule sits above the is_valid split, so both arms refuse. */
  @Test
  void aFollowedTransactionWithACollateralReturnBelowItsMinimumIsRefused() {
    for (boolean valid : new boolean[] {true, false}) {
      LedgerValidator validator = validator();
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () -> validator.applyBlockTransaction(blockTx(RETURN_MINIMUM - 1, valid)),
              "is_valid=" + valid);
      assertInstanceOf(
          ConwayApplyTxErr.BabbageOutputTooSmall.class,
          refused.structuredError().orElse(null),
          refused.getMessage());
      assertTrue(validator.contains(COLLATERAL), "is_valid=" + valid + ": nothing is consumed");
      assertFalse(
          validator.contains(new Transaction.Input(TX_ID, 1)),
          "is_valid=" + valid + ": the dust return never enters the UTxO");
    }
  }

  /**
   * (−) The size priced is the return's own transmitted bytes: a decoded body whose 39-byte return
   * holds one lovelace less than {@code (160 + 39) * 4310 = 857_690}.
   */
  @Test
  void theDecodedReturnIsPricedByItsWireSize() {
    Transaction tx = ConwayTx.decodeBody(body(857_689));
    assertEquals(39, tx.collateral().returnOutput().serializedSize());
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator().applyTransaction(tx, new WitnessSet(List.of())));
    ConwayApplyTxErr.BabbageOutputTooSmall failure =
        assertInstanceOf(
            ConwayApplyTxErr.BabbageOutputTooSmall.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
    assertEquals(857_690, failure.entries().get(0).minimumRequired());
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A return holding exactly its minimum is accepted on every path. */
  @Test
  void aCollateralReturnAtItsMinimumIsAccepted() {
    LedgerValidator admitting = validator();
    assertDoesNotThrow(
        () -> admitting.applyTransaction(tx(RETURN_MINIMUM, true), new WitnessSet(List.of())));
    assertFalse(admitting.contains(SPENT), "the transaction is admitted");

    LedgerValidator followed = validator();
    assertDoesNotThrow(() -> followed.applyBlockTransaction(blockTx(RETURN_MINIMUM, true)));
    assertFalse(followed.contains(SPENT), "the chain-valid transaction is applied");

    LedgerValidator invalid = validator();
    assertDoesNotThrow(() -> invalid.applyBlockTransaction(blockTx(RETURN_MINIMUM, false)));
    assertTrue(invalid.contains(SPENT), "a chain-invalid transaction spends its collateral only");
    assertFalse(invalid.contains(COLLATERAL));
    assertTrue(invalid.contains(new Transaction.Input(TX_ID, 1)), "and its return enters the UTxO");
  }

  /** (+) The decoded 39-byte return at exactly 857_690 lovelace is admitted. */
  @Test
  void theDecodedReturnAtItsMinimumIsAccepted() {
    Transaction tx = ConwayTx.decodeBody(body(857_690));
    LedgerValidator validator = validator();
    assertDoesNotThrow(() -> validator.applyTransaction(tx, new WitnessSet(List.of())));
    assertFalse(validator.contains(SPENT));
  }

  /** (+) A transaction without a collateral return is judged on its outputs alone, as before. */
  @Test
  void withoutACollateralReturnNothingChanges() {
    LedgerValidator validator = validator();
    assertDoesNotThrow(() -> validator.applyTransaction(tx(0, false), new WitnessSet(List.of())));
    assertFalse(validator.contains(SPENT));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static final byte[] TX_ID = filled(32, 0x5A);

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    return new LedgerValidator(utxo, new ProtocolParams(0, 0, 0, 0, 0, COINS_PER_UTXO_BYTE));
  }

  /** A balanced transaction; its collateral return, when present, holds {@code returnCoin}. */
  private static Transaction tx(long returnCoin, boolean withReturn) {
    Transaction.Output returned =
        withReturn
            ? new Transaction.Output(ADDRESS, Transaction.Value.ada(returnCoin), RETURN_SIZE, 0)
            : null;
    return new Transaction(
        TX_ID,
        List.of(SPENT),
        List.of(new Transaction.Output(ADDRESS, Transaction.Value.ada(FUNDED), 40, 0)),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(COLLATERAL), returned, 0));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(long returnCoin, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx(returnCoin, true), filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, valid);
  }

  /**
   * A Conway transaction body: one input, one 10 ADA output, no fee, one collateral input (key 13)
   * and a collateral return (key 16) of {@code returnCoin}, a 39-byte map-form output.
   */
  private static byte[] body(long returnCoin) {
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
        .writeUInt(returnCoin)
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
