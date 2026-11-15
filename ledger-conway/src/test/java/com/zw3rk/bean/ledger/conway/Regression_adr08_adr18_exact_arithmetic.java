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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ADR-08/18: execution-budget and invalid-collateral arithmetic is exact and non-negative. */
final class Regression_adr08_adr18_exact_arithmetic {

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static Transaction.Input input(int value) {
    return new Transaction.Input(filled(32, value), 0);
  }

  /** An output to a 29-byte testnet enterprise address (header 0x60), one the decoder reads. */
  private static Transaction.Output output(long coin) {
    byte[] address = filled(29, 0);
    address[0] = 0x60;
    return new Transaction.Output(address, Transaction.Value.ada(coin));
  }

  private static WitnessSet redeemers(
      long firstMem, long firstSteps, long secondMem, long secondSteps) {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND,
                0,
                new byte[0],
                new byte[] {0},
                firstMem,
                firstSteps),
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND,
                1,
                new byte[0],
                new byte[] {0},
                secondMem,
                secondSteps)));
  }

  private static ProtocolParams limits(long mem, long steps) {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, mem, steps);
  }

  @Test
  void rejectsRawUnsignedExecutionBudgetAtTwoToThe63() {
    byte[] witness =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeEncoded(new byte[] {(byte) 0x1b, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0})
            .writeUInt(1)
            .toByteArray();

    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeWitnessSet(witness));
  }

  @Test
  void rejectsNegativeAndOverflowingModeledExecutionBudgets() {
    LedgerValidator validator = new LedgerValidator(new HashMap<>(), limits(1_000, 2_000));
    Transaction tx = new Transaction(filled(32, 1), List.of(), List.of(), 0);

    assertThrows(
        ValidationException.class,
        () -> validator.requireExUnits(tx, redeemers(-1, 1, 1, 1)),
        "a negative modeled budget must never reach the evaluator");
    assertThrows(
        ValidationException.class,
        () -> validator.requireExUnits(tx, redeemers(Long.MAX_VALUE, 1, Long.MAX_VALUE, 1)),
        "two maxima must not wrap the memory aggregate negative");
    assertThrows(
        ValidationException.class,
        () -> validator.requireExUnits(tx, redeemers(1, Long.MAX_VALUE, 1, Long.MAX_VALUE)),
        "CPU and memory are checked independently");
    assertThrows(
        ValidationException.class,
        () -> validator.requireExUnits(tx, redeemers(1_000, 2_000, 1, 0)),
        "max + 1 must be rejected");
    // A21: a limit is a 64-bit unsigned word; 2^63 is a negative long and still a limit.
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(new HashMap<>(), limits(Long.MIN_VALUE, 2_000))
                .requireExUnits(tx, redeemers(Long.MAX_VALUE, 1, 2, 1)),
        "a memory limit of 2^63 (a negative long) must not disable the memory check");
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(new HashMap<>(), limits(1_000, Long.MIN_VALUE))
                .requireExUnits(tx, redeemers(1, Long.MAX_VALUE, 1, 2)),
        "a CPU limit of 2^63 (a negative long) must not disable the CPU check");
  }

  @Test
  void exactExecutionLimitAndNormalMultiRedeemerSumRemainLive() {
    LedgerValidator validator = new LedgerValidator(new HashMap<>(), limits(1_000, 2_000));
    Transaction tx = new Transaction(filled(32, 1), List.of(), List.of(), 0);

    assertDoesNotThrow(() -> validator.requireExUnits(tx, redeemers(400, 750, 600, 1_250)));
    assertDoesNotThrow(() -> validator.requireExUnits(tx, redeemers(10, 20, 30, 40)));
  }

  @Test
  void followedBlockRejectsWrappedExecutionAggregateBeforePhase2() {
    Transaction.Input spent = input(1);
    Transaction tx = new Transaction(filled(32, 2), List.of(spent), List.of(output(1)), 0);
    WitnessSet ws = redeemers(Long.MAX_VALUE, 1, Long.MAX_VALUE, 1);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(tx, new byte[1], ws, new byte[1], null, true);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(1));

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxo, limits(1_000, 2_000)).applyBlockTransaction(blockTx));
    assertTrue(rejected.getMessage().contains("execution units"), rejected.getMessage());
    assertTrue(
        utxo.containsKey(spent), "pre-evaluator rejection must leave followed state unchanged");
  }

  @Test
  void mempoolRejectsWrappedExecutionAggregateBeforePhase2AndPreservesState() {
    Transaction.Input spent = input(6);
    Transaction tx = new Transaction(filled(32, 7), List.of(spent), List.of(output(1)), 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(1));
    Mempool mempool = new Mempool(utxo, limits(1_000, 2_000), -1, 1 << 20);

    assertTrue(
        !mempool.add(MempoolTxs.of(tx, redeemers(Long.MAX_VALUE, 1, Long.MAX_VALUE, 1))),
        "the submission seam must reject the wrapped aggregate before phase-2");
    assertEquals(0, mempool.size());
    assertTrue(utxo.containsKey(spent), "a rejected submission must leave tip state unchanged");
  }

  @Test
  void invalidCollateralRejectsInputSumWrapAndLeavesStateUnchanged() {
    Transaction.Input first = input(1);
    Transaction.Input second = input(2);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(first, UtxoEntry.ofCoin(Long.MAX_VALUE));
    utxo.put(second, UtxoEntry.ofCoin(Long.MAX_VALUE));
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(first, second), output(Long.MAX_VALUE), Long.MAX_VALUE);

    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxo).applyBlockTransaction(invalidTx(collateral, 0, null)));
    assertEquals(2, utxo.size(), "a rejected exact-arithmetic vector must consume no collateral");
  }

  @Test
  void invalidCollateralRejectsNegativeModeledCoinAtTheBoundary() {
    Transaction.Input collateralInput = input(3);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateralInput, UtxoEntry.ofCoin(Long.MIN_VALUE));
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralInput), output(Long.MAX_VALUE), 1);

    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxo).applyBlockTransaction(invalidTx(collateral, 0, null)));
    assertTrue(utxo.containsKey(collateralInput));
  }

  @Test
  void invalidCollateralRejectsReturnPlusTotalOverflowAndLeavesStateUnchanged() {
    Transaction.Input collateralInput = input(7);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateralInput, UtxoEntry.ofCoin(Long.MAX_VALUE));
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralInput), output(Long.MAX_VALUE), 1);

    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxo).applyBlockTransaction(invalidTx(collateral, 0, null)));
    assertTrue(utxo.containsKey(collateralInput));
  }

  @Test
  void invalidCollateralRejectsNegativeSubtractionAndLeavesStateUnchanged() {
    Transaction.Input collateralInput = input(8);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateralInput, UtxoEntry.ofCoin(1));
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralInput), output(2), 0);

    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxo).applyBlockTransaction(invalidTx(collateral, 0, null)));
    assertTrue(utxo.containsKey(collateralInput));
  }

  @Test
  void invalidCollateralRejectsNegativeReturnAndTotalValues() {
    Transaction.Input collateralInput = input(9);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateralInput, UtxoEntry.ofCoin(10));

    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxo)
                .applyBlockTransaction(
                    invalidTx(
                        new Transaction.Collateral(List.of(collateralInput), output(-1), 1),
                        0,
                        null)));
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxo)
                .applyBlockTransaction(
                    invalidTx(
                        new Transaction.Collateral(List.of(collateralInput), output(0), -1),
                        0,
                        null)));
    assertTrue(utxo.containsKey(collateralInput));
  }

  @Test
  void invalidCollateralPercentageProductsCannotWrapPastTheCheck() {
    Transaction.Input collateralInput = input(4);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateralInput, UtxoEntry.ofCoin(1));
    ProtocolParams pparams =
        new ProtocolParams(0, Long.MAX_VALUE, 0, 0, 0, 0, Ratio.ZERO, Long.MAX_VALUE);
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralInput), null, 0);

    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxo, pparams)
                .applyBlockTransaction(invalidTx(collateral, Long.MAX_VALUE, pparams)));
    assertTrue(
        utxo.containsKey(collateralInput), "overflow must not bypass collateral sufficiency");
  }

  @Test
  void invalidCollateralMinimumFeeCannotWrapPastThePercentageCheck() {
    Transaction.Input collateralInput = input(11);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateralInput, UtxoEntry.ofCoin(1));
    ProtocolParams pparams =
        new ProtocolParams(Long.MAX_VALUE, Long.MAX_VALUE, 0, 0, 0, 0, Ratio.ZERO, 1);
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralInput), null, 0);

    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxo, pparams)
                .applyBlockTransaction(invalidTx(collateral, Long.MAX_VALUE, pparams)));
    assertTrue(utxo.containsKey(collateralInput), "a wrapped min-fee must not consume collateral");
  }

  @Test
  void invalidCollateralRejectsNegativeModeledProtocolScalars() {
    Transaction.Input collateralInput = input(10);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateralInput, UtxoEntry.ofCoin(1));
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralInput), null, 1);
    ProtocolParams negativePercentage = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, -1);
    ProtocolParams negativeMinimumFee = new ProtocolParams(-1, 0, 0, 0, 0, 0, Ratio.ZERO, 100);

    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxo, negativePercentage)
                .applyBlockTransaction(invalidTx(collateral, 0, negativePercentage)));
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxo, negativeMinimumFee)
                .applyBlockTransaction(invalidTx(collateral, 0, negativeMinimumFee)));
    assertTrue(utxo.containsKey(collateralInput));
  }

  @Test
  void exactCollateralEqualityAtSignedBoundaryStillApplies() {
    Transaction.Input collateralInput = input(5);
    Transaction.Input regular =
        input(6); // AR4-03: a real spend input (bad-inputs is unconditional)
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateralInput, UtxoEntry.ofCoin(Long.MAX_VALUE));
    utxo.put(regular, UtxoEntry.ofCoin(2_000_000));
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralInput), output(Long.MAX_VALUE - 1), 1);
    byte[] txId = Blake2b.hash256(new byte[] {42});
    Transaction tx =
        new Transaction(txId, List.of(regular), List.of(), 0, 0, 0, Certificates.NONE, collateral);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, new byte[1], new WitnessSet(List.of()), new byte[1], null, false);

    new LedgerValidator(utxo).applyBlockTransaction(blockTx);

    assertTrue(!utxo.containsKey(collateralInput));
    assertTrue(utxo.containsKey(new Transaction.Input(tx.txId(), 0)));
  }

  private static ConwayBlockBody.BlockTransaction invalidTx(
      Transaction.Collateral collateral, long fee, ProtocolParams ignored) {
    byte[] txId = Blake2b.hash256(new byte[] {42});
    Transaction tx =
        new Transaction(txId, List.of(), List.of(), fee, 0, 0, Certificates.NONE, collateral);
    return new ConwayBlockBody.BlockTransaction(
        tx, new byte[1], new WitnessSet(List.of()), new byte[1], null, false);
  }
}
