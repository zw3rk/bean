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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Wave 2, batch IL1: the rules that now raise the structured failure the reference raises (AD77,
 * CN78, CN80, CN81, CN82, CN83, CN84, CN87, CN88). Every test also pins the verdict: the same
 * transaction is refused, or admitted, exactly as before; only the reject reason moves.
 */
final class Il1ValidatorFailuresTest {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long GOV_DEPOSIT = 100_000_000_000L;
  private static final byte[] SEED = filled(32, 0x42);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  private static ConwayApplyTxErr structured(ValidationException e) {
    return e.structuredError().orElseThrow(() -> new AssertionError("no structured error: " + e));
  }

  // ---- AD77: InvalidMetadata for a metadata-content refusal ---------------------------------

  private static byte[] metadata(int textLength) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(1)
        .writeText("x".repeat(textLength))
        .toByteArray();
  }

  private static byte[] bodyDeclaring(byte[] aux) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(7)
        .writeBytes(Blake2b.hash256(aux))
        .toByteArray();
  }

  /** (+) AD77: a 64-byte metadatum text is within the Conway {@code .size(0..64)} bound. */
  @Test
  void ad77ValidMetadataIsStillAdmitted() {
    byte[] aux = metadata(64);
    assertDoesNotThrow(() -> AuxiliaryDataRules.requireAuxiliaryData(bodyDeclaring(aux), aux, 10));
  }

  /** (-, regression AD77) a 65-byte text is refused, and as the structured InvalidMetadata. */
  @Test
  void ad77ARefusedMetadataValueIsStructuredInvalidMetadata() {
    byte[] aux = metadata(65);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> AuxiliaryDataRules.requireAuxiliaryData(bodyDeclaring(aux), aux, 10));
    assertInstanceOf(ConwayApplyTxErr.InvalidMetadata.class, structured(e));
  }

  // ---- CN78: the MEMPOOL rule's "all inputs are spent" ---------------------------------------

  private static Transaction spending(int seed, List<Transaction.Input> inputs) {
    return new Transaction(
        Blake2b.hash256(new byte[] {(byte) 0x78, (byte) seed}),
        inputs,
        List.of(output(1_000_000)),
        0,
        0,
        0,
        Certificates.NONE);
  }

  /** (-, regression CN78) every input spent and an armed validator: ConwayMempoolFailure. */
  @Test
  void cn78AResubmissionOfAConfirmedTransactionIsAMempoolFailure() {
    Transaction.Input gone = new Transaction.Input(filled(32, 0x01), 0);
    LedgerValidator v = new LedgerValidator(new HashMap<>());
    v.enforceRegistrationRules();
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> v.applyTransaction(spending(1, List.of(gone)), new WitnessSet(List.of())));
    ConwayApplyTxErr.MempoolFailure failure =
        assertInstanceOf(ConwayApplyTxErr.MempoolFailure.class, structured(e));
    assertEquals(ConwayApplyTxErr.MempoolFailure.ALL_INPUTS_SPENT, failure.text());
    assertTrue(
        HardForkApplyTxErrCodec.decodeFirst(HardForkApplyTxErrCodec.encode(failure)).isPresent());
  }

  /** (-) CN78: one live input among the missing: the LEDGER rule's BadInputsUTxO, as before. */
  @Test
  void cn78APartiallySpentTransactionStillReportsBadInputs() {
    Transaction.Input live = new Transaction.Input(filled(32, 0x02), 0);
    Transaction.Input gone = new Transaction.Input(filled(32, 0x03), 0);
    LedgerValidator v = new LedgerValidator(utxoWith(live, 5_000_000));
    v.enforceRegistrationRules();
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> v.applyTransaction(spending(2, List.of(live, gone)), new WitnessSet(List.of())));
    ConwayApplyTxErr.BadInputsUtxo bad =
        assertInstanceOf(ConwayApplyTxErr.BadInputsUtxo.class, structured(e));
    assertEquals(List.of(gone), bad.inputs());
  }

  /** (+, regression) CN78: an unarmed validator (a followed block) keeps BadInputsUTxO. */
  @Test
  void cn78AnUnarmedValidatorKeepsBadInputs() {
    Transaction.Input gone = new Transaction.Input(filled(32, 0x04), 0);
    LedgerValidator v = new LedgerValidator(new HashMap<>());
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> v.applyTransaction(spending(3, List.of(gone)), new WitnessSet(List.of())));
    assertInstanceOf(ConwayApplyTxErr.BadInputsUtxo.class, structured(e));
  }

  // ---- CN80 / CN81: DELEG deposit and refund, by protocol major --------------------------------

  private static final ProtocolParams PP = new ProtocolParams(0, 0, KEY_DEPOSIT, 0, 0, 0);

  private static Credential cred(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static LedgerValidator delegValidator(int major, CertState state) {
    LedgerValidator v = new LedgerValidator(new HashMap<>(), PP);
    v.setCertState(state);
    v.setProtocolMajor(major);
    return v;
  }

  private static Transaction withCerts(int seed, Cert... certs) {
    return new Transaction(
        Blake2b.hash256(new byte[] {(byte) 0x80, (byte) seed}),
        List.of(new Transaction.Input(filled(32, 0x09), 0)),
        List.of(output(1_000_000)),
        0,
        0,
        0,
        new Certificates(0, 0, false, 0, 0, List.of(certs)));
  }

  /** (-, regression CN80) a wrong registration deposit: Sum 1 below major 11, Sum 7 from 11. */
  @Test
  void cn80TheDepositFailureFollowsTheProtocolMajor() {
    Transaction tx = withCerts(1, new Cert.RegStaking(cred(0x11), OptionalLong.of(0)));
    for (int major : new int[] {9, 10}) {
      ValidationException e =
          assertThrows(
              ValidationException.class,
              () -> delegValidator(major, CertState.EMPTY).requireCertificateDeposits(tx),
              "major " + major);
      assertEquals(new ConwayApplyTxErr.DelegIncorrectDeposit(0), structured(e), "major " + major);
    }
    for (int major : new int[] {11, 12}) {
      ValidationException e =
          assertThrows(
              ValidationException.class,
              () -> delegValidator(major, CertState.EMPTY).requireCertificateDeposits(tx),
              "major " + major);
      assertEquals(
          new ConwayApplyTxErr.DelegDepositMismatch(0, KEY_DEPOSIT), structured(e), "major " + major);
    }
  }

  /** (+) CN80: the exact deposit is admitted at every major. */
  @Test
  void cn80TheParameterDepositIsAdmitted() {
    Transaction tx = withCerts(2, new Cert.RegStaking(cred(0x11), OptionalLong.of(KEY_DEPOSIT)));
    for (int major : new int[] {9, 10, 11}) {
      assertDoesNotThrow(
          () -> delegValidator(major, CertState.EMPTY).requireCertificateDeposits(tx), "" + major);
    }
  }

  private static CertState recordedStake(Credential credential, long deposit) {
    return new CertState(Map.of(credential, deposit), Map.of(), Map.of(), Map.of(), Map.of());
  }

  /** (-, regression CN81) a wrong refund: IncorrectDepositDELEG below 11, RefundIncorrect from 11. */
  @Test
  void cn81TheRefundFailureFollowsTheProtocolMajor() {
    Credential credential = cred(0x21);
    Transaction tx = withCerts(3, new Cert.UnRegStaking(credential, OptionalLong.of(1)));
    CertState state = recordedStake(credential, KEY_DEPOSIT);
    ValidationException below =
        assertThrows(
            ValidationException.class,
            () -> delegValidator(10, state).requireCertificateDeposits(tx));
    assertEquals(new ConwayApplyTxErr.DelegIncorrectDeposit(1), structured(below));
    ValidationException from =
        assertThrows(
            ValidationException.class,
            () -> delegValidator(11, state).requireCertificateDeposits(tx));
    assertEquals(new ConwayApplyTxErr.DelegRefundMismatch(1, KEY_DEPOSIT), structured(from));
  }

  /** (+) CN81: the recorded refund is admitted. */
  @Test
  void cn81TheRecordedRefundIsAdmitted() {
    Credential credential = cred(0x22);
    Transaction tx = withCerts(4, new Cert.UnRegStaking(credential, OptionalLong.of(KEY_DEPOSIT)));
    assertDoesNotThrow(
        () ->
            delegValidator(11, recordedStake(credential, KEY_DEPOSIT)).requireCertificateDeposits(tx));
  }

  // ---- CN87: a DRep deregistration with the wrong refund ------------------------------------

  /** (-, regression CN87) a refund != the recorded deposit is the structured Sum 4. */
  @Test
  void cn87ADRepRefundMismatchIsStructured() {
    Credential drep = cred(0x31);
    Transaction tx = withCerts(5, new Cert.UnRegDRep(drep, 7));
    CertState state =
        new CertState(Map.of(), Map.of(), Map.of(), Map.of(drep, 500_000_000L), Map.of());
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> delegValidator(11, state).requireCertificateDeposits(tx));
    assertEquals(new ConwayApplyTxErr.DRepIncorrectRefund(7, 500_000_000L), structured(e));
  }

  /** (+) CN87: the recorded refund is admitted. */
  @Test
  void cn87TheRecordedDRepRefundIsAdmitted() {
    Credential drep = cred(0x32);
    Transaction tx = withCerts(6, new Cert.UnRegDRep(drep, 500_000_000L));
    CertState state =
        new CertState(Map.of(), Map.of(), Map.of(), Map.of(drep, 500_000_000L), Map.of());
    assertDoesNotThrow(() -> delegValidator(11, state).requireCertificateDeposits(tx));
  }

  // ---- GOV fixtures ---------------------------------------------------------------------------

  private static byte[] returnAccount() {
    byte[] account = filled(29, 0x44);
    account[0] = (byte) 0xE0; // a key account, testnet
    return account;
  }

  private static Transaction withProposal(
      int seed, Transaction.Input spent, long deposit, Governance.GovAction action) {
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(deposit, returnAccount(), action);
    return new Transaction(
        Blake2b.hash256(new byte[] {(byte) 0x82, (byte) seed}),
        List.of(spent),
        List.of(output(1_000_000)),
        0,
        0,
        0,
        Certificates.NONE,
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
        new Governance.TxGovernance(List.of(proposal), Map.of()),
        false);
  }

  private static final byte[] ZERO_MAX_TX_SIZE = {(byte) 0xa1, 0x02, 0x00}; // {2: 0}

  /** (-, regression CN82) a zero-valued guarded parameter: MalformedProposal with the action. */
  @Test
  void cn82AMalformedParameterChangeCarriesTheAction() {
    Governance.GovAction.ParameterChange change =
        new Governance.GovAction.ParameterChange(
            Optional.empty(), ZERO_MAX_TX_SIZE, Optional.of(filled(28, 0x55)));
    Transaction tx =
        withProposal(1, new Transaction.Input(filled(32, 0x01), 0), GOV_DEPOSIT, change);
    LedgerValidator v = new LedgerValidator(new HashMap<>());
    ValidationException e = assertThrows(ValidationException.class, () -> v.requireWellFormedProposals(tx));
    ConwayApplyTxErr.MalformedProposal failure =
        assertInstanceOf(ConwayApplyTxErr.MalformedProposal.class, structured(e));
    assertArrayEquals(ZERO_MAX_TX_SIZE, failure.protocolParamUpdate());
    assertArrayEquals(filled(28, 0x55), failure.guardrailScriptHash().orElseThrow());
    assertTrue(failure.prevAction().isEmpty());
    // the structured form reaches the wire and back
    assertTrue(
        HardForkApplyTxErrCodec.decodeFirst(HardForkApplyTxErrCodec.encode(failure)).isPresent());
  }

  /** (+) CN82: a well-formed parameter change (a non-zero value) is admitted. */
  @Test
  void cn82AWellFormedParameterChangeIsAdmitted() {
    Governance.GovAction.ParameterChange change =
        new Governance.GovAction.ParameterChange(
            Optional.empty(), new byte[] {(byte) 0xa1, 0x02, 0x05}, Optional.empty());
    Transaction tx =
        withProposal(2, new Transaction.Input(filled(32, 0x01), 0), GOV_DEPOSIT, change);
    assertDoesNotThrow(() -> new LedgerValidator(new HashMap<>()).requireWellFormedProposals(tx));
  }

  // ---- CN83: ExpirationEpochTooSmall carries every offending member -----------------------------

  private static final long CURRENT_EPOCH = 10L;
  private static final long SLOT = 500L;

  private static Governance.GovAction.UpdateCommittee updateCommittee(long... epochs) {
    List<Governance.CommitteeMember> added = new ArrayList<>();
    int tag = 0x0B;
    for (long epoch : epochs) {
      added.add(new Governance.CommitteeMember(Credential.keyHash(filled(28, tag++)), epoch));
    }
    return new Governance.GovAction.UpdateCommittee(
        Optional.empty(),
        List.of(),
        added,
        new Governance.UnitInterval(BigInteger.ZERO, BigInteger.ONE));
  }

  private static WitnessSet witnessFor(byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))));
  }

  private static LedgerValidator termValidator(Transaction.Input spent) {
    LedgerValidator v = new LedgerValidator(utxoWith(spent, 1_000_000));
    v.setEpochOfSlot(slot -> CURRENT_EPOCH);
    return v;
  }

  /** (-, regression CN83) two members at or below the epoch: both are in the failure. */
  @Test
  void cn83EveryInvalidMemberIsReported() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    Transaction tx = withProposal(3, spent, 0, updateCommittee(9, CURRENT_EPOCH, 11));
    LedgerValidator v = termValidator(spent);
    v.requireValidityInterval(tx, SLOT);
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> v.applyTransaction(tx, witnessFor(tx.txId())));
    ConwayApplyTxErr.ExpirationEpochTooSmall failure =
        assertInstanceOf(ConwayApplyTxErr.ExpirationEpochTooSmall.class, structured(e));
    assertEquals(2, failure.members().size(), failure.toString());
    assertEquals(9, failure.members().get(0).epoch());
    assertEquals(CURRENT_EPOCH, failure.members().get(1).epoch());
    assertEquals(0, failure.members().get(0).credential().kind());
    assertArrayEquals(filled(28, 0x0B), failure.members().get(0).credential().hash());
  }

  /** (+) CN83: members expiring after the current epoch are admitted by the same rule. */
  @Test
  void cn83MembersAfterTheCurrentEpochAreAdmitted() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
    Transaction tx = withProposal(4, spent, 0, updateCommittee(11, 12));
    LedgerValidator v = termValidator(spent);
    v.requireValidityInterval(tx, SLOT);
    try {
      v.applyTransaction(tx, witnessFor(tx.txId()));
    } catch (ValidationException other) {
      assertTrue(
          structuredIsNot(other, ConwayApplyTxErr.ExpirationEpochTooSmall.class),
          "not the term rule: " + other.getMessage());
    }
  }

  private static boolean structuredIsNot(ValidationException e, Class<?> type) {
    return e.structuredError().map(s -> !type.isInstance(s)).orElse(true);
  }

  // ---- CN84: processProposal tests the return account before the deposit ----------------------

  private static LedgerValidator proposalValidator(Transaction.Input spent, CertState state) {
    ProtocolParams pp =
        new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, GOV_DEPOSIT);
    LedgerValidator v = new LedgerValidator(utxoWith(spent, 1_000_001), pp, 0);
    v.setCertState(state);
    return v;
  }

  /** (-, regression CN84) wrong deposit AND unregistered return account: the account is first. */
  @Test
  void cn84TheReturnAccountIsReportedBeforeTheDeposit() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    Transaction tx = withProposal(5, spent, 1, new Governance.GovAction.InfoAction());
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> proposalValidator(spent, CertState.EMPTY).applyTransaction(tx, new WitnessSet(List.of())));
    assertInstanceOf(ConwayApplyTxErr.ProposalReturnAccountDoesNotExist.class, structured(e));
    assertTrue(
        e.additionalStructuredErrors().stream()
            .anyMatch(f -> f instanceof ConwayApplyTxErr.GovernanceProposalDepositMismatch),
        "the deposit failure is still collected beside it: " + e.additionalStructuredErrors());
  }

  /** (+) CN84: with the return account registered, the deposit-only defect is reported alone. */
  @Test
  void cn84ADepositOnlyDefectIsUnchanged() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
    Transaction tx = withProposal(6, spent, 1, new Governance.GovAction.InfoAction());
    Credential account = Credential.keyHash(Arrays.copyOfRange(returnAccount(), 1, 29));
    CertState registered =
        new CertState(Map.of(account, KEY_DEPOSIT), Map.of(), Map.of(), Map.of(), Map.of());
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> proposalValidator(spent, registered).applyTransaction(tx, new WitnessSet(List.of())));
    ConwayApplyTxErr.GovernanceProposalDepositMismatch mismatch =
        assertInstanceOf(ConwayApplyTxErr.GovernanceProposalDepositMismatch.class, structured(e));
    assertEquals(1, mismatch.provided());
    assertEquals(GOV_DEPOSIT, mismatch.required());
  }

  // ---- CN88: OutputTooBigUTxO carries the size and the limit ----------------------------------

  /** (-, regression CN88) a value over maxValueSize reports (size, limit) beside the output. */
  @Test
  void cn88TheOutputTooBigFailureCarriesTheSizeAndTheLimit() {
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 5_000, Ratio.ZERO, 0, 5, 2, 1_000, 1_000);
    byte[] address = filled(29, 0x61);
    address[0] = 0x60;
    Transaction.Output big =
        new Transaction.Output(address, Transaction.Value.ada(5_000_000_000L), 39, 9);
    Transaction tx =
        new Transaction(
            filled(32, 0x7E),
            List.of(),
            List.of(big),
            0L,
            0L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1L,
            List.of(),
            List.of(),
            List.of(),
            false);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(new HashMap<>(), pp, 0).requireOutputRules(tx));
    ConwayApplyTxErr.OutputTooBig failure =
        assertInstanceOf(ConwayApplyTxErr.OutputTooBig.class, structured(e));
    assertEquals(9, failure.outputs().get(0).actualSize(), "the canonical value size");
    assertEquals(5, failure.outputs().get(0).maxValueSize(), "the pp maxValueSize");
  }
}
