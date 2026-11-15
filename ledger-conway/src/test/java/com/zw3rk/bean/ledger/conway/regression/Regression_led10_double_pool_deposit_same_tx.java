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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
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
 * Regression (deep-review LED-10 / B10): value conservation double-charged {@code poolDeposit} when
 * one transaction carried two {@code pool_registration} certificates for the <em>same</em> new
 * pool.
 *
 * <p>On-chain a pool registration charges the deposit only on the <b>first</b> registration of a
 * given pool; a re-registration charges nothing (cardano-ledger {@code registerPool} — the deposit
 * is taken only when the pool id is absent from the registered-pool set). Two registrations of the
 * same pool in one tx are therefore a first-registration followed by an in-tx re-registration: a
 * <b>single</b> deposit. bean's conservation loop, however, charged {@code poolDeposit} for every
 * {@code PoolRegister} not in the <em>pre-tx</em> {@code CertState}, so it charged the same new
 * pool twice → a spurious {@code ValueNotConservedUTxO} rejection of a chain-valid tx.
 *
 * <p>Fix: track the pool ids registered <em>within this tx</em> in a local set while looping, so
 * the second (and later) registration of the same pool in the same tx charges nothing — matching
 * the on-chain single-deposit accounting. This removes a false-reject (a safe direction). Distinct
 * new pools are still charged one deposit each.
 */
final class Regression_led10_double_pool_deposit_same_tx {

  private static final long POOL_DEPOSIT = 500_000_000L; // 500 ADA
  private static final ProtocolParams PP =
      new ProtocolParams(0, 0, 0, POOL_DEPOSIT, 0, 0); // poolDeposit = 500 ADA

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  private static Cert.PoolRegister register(byte[] poolId) {
    return new Cert.PoolRegister(poolId, new byte[32], null);
  }

  /**
   * Two {@code pool_registration} certificates for the SAME new pool in one tx balance with a
   * single 500-ADA deposit. This is the core LED-10 false-reject: before the fix bean charged the
   * deposit twice and rejected the (chain-valid) tx for value-not-conserved.
   */
  @Test
  void sameNewPoolRegisteredTwiceChargesSingleDeposit() {
    byte[] poolId = filled(28, 0x77);
    Certificates certs =
        new Certificates(0, 0, true, 0, 0, List.of(register(poolId), register(poolId)));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {10, 1});
    // in 992 == out 490 + fee 2 + ONE poolDeposit 500. Conserves for a single deposit.
    Transaction tx =
        new Transaction(txId, List.of(spent), List.of(output(490_000_000)), 2_000_000, 0, 0, certs);

    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 992_000_000), PP);
    validator.setCertState(CertState.EMPTY); // neither registration is in the pre-tx state

    assertDoesNotThrow(
        () -> validator.applyTransaction(tx, new WitnessSet(List.of())),
        "two registrations of the SAME new pool charge one deposit — must not double-charge");
    assertTrue(
        validator.contains(new Transaction.Input(txId, 0)), "the accepted tx produces its output");
  }

  /**
   * The same tx that pays TWO deposits for one pool must be rejected — the second deposit is not
   * conserved (guards that the single-charge fix does not turn into a no-charge / carve-out).
   */
  @Test
  void sameNewPoolPayingTwoDepositsIsRejected() {
    byte[] poolId = filled(28, 0x77);
    Certificates certs =
        new Certificates(0, 0, true, 0, 0, List.of(register(poolId), register(poolId)));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {10, 2});
    // in 1492 == out 490 + fee 2 + 500 + 500. Pays two deposits, but only one is owed → over-paid,
    // so it does NOT conserve against the correct single-deposit accounting.
    Transaction tx =
        new Transaction(txId, List.of(spent), List.of(output(490_000_000)), 2_000_000, 0, 0, certs);

    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_492_000_000L), PP);
    validator.setCertState(CertState.EMPTY);

    assertThrows(
        ValidationException.class,
        () -> validator.applyTransaction(tx, new WitnessSet(List.of())),
        "a tx paying two deposits for one pool is not conserved (only one deposit is owed)");
  }

  /**
   * A single first-time registration still charges exactly one deposit (accept) and rejects zero.
   */
  @Test
  void singleRegistrationChargesExactlyOneDeposit() {
    byte[] poolId = filled(28, 0x55);
    Certificates certs = new Certificates(0, 0, true, 0, 0, List.of(register(poolId)));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x03), 0);

    // Accept: in 992 == out 490 + fee 2 + one deposit 500.
    byte[] okId = Blake2b.hash256(new byte[] {10, 3});
    Transaction ok =
        new Transaction(okId, List.of(spent), List.of(output(490_000_000)), 2_000_000, 0, 0, certs);
    LedgerValidator okV = new LedgerValidator(utxoWith(spent, 992_000_000), PP);
    okV.setCertState(CertState.EMPTY);
    assertDoesNotThrow(() -> okV.applyTransaction(ok, new WitnessSet(List.of())));

    // Reject: in 992 == out 990 + fee 2 with NO deposit — the owed deposit is unaccounted.
    byte[] badId = Blake2b.hash256(new byte[] {10, 4});
    Transaction bad =
        new Transaction(
            badId, List.of(spent), List.of(output(990_000_000)), 2_000_000, 0, 0, certs);
    LedgerValidator badV = new LedgerValidator(utxoWith(spent, 992_000_000), PP);
    badV.setCertState(CertState.EMPTY);
    assertThrows(
        ValidationException.class,
        () -> badV.applyTransaction(bad, new WitnessSet(List.of())),
        "a first registration that pays no deposit is rejected");
  }

  /**
   * Two registrations for DIFFERENT new pools charge TWO deposits: the tx paying both is accepted,
   * and the tx paying only one is rejected. Confirms the in-tx dedup is keyed on the pool id, not a
   * blanket "charge once per tx".
   */
  @Test
  void twoDistinctNewPoolsChargeTwoDeposits() {
    byte[] poolP = filled(28, 0x77);
    byte[] poolQ = filled(28, 0x88);
    Certificates certs =
        new Certificates(0, 0, true, 0, 0, List.of(register(poolP), register(poolQ)));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x04), 0);

    // Accept: in 1492 == out 490 + fee 2 + 500 + 500 (two distinct pools, two deposits).
    byte[] okId = Blake2b.hash256(new byte[] {10, 5});
    Transaction ok =
        new Transaction(okId, List.of(spent), List.of(output(490_000_000)), 2_000_000, 0, 0, certs);
    LedgerValidator okV = new LedgerValidator(utxoWith(spent, 1_492_000_000L), PP);
    okV.setCertState(CertState.EMPTY);
    assertDoesNotThrow(
        () -> okV.applyTransaction(ok, new WitnessSet(List.of())),
        "two distinct new pools are charged two deposits");

    // Reject: in 992 pays only one deposit's worth for two distinct pools.
    byte[] badId = Blake2b.hash256(new byte[] {10, 6});
    Transaction bad =
        new Transaction(
            badId, List.of(spent), List.of(output(490_000_000)), 2_000_000, 0, 0, certs);
    LedgerValidator badV = new LedgerValidator(utxoWith(spent, 992_000_000), PP);
    badV.setCertState(CertState.EMPTY);
    assertThrows(
        ValidationException.class,
        () -> badV.applyTransaction(bad, new WitnessSet(List.of())),
        "two distinct new pools require two deposits");
  }
}
