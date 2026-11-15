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

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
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
import org.junit.jupiter.api.Test;

/**
 * ZD34: a governed {@code drepDeposit} / {@code govActionDeposit} of 0 is a real parameter, not an
 * unset one. Upstream compares unconditionally: {@code Conway/Rules/GovCert.hs:214-218} ({@code
 * deposit == ppDRepDeposit}, {@code ConwayDRepIncorrectDeposit}) and the GOV rule's {@code
 * ProposalDepositIncorrect} (cardano-ledger {@code 9df9f98c}). VERDICT-CHANGING for a chain that
 * governs a zero deposit (none live: all govern 500 ADA).
 *
 * <p>"Governed" is the pparams array carrying the deposits ({@link
 * ProtocolParams#withDrepAndProposalDepositsPresent()}); a set that never carried the fields stays
 * unjudged.
 */
final class Regression_zd34_governed_zero_drep_and_gov_action_deposit {

  private static final long FEE = 1_000_000L;
  private static final List<Governance.ProposalProcedure> NO_PS = List.of();

  /** The output that balances the 1000 ADA input against the fee and a locked deposit. */
  private static long spend(long locked) {
    return 1_000_000_000L - FEE - locked;
  }

  private static ProtocolParams zeroDeposits(boolean governed) {
    ProtocolParams pp =
        new ProtocolParams(
            0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, CostModels.EMPTY, Ratio.ZERO,
            Ratio.ZERO, 0, 0, 0, 0);
    return governed ? pp.withDrepAndProposalDepositsPresent() : pp;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static ConwayBlockBody.BlockTransaction blockTx(
      Transaction.Input spent,
      long out,
      Certificates certs,
      List<Governance.ProposalProcedure> ps) {
    Transaction tx =
        new Transaction(
            filled(32, 0x5B),
            List.of(spent),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(out))),
            FEE,
            0,
            0,
            certs,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            true,
            new Governance.TxGovernance(ps, Map.of()));
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true);
  }

  private static LedgerValidator validator(Transaction.Input spent, ProtocolParams pp) {
    LedgerValidator v = validatorWithoutCerts(spent, pp);
    v.setCertState(CertState.EMPTY);
    return v;
  }

  /** No cert state: the proposal's return account is not judged, only the deposit. */
  private static LedgerValidator validatorWithoutCerts(Transaction.Input spent, ProtocolParams pp) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(1_000_000_000L));
    return new LedgerValidator(utxo, pp);
  }

  private static Certificates regDRep(long deposit) {
    return new Certificates(
        0,
        0,
        false,
        deposit,
        0,
        List.of(new Cert.RegDRep(Credential.keyHash(filled(28, 0x11)), deposit)));
  }

  private static Transaction.Input input() {
    return new Transaction.Input(filled(32, 0x01), 0);
  }

  private static ConwayBlockBody.BlockTransaction drepTx(long declared) {
    return blockTx(input(), spend(declared), regDRep(declared), NO_PS);
  }

  /** (-) A governed-0 ppDRepDeposit refuses a reg_drep that declares 500 ADA. */
  @Test
  void aGovernedZeroDRepDepositRefusesANonZeroDeclaredDeposit() {
    long declared = 500_000_000L;
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () ->
                validator(input(), zeroDeposits(true))
                    .applyBlockTransaction(drepTx(declared)));
    assertTrue(ex.getMessage().contains("ConwayDRepIncorrectDeposit"), ex.getMessage());
  }

  /** (+) A governed-0 ppDRepDeposit accepts the matching 0 declared deposit. */
  @Test
  void aGovernedZeroDRepDepositAcceptsAZeroDeclaredDeposit() {
    assertDoesNotThrow(
        () ->
            validator(input(), zeroDeposits(true))
                .applyBlockTransaction(
                    blockTx(input(), spend(0), regDRep(0), List.of())));
  }

  /** (+) An unset (tool/test path) parameter set still does not judge the DRep deposit. */
  @Test
  void anUnsetDRepDepositIsStillNotJudged() {
    long declared = 500_000_000L;
    assertDoesNotThrow(
        () ->
            validator(input(), zeroDeposits(false))
                .applyBlockTransaction(drepTx(declared)));
  }

  private static List<Governance.ProposalProcedure> proposal(long deposit) {
    return List.of(
        new Governance.ProposalProcedure(
            deposit, filled(29, 0xE0), new Governance.GovAction.InfoAction()));
  }

  /** (-) A governed-0 govActionDeposit refuses a proposal that locks 100. */
  @Test
  void aGovernedZeroGovActionDepositRefusesANonZeroProposalDeposit() {
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () ->
                validatorWithoutCerts(input(), zeroDeposits(true))
                    .applyBlockTransaction(
                        blockTx(
                            input(),
                            spend(100),
                            Certificates.NONE,
                            proposal(100))));
    assertTrue(ex.getMessage().contains("ProposalDepositIncorrect"), ex.getMessage());
  }

  /** (+) A governed-0 govActionDeposit accepts a lock of 0; an unset one is unjudged. */
  @Test
  void aZeroProposalDepositIsAcceptedAndAnUnsetParameterIsNotJudged() {
    assertDoesNotThrow(
        () ->
            validatorWithoutCerts(input(), zeroDeposits(true))
                .applyBlockTransaction(
                    blockTx(input(), spend(0), Certificates.NONE, proposal(0))));
    assertDoesNotThrow(
        () ->
            validatorWithoutCerts(input(), zeroDeposits(false))
                .applyBlockTransaction(
                    blockTx(
                        input(), spend(100), Certificates.NONE, proposal(100))));
  }
}
