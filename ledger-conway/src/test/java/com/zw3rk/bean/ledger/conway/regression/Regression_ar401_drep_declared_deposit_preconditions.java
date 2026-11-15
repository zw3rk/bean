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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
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
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (AR4-01): {@code reg_drep_cert} (tag 16) / {@code unreg_drep_cert} (tag 17) deposits
 * and refunds were consumed as declared into value conservation and never checked against {@code
 * ppDRepDeposit}. A tx declaring an over-large DRep deposit while funding it from inputs balanced
 * exactly in bean and was admitted — a mempool accept-divergence, and if bean forges, a packed
 * chain-invalid block that every stock node rejects (producer self-orphan).
 *
 * <p>Upstream {@code Conway/Rules/GovCert.hs}: {@code deposit == ppDRepDeposit ?!
 * ConwayDRepIncorrectDeposit} on registration; the refund must equal the recorded paid deposit on
 * deregistration. bean now enforces the registration equality unconditionally (a pparam equality,
 * no cross-tx state) and the SAME-TX refund equality — leaving the cross-transaction DRep-deposit
 * map open exactly as the stake-key path does, because it is provably incomplete after a snapshot
 * bootstrap.
 */
final class Regression_ar401_drep_declared_deposit_preconditions {

  private static final long DREP_DEPOSIT = 500_000_000L; // the Conway DRep deposit

  /** keyDeposit 0, drepDeposit set: isolates the DRep arm. */
  private static final ProtocolParams PP =
      new ProtocolParams(
          0, 0, 0, 0, 0, 0, com.zw3rk.bean.ledger.conway.Ratio.ZERO, 0, 0, 0, 0, 0, 0,
          com.zw3rk.bean.ledger.conway.CostModels.EMPTY,
          com.zw3rk.bean.ledger.conway.Ratio.ZERO,
          com.zw3rk.bean.ledger.conway.Ratio.ZERO, 0, 0, 0, DREP_DEPOSIT);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential cred(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  private static LedgerValidator validator(Transaction.Input spent, long coin, ProtocolParams pp) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(coin));
    LedgerValidator v = new LedgerValidator(utxo, pp);
    v.setCertState(CertState.EMPTY);
    return v;
  }

  private static Transaction tx(int seed, Transaction.Input spent, long out, Certificates certs) {
    return new Transaction(
        Blake2b.hash256(new byte[] {40, (byte) seed}),
        List.of(spent),
        List.of(output(out)),
        1_000_000,
        0,
        0,
        certs);
  }

  /** (−) A reg_drep declaring an over-large deposit balances against the declared coin — rejected. */
  @Test
  void aDRepRegistrationDeclaringTooLargeADepositIsRejected() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x21), 0);
    long huge = 3 * DREP_DEPOSIT;
    Certificates certs =
        new Certificates(0, 0, false, huge, 0, List.of(new Cert.RegDRep(cred(0x11), huge)));
    Transaction t = tx(1, spent, 10_000_000, certs); // in = out + fee + declared huge deposit
    assertThrows(
        ValidationException.class,
        () -> validator(spent, 10_000_000 + 1_000_000 + huge, PP)
                  .applyTransaction(t, new WitnessSet(List.of())),
        "reg_drep deposit != ppDRepDeposit is ConwayDRepIncorrectDeposit upstream");
  }

  /** (−) A reg_drep declaring ZERO deposit likewise balances but is rejected. */
  @Test
  void aDRepRegistrationDeclaringNoDepositIsRejected() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x22), 0);
    Certificates certs =
        new Certificates(0, 0, false, 0, 0, List.of(new Cert.RegDRep(cred(0x12), 0)));
    Transaction t = tx(2, spent, 10_000_000, certs);
    assertThrows(
        ValidationException.class,
        () -> validator(spent, 11_000_000, PP).applyTransaction(t, new WitnessSet(List.of())),
        "a zero DRep deposit is still != ppDRepDeposit");
  }

  /** (+) The honest reg_drep — deposit == ppDRepDeposit, funded — applies. */
  @Test
  void aDRepRegistrationDeclaringExactlyTheDepositIsAccepted() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x23), 0);
    Certificates certs =
        new Certificates(
            0, 0, false, DREP_DEPOSIT, 0, List.of(new Cert.RegDRep(cred(0x13), DREP_DEPOSIT)));
    Transaction t = tx(3, spent, 10_000_000, certs);
    assertDoesNotThrow(
        () -> validator(spent, 10_000_000 + 1_000_000 + DREP_DEPOSIT, PP)
                  .applyTransaction(t, new WitnessSet(List.of())),
        "deposit == ppDRepDeposit, funded — accepted");
  }

  /** (−) A same-tx unreg_drep whose refund != the reg's recorded deposit is rejected. */
  @Test
  void aSameTxDRepDeregWithWrongRefundIsRejected() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x24), 0);
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            DREP_DEPOSIT,
            DREP_DEPOSIT + 1, // refund one lovelace too high
            List.of(
                new Cert.RegDRep(cred(0x14), DREP_DEPOSIT),
                new Cert.UnRegDRep(cred(0x14), DREP_DEPOSIT + 1)));
    Transaction t = tx(4, spent, 10_000_000, certs);
    assertThrows(
        ValidationException.class,
        () -> validator(spent, 11_000_000 + DREP_DEPOSIT, PP)
                  .applyTransaction(t, new WitnessSet(List.of())),
        "same-tx unreg refund must equal the reg's recorded deposit");
  }

  /** (+) Gate off: with drepDeposit unset (0) the arm does not fire — the tool/test path. */
  @Test
  void unsetDRepDepositDoesNotEnforce() {
    ProtocolParams noDrep = new ProtocolParams(0, 0, 0, 0); // drepDeposit defaults to 0
    Transaction.Input spent = new Transaction.Input(filled(32, 0x25), 0);
    long huge = 9 * DREP_DEPOSIT;
    Certificates certs =
        new Certificates(0, 0, false, huge, 0, List.of(new Cert.RegDRep(cred(0x15), huge)));
    Transaction t = tx(5, spent, 10_000_000, certs);
    assertDoesNotThrow(
        () -> validator(spent, 10_000_000 + 1_000_000 + huge, noDrep)
                  .applyTransaction(t, new WitnessSet(List.of())),
        "unset drepDeposit ⇒ not enforced (unset param is not evidence the coin is wrong)");
  }
}
