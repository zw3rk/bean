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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * NDC-5 (f), vector 00124: a collateral return above the collateral inputs makes the collateral
 * balance negative. Upstream's balance is a SIGNED {@code DeltaCoin} and {@code
 * validateInsufficientCollateral} is {@code bal * 100 >= fee * pct} (Alonzo {@code Rules/Utxo.hs}
 * :348-359 at {@code a8202cd7f3}, :351-362 at {@code cardano-ledger-conway-1.22.1.0}), false for
 * every negative {@code bal}, percentage 0 included, so the failure is {@code
 * InsufficientCollateral bal required} (UTXO Sum 12, {@code To DeltaCoin !> To Coin}). Bean used to
 * throw a text reason from a non-negative guard on the balance; the verdict (reject) is unchanged,
 * only the reported failure is now the structured one.
 */
final class Regression_ndc5_00124_negative_collateral_balance {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] TX_ID = Blake2b.hash256(new byte[] {0x2A});
  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0x02), 0);
  private static final long FEE = 1_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static ProtocolParams pp(int collateralPercentage) {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, collateralPercentage);
  }

  private static WitnessSet witnessWithRedeemer() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(
        List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, TX_ID))),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, 0, new byte[] {(byte) 0xF6}, null, 1, 1)));
  }

  /** Collateral inputs of 5 ADA, a return of {@code returnCoin}, no declared total. */
  private static Transaction tx(long returnCoin) {
    Transaction.Output ret =
        new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(returnCoin));
    return new Transaction(
        TX_ID,
        List.of(SPENT),
        List.of(),
        FEE,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(COLLATERAL), ret, 0));
  }

  private static LedgerValidator validator(ProtocolParams pp) {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    u.put(SPENT, UtxoEntry.ofCoin(FEE));
    u.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    return new LedgerValidator(u, pp);
  }

  private static ConwayApplyTxErr.InsufficientCollateral rejected(
      ProtocolParams pp, Transaction t) {
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator(pp).applyTransaction(t, witnessWithRedeemer()));
    return assertInstanceOf(
        ConwayApplyTxErr.InsufficientCollateral.class, e.structuredError().orElse(null));
  }

  @Test
  @DisplayName(
      "(+) a 6 ADA return over 5 ADA of collateral at 150%: signed -1_000_000, required ceil")
  void negativeBalanceIsAStructuredInsufficientCollateral() {
    ConwayApplyTxErr.InsufficientCollateral err = rejected(pp(150), tx(6_000_000L));
    assertEquals(-1_000_000L, err.balanceComputed());
    assertEquals((FEE * 150 + 99) / 100, err.required());
  }

  @Test
  @DisplayName("(+) percentage 0 still rejects a negative balance, required 0")
  void negativeBalanceIsRejectedAtPercentageZero() {
    ConwayApplyTxErr.InsufficientCollateral err = rejected(pp(0), tx(6_000_000L));
    assertEquals(-1_000_000L, err.balanceComputed());
    assertEquals(0L, err.required());
  }

  @Test
  @DisplayName("(+) a validator with no protocol parameters rejects a negative balance")
  void negativeBalanceIsRejectedWithoutPParams() {
    ConwayApplyTxErr.InsufficientCollateral err = rejected(null, tx(6_000_000L));
    assertEquals(-1_000_000L, err.balanceComputed());
    assertEquals(0L, err.required());
  }

  @Test
  @DisplayName("(-) a zero balance at percentage 0 and a balance at the ceiling are accepted")
  void nonNegativeBalancesAtTheBoundAreAccepted() {
    // 5 ADA - 5 ADA = 0, percentage 0: bal*100 >= 0.
    assertDoesNotThrow(
        () -> validator(pp(0)).applyTransaction(tx(5_000_000L), witnessWithRedeemer()));
    // fee 1_000_000 * 150% = 1_500_000: a 3_500_000 return leaves exactly 1_500_000.
    assertDoesNotThrow(
        () -> validator(pp(150)).applyTransaction(tx(3_500_000L), witnessWithRedeemer()));
    // one lovelace short of it is the ordinary positive shortfall.
    ConwayApplyTxErr.InsufficientCollateral err = rejected(pp(150), tx(3_500_001L));
    assertEquals(1_499_999L, err.balanceComputed());
  }
}
