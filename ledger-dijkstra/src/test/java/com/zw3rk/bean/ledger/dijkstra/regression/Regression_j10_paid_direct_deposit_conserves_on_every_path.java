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

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.FEE;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import org.junit.jupiter.api.Test;

/**
 * J10: a {@code prototype-2026w36} transaction whose inputs equal its outputs plus its fee plus its
 * direct deposits conserves value, on every path the validator has: a transaction with no
 * sub-transactions (Conway's {@code requireValueConservation}), and a hierarchy whose parent or
 * whose sub-transaction pays the deposit (the aggregate).
 *
 * <p>The rule, cardano-ledger {@code d93c6546} and the pin {@code a8202cd7f3}: {@code
 * localProducedValue} of every body ends with {@code inject (fold (unDirectDeposits ...))} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:145}), and {@code dijkstraProducedValue}
 * sums it over the top transaction and each sub-transaction. The w36 ledger {@code 1587f21a} is the
 * same.
 *
 * <p>Closed by E17 ({@code 656191586}), which adds the term on both paths; this class holds it on
 * each one, with the unpaid deposit refused beside it.
 */
final class Regression_j10_paid_direct_deposit_conserves_on_every_path {

  private static final long DEPOSIT = 700_000L;

  /** Key 25: {@code {0xE0 || 28-byte hash => coin}}. */
  private static Field directDeposit(long coin) {
    byte[] account = HierarchyWire.filled(29, 0x2B);
    account[0] = (byte) 0xE0;
    return new Field(
        25, new CborWriter().writeMapHeader(1).writeBytes(account).writeUInt(coin).toByteArray());
  }

  private static byte[] singleLevel(long parentOut) {
    return signed(body(inputs(PARENT_IN), outputs(parentOut), fee(FEE), directDeposit(DEPOSIT)));
  }

  private static byte[] parentDeposit(long parentOut) {
    byte[] sub = signed(body(inputs(SUB_IN), outputs(SUB_COIN)));
    return signed(
        body(
            inputs(PARENT_IN),
            outputs(parentOut),
            fee(FEE),
            directDeposit(DEPOSIT),
            subTransactions(sub)));
  }

  private static byte[] subDeposit(long subOut) {
    byte[] sub = signed(body(inputs(SUB_IN), outputs(subOut), directDeposit(DEPOSIT)));
    return signed(
        body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(sub)));
  }

  private static void assertConserves(byte[] tx) {
    assertDoesNotThrow(
        () ->
            HierarchyWire.validator(HierarchyWire.utxo())
                .validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42)));
  }

  private static void assertNotConserved(byte[] tx) {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                HierarchyWire.validator(HierarchyWire.utxo())
                    .validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42)));
    assertTrue(refused.getMessage().contains("not conserved"), refused.getMessage());
  }

  /** (+) No sub-transactions: in = out + fee + deposit. */
  @Test
  void aSingleLevelPaidDepositConserves() {
    assertConserves(singleLevel(PARENT_COIN - FEE - DEPOSIT));
  }

  /** (−) No sub-transactions: in = out + fee, the deposit unpaid. */
  @Test
  void aSingleLevelUnpaidDepositIsRefused() {
    assertNotConserved(singleLevel(PARENT_COIN - FEE));
  }

  /** (+) The parent of a hierarchy pays the deposit. */
  @Test
  void aParentsPaidDepositConservesInTheAggregate() {
    assertConserves(parentDeposit(PARENT_COIN - FEE - DEPOSIT));
  }

  /** (−) The parent's deposit unpaid. */
  @Test
  void aParentsUnpaidDepositIsRefused() {
    assertNotConserved(parentDeposit(PARENT_COIN - FEE));
  }

  /** (+) A sub-transaction pays the deposit. */
  @Test
  void aSubTransactionsPaidDepositConservesInTheAggregate() {
    assertConserves(subDeposit(SUB_COIN - DEPOSIT));
  }

  /** (−) The sub-transaction's deposit unpaid. */
  @Test
  void aSubTransactionsUnpaidDepositIsRefused() {
    assertNotConserved(subDeposit(SUB_COIN));
  }
}
