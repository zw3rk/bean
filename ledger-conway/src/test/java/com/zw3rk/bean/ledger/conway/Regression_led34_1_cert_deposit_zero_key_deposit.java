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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * LED34-1: a governed {@code keyDeposit == 0} is a real parameter, not an unset one. {@code
 * RegStaking}/{@code RegDeleg} deposit equality and the {@code UnRegStaking} recorded-refund check
 * run whenever {@code keyDeposit > 0} or ({@code keyDeposit == 0} with a {@code CertState} wired).
 * Only the synthetic deposit-unaware shape ({@code keyDeposit == 0}, no {@code CertState}) stays
 * unchecked. The ({@code -}) tests declare a wrong coin under a governed zero and assert the
 * rejection names the failure; the ({@code +}) tests cover the valid neighbours.
 */
final class Regression_led34_1_cert_deposit_zero_key_deposit {

  private static final byte[] SEED = filled(32, 0x42);
  private static final long DECLARED = 2_000_000L;
  private static final long WRONG = 5_000_000L;
  private static final long INPUT = 10_000_000L;

  /** Fee/minima off; keyDeposit governed to zero (a real parameter, not an unset one). */
  private static final ProtocolParams ZERO_KEY_DEPOSIT = new ProtocolParams(0, 0, 0, 0, 0, 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential cred(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin));
  }

  private static WitnessSet witnessFor(byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  private static LedgerValidator validator(
      Transaction.Input spent, long coin, CertState certState) {
    LedgerValidator v = new LedgerValidator(utxoWith(spent, coin), ZERO_KEY_DEPOSIT);
    if (certState != null) {
      v.setCertState(certState);
    }
    return v;
  }

  // ---- (-) -------------------------------------------------------------------------------

  /**
   * (−) A {@code RegStaking} declaring a non-zero coin under a governed zero key deposit is
   * rejected with {@code DepositIncorrectDELEG} — pre-fix it was admitted unchecked.
   */
  @Test
  void regStakingNonZeroDepositRejectedUnderZeroKeyDeposit() {
    Credential staker = cred(0x31);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x34, 0x01});
    Certificates certs =
        new Certificates(
            1,
            0,
            false,
            DECLARED,
            0,
            List.of(new Cert.RegStaking(staker, OptionalLong.of(DECLARED))));
    // in 10 == out 8 + deposit 2: balances, so conservation cannot refuse it.
    Transaction tx =
        new Transaction(txId, List.of(spent), List.of(output(INPUT - DECLARED)), 0, 0, 0, certs);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator(spent, INPUT, CertState.EMPTY).applyTransaction(tx, witnessFor(txId)));
    assertTrue(
        refused.getMessage().contains("DepositIncorrectDELEG"),
        "the rejection names the failure, was: " + refused.getMessage());
  }

  /**
   * (−) A {@code RegDeleg} declaring a non-zero coin under a governed zero key deposit is rejected
   * with {@code DepositIncorrectDELEG} — pre-fix it was admitted unchecked.
   */
  @Test
  void regDelegNonZeroDepositRejectedUnderZeroKeyDeposit() {
    Credential staker = cred(0x32);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x34, 0x02});
    Certificates certs =
        new Certificates(
            1,
            0,
            false,
            DECLARED,
            0,
            List.of(
                new Cert.RegDeleg(
                    staker, new Cert.Delegatee.Vote(new Cert.DRep.AlwaysAbstain()), DECLARED)));
    Transaction tx =
        new Transaction(txId, List.of(spent), List.of(output(INPUT - DECLARED)), 0, 0, 0, certs);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator(spent, INPUT, CertState.EMPTY).applyTransaction(tx, witnessFor(txId)));
    assertTrue(
        refused.getMessage().contains("DepositIncorrectDELEG"),
        "the rejection names the failure, was: " + refused.getMessage());
  }

  /**
   * (−) An {@code UnRegStaking} refund that mismatches the recorded deposit is rejected with {@code
   * RefundIncorrectDELEG} even under a governed zero key deposit — pre-fix the record was never
   * consulted.
   */
  @Test
  void unRegStakingWrongRefundRejectedUnderZeroKeyDeposit() {
    Credential staker = cred(0x33);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x03), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x34, 0x03});
    Certificates certs =
        new Certificates(
            0, 1, false, 0, WRONG, List.of(new Cert.UnRegStaking(staker, OptionalLong.of(WRONG))));
    // in 10 + refund 5 == out 15: balances, so conservation cannot refuse it.
    Transaction tx =
        new Transaction(txId, List.of(spent), List.of(output(INPUT + WRONG)), 0, 0, 0, certs);
    CertState certState = CertState.EMPTY.registerStakeKey(staker, DECLARED);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator(spent, INPUT, certState).applyTransaction(tx, witnessFor(txId)));
    assertTrue(
        refused.getMessage().contains("RefundIncorrectDELEG"),
        "the rejection names the failure, was: " + refused.getMessage());
  }

  // ---- (+) -------------------------------------------------------------------------------

  /** (+) A {@code RegStaking} declaring the governed zero coin is accepted. */
  @Test
  void regStakingZeroDepositAcceptedUnderZeroKeyDeposit() {
    Credential staker = cred(0x34);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x04), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x34, 0x04});
    Certificates certs =
        new Certificates(
            1, 0, false, 0, 0, List.of(new Cert.RegStaking(staker, OptionalLong.of(0L))));
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(INPUT)), 0, 0, 0, certs);

    assertDoesNotThrow(
        () -> validator(spent, INPUT, CertState.EMPTY).applyTransaction(tx, witnessFor(txId)));
  }

  /**
   * (+) The synthetic deposit-unaware shape (governed zero, no {@code CertState}) stays unchecked:
   * a non-zero declared deposit is still admitted.
   */
  @Test
  void regStakingNonZeroDepositAcceptedWithoutCertState() {
    Credential staker = cred(0x35);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x05), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x34, 0x05});
    Certificates certs =
        new Certificates(
            1,
            0,
            false,
            DECLARED,
            0,
            List.of(new Cert.RegStaking(staker, OptionalLong.of(DECLARED))));
    Transaction tx =
        new Transaction(txId, List.of(spent), List.of(output(INPUT - DECLARED)), 0, 0, 0, certs);

    assertDoesNotThrow(() -> validator(spent, INPUT, null).applyTransaction(tx, witnessFor(txId)));
  }

  /** (+) An {@code UnRegStaking} refund matching the recorded deposit is accepted. */
  @Test
  void unRegStakingMatchingRefundAcceptedUnderZeroKeyDeposit() {
    Credential staker = cred(0x36);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x06), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x34, 0x06});
    Certificates certs =
        new Certificates(
            0,
            1,
            false,
            0,
            DECLARED,
            List.of(new Cert.UnRegStaking(staker, OptionalLong.of(DECLARED))));
    Transaction tx =
        new Transaction(txId, List.of(spent), List.of(output(INPUT + DECLARED)), 0, 0, 0, certs);
    CertState certState = CertState.EMPTY.registerStakeKey(staker, DECLARED);

    assertDoesNotThrow(
        () -> validator(spent, INPUT, certState).applyTransaction(tx, witnessFor(txId)));
  }
}
