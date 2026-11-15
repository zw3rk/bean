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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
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
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * <b>RUL-03-ISVALID</b>, the CERTS half. The same shape as the reference-script cap: two CERTS
 * rules ran on bean's block path before the {@code is_valid} split, while upstream runs CERTS only
 * on the Phase2Valid arm.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Ledger.hs:377} opens the {@code if tx
 * ^. isPhase2ValidTxL == Phase2Valid} arm, and {@code certStateAfterCERTS <- trans @(EraRule
 * "CERTS" era)} sits inside it; the {@code else} arm returns {@code certState} unchanged.
 * Alonzo/Babbage {@code Alonzo/Rules/Ledger.hs:122-134} gates DELEGS the same way. So:
 *
 * <ul>
 *   <li>{@code DepositIncorrectDELEG} ({@code Conway/Rules/Deleg.hs}) — bean's {@code
 *       requireCertificateDeposits};
 *   <li>{@code StakePoolRetirementWrongEpochPOOL} ({@code Shelley/Rules/Pool.hs}) — bean's {@code
 *       requirePoolRetirementEpoch};
 * </ul>
 *
 * never bind on an {@code is_valid = false} transaction. Value conservation, which IS unconditional
 * (UTXO), prices deposits from the protocol parameters ({@code conwayTotalDepositsTxCerts pp ...}),
 * not from the certificate's declared coin, so it does not reach the declared deposit either.
 *
 * <p>A canonical block carrying such a chain-invalid transaction was rejected by bean and adopted
 * by every stock node: the #156 false-reject class. The (+) tests pin that the chain-VALID arm is
 * unchanged.
 */
final class Regression_rul03_isvalid_certs_rules_gated {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long E_MAX = 18;
  private static final long EPOCH_LENGTH = 86_400;
  private static final long SLOT = 500 * EPOCH_LENGTH + 17;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final long FUNDED = 10_000_000L;

  /**
   * WS65 / owner approval 2026-10-01 (invalidTxRules selection): {@code
   * requirePricedValueConservation} (ISVALID-GAPS item 3, now enforced by default) prices a {@code
   * RegStaking} deposit from the live {@link ProtocolParams#keyDeposit()} ({@link #KEY_DEPOSIT}),
   * never from the certificate's own (possibly wrong) declared coin — the fixture below declares 0
   * precisely to exercise that gap. Before this flip the chain-invalid WRONG_DEPOSIT fixture's
   * conservation was never actually judged (count-only), so its output could ignore the real
   * deposit; it must now balance against the REAL deposit the ledger prices, not the wrong declared
   * one, exactly as a stock node's own UTXO rule would. The chain-valid arm is unaffected (it
   * rejects earlier, in CERTS, on the declared-vs-real deposit mismatch itself).
   */
  private static final long FUNDED_LESS_DEPOSIT = FUNDED - KEY_DEPOSIT;

  private static final Certificates WRONG_DEPOSIT =
      new Certificates(
          0,
          0,
          false,
          0,
          0,
          List.of(new Cert.RegStaking(Credential.keyHash(filled(28, 0x11)), OptionalLong.of(0))));

  private static final Certificates RETIRE_IN_THE_PAST =
      new Certificates(0, 0, false, 0, 0, List.of(new Cert.PoolRetire(filled(28, 0xA7), 0)));

  // ---- (−) the false rejects: chain-invalid txs carrying a CERTS failure -----------------------

  @Test
  void aChainInvalidTxDeclaringAWrongDepositIsAccepted() {
    assertDoesNotThrow(
        () ->
            validator()
                .applyBlockTransaction(blockTx(WRONG_DEPOSIT, false, FUNDED_LESS_DEPOSIT), SLOT),
        "DELEG runs under CERTS, which upstream runs only on the Phase2Valid arm");
  }

  @Test
  void aChainInvalidTxRetiringAPoolInThePastIsAccepted() {
    assertDoesNotThrow(
        () -> validator().applyBlockTransaction(blockTx(RETIRE_IN_THE_PAST, false, FUNDED), SLOT),
        "POOL runs under CERTS, which upstream runs only on the Phase2Valid arm");
  }

  // ---- (+) the chain-valid arm is unchanged -----------------------------------------------------

  @Test
  void aChainValidTxDeclaringAWrongDepositIsRejected() {
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validator()
                    .applyBlockTransaction(
                        blockTx(WRONG_DEPOSIT, true, FUNDED_LESS_DEPOSIT), SLOT));
    assertInstanceOf(
        ConwayApplyTxErr.DelegDepositMismatch.class,
        rejected.structuredError().orElse(null),
        rejected.getMessage());
  }

  @Test
  void aChainValidTxRetiringAPoolInThePastIsRejected() {
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validator().applyBlockTransaction(blockTx(RETIRE_IN_THE_PAST, true, FUNDED), SLOT));
    assertInstanceOf(
        ConwayApplyTxErr.StakePoolRetirementWrongEpoch.class,
        rejected.structuredError().orElse(null),
        rejected.getMessage());
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator v =
        new LedgerValidator(
            utxo,
            new ProtocolParams(
                0,
                0,
                KEY_DEPOSIT,
                0,
                0,
                0,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                0,
                0,
                null,
                Ratio.ZERO,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                E_MAX));
    v.setCertState(CertState.EMPTY);
    v.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    return v;
  }

  private static ConwayBlockBody.BlockTransaction blockTx(
      Certificates certs, boolean valid, long outputCoin) {
    Transaction tx =
        new Transaction(
            filled(32, valid ? 0x5A : 0x5B),
            List.of(SPENT),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(outputCoin))),
            0,
            0,
            0,
            certs,
            new Transaction.Collateral(List.of(COLLATERAL), null, 0));
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, valid);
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
