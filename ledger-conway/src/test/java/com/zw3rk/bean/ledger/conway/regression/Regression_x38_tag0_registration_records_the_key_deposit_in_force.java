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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * X38: a deprecated tag-0 stake registration records the {@code keyDeposit} in force, so the
 * account's later deregistration refunds that deposit even after the parameter changed.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: every stake registration stores {@code
 * ppKeyDeposit} in the account, whether or not the certificate carries a coin ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:236-242}, {@code ConwayRegCert
 * stakeCred sMayDeposit}, which is tag 0 with {@code SNothing} ({@code Conway/TxCert.hs:152}) and
 * tag 7 with its coin; the reg-deleg forms at {@code :296-304}; the Shelley rule at {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:305-308}). A deregistration of an
 * account registered by an earlier transaction refunds the stored deposit, {@code lookupDeposit
 * cred} ({@code Shelley/TxCert.hs:633-660}, {@code shelleyTotalRefundsTxCerts}, reached from Conway
 * through {@code conwayTotalRefundsTxCerts}, {@code Conway/TxCert.hs:884-893}). The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same rules ({@code Conway/Rules/Deleg.hs:236-242}, {@code
 * :296-304}; {@code Shelley/Rules/Deleg.hs:269-273}; {@code Shelley/TxCert.hs:629-656}). An enacted
 * {@code keyDeposit} (update key 5, {@code conway.cddl:667}) is the parameter in force from the
 * boundary that enacts it.
 *
 * <p>bean's fold kept only the coin a certificate carries, so a tag-0 registration left its account
 * without a recorded deposit and the validation projection (built as {@link #trackerProjection}
 * does) named it {@link CertState#DEPOSIT_UNKNOWN}. The refund was then priced at today's {@code
 * keyDeposit}: exact only while the parameter had not changed since the registration.
 */
final class Regression_x38_tag0_registration_records_the_key_deposit_in_force {

  private static final long SLOT = 500L * 86_400 + 17;
  private static final long FUNDED = 10_000_000L;

  /** The {@code keyDeposit} in force when the account registered. */
  private static final long AT_REGISTRATION = 2_000_000L;

  /** The {@code keyDeposit} an enactment put in force later. */
  private static final long ENACTED = 3_000_000L;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Credential STAKE = Credential.keyHash(filled(28, 0x33));
  private static final Credential LATER = Credential.keyHash(filled(28, 0x44));

  private static final Cert DEREGISTER = new Cert.UnRegStaking(STAKE, OptionalLong.empty()); // 1

  // ---- the defect ---------------------------------------------------------------------------

  /** (−→+) The fold records the parameter in force at a tag-0 registration. */
  @Test
  void aTag0RegistrationRecordsTheKeyDepositInForce() {
    LedgerState sigma = sigmaWithKeyDeposit(AT_REGISTRATION);
    fold(sigma, 1, registerTag0(STAKE));
    assertEquals(Optional.of(AT_REGISTRATION), sigma.stakeDepositOf(STAKE));
  }

  /**
   * (−→+) After an enacted {@code keyDeposit} change the account still refunds what its
   * registration recorded: the deregistration balanced at that deposit is accepted, the one
   * balanced at today's parameter is refused, on the admission and the block path.
   */
  @Test
  void aDeregistrationAfterAnEnactedChangeRefundsWhatTheRegistrationRecorded() {
    LedgerState sigma = sigmaWithKeyDeposit(AT_REGISTRATION);
    fold(sigma, 1, registerTag0(STAKE));
    enactKeyDeposit(sigma, 2, ENACTED);

    Transaction recorded = tx(FUNDED + AT_REGISTRATION, DEREGISTER);
    assertDoesNotThrow(
        () -> validator(sigma).applyTransaction(recorded, new WitnessSet(List.of())));
    assertDoesNotThrow(() -> validator(sigma).applyBlockTransaction(blockTx(recorded), SLOT));

    Transaction today = tx(FUNDED + ENACTED, DEREGISTER);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator(sigma).applyTransaction(today, new WitnessSet(List.of())));
    assertInstanceOf(
        ConwayApplyTxErr.ValueNotConserved.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
    assertThrows(
        ValidationException.class,
        () -> validator(sigma).applyBlockTransaction(blockTx(today), SLOT));
  }

  /** (−→+) σ follows the enacted parameter: a tag-0 registration after it records the new one. */
  @Test
  void aTag0RegistrationAfterAnEnactedChangeRecordsTheNewParameter() {
    LedgerState sigma = sigmaWithKeyDeposit(AT_REGISTRATION);
    fold(sigma, 1, registerTag0(STAKE));
    enactKeyDeposit(sigma, 2, ENACTED);
    fold(sigma, 3, registerTag0(LATER));
    assertEquals(Optional.of(AT_REGISTRATION), sigma.stakeDepositOf(STAKE));
    assertEquals(Optional.of(ENACTED), sigma.stakeDepositOf(LATER));
  }

  /**
   * (−→+) The parameter travels with the checkpoint: a resumed σ records it as the live one does.
   */
  @Test
  void theKeyDepositTravelsWithTheCheckpoint() {
    LedgerState live = sigmaWithKeyDeposit(AT_REGISTRATION);
    LedgerState resumed = new LedgerState();
    resumed.restore(
        LedgerStateCheckpointCodec.decode(LedgerStateCheckpointCodec.encode(live.snapshot())));
    resumed.enableJournal(10);
    fold(resumed, 1, registerTag0(STAKE));
    assertEquals(Optional.of(AT_REGISTRATION), resumed.stakeDepositOf(STAKE));
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /**
   * (+) A σ that does not know the parameter records nothing at a tag-0 registration, and the
   * refund is priced at today's {@code keyDeposit}, as before.
   */
  @Test
  void anUnseededKeyDepositRecordsNothingAndThePriceStaysTheParameter() {
    LedgerState sigma = new LedgerState();
    sigma.enableJournal(10);
    fold(sigma, 1, registerTag0(STAKE));
    assertEquals(Optional.empty(), sigma.stakeDepositOf(STAKE));

    Transaction today = tx(FUNDED + ENACTED, DEREGISTER);
    assertDoesNotThrow(() -> validator(sigma).applyBlockTransaction(blockTx(today), SLOT));
  }

  /** (+) A registration that carries its coin (tag 7) records that coin, as before. */
  @Test
  void aRegistrationWithItsCoinRecordsTheCoin() {
    LedgerState sigma = new LedgerState();
    sigma.enableJournal(10);
    fold(
        sigma,
        1,
        new TxStakeCerts(
            List.of(), List.of(STAKE), List.of(), List.of(), List.of(), Map.of(STAKE, ENACTED)));
    assertEquals(Optional.of(ENACTED), sigma.stakeDepositOf(STAKE));

    Transaction today = tx(FUNDED + ENACTED, DEREGISTER);
    assertDoesNotThrow(() -> validator(sigma).applyBlockTransaction(blockTx(today), SLOT));
  }

  /** (+) A rollback across the enacting boundary restores the parameter σ records. */
  @Test
  void aRollbackAcrossTheEnactmentRestoresTheKeyDeposit() {
    LedgerState sigma = sigmaWithKeyDeposit(AT_REGISTRATION);
    fold(sigma, 1, TxStakeCerts.EMPTY);
    enactKeyDeposit(sigma, 2, ENACTED);
    assertEquals(ENACTED, sigma.keyDeposit());
    sigma.rollbackTo(point(1));
    assertEquals(AT_REGISTRATION, sigma.keyDeposit());
    fold(sigma, 3, registerTag0(STAKE));
    assertEquals(Optional.of(AT_REGISTRATION), sigma.stakeDepositOf(STAKE));
  }

  /**
   * (+) An enacted update σ cannot read may have changed the parameter: σ forgets it and records
   * nothing, so the refund falls back to the parameter of the day rather than a stale record.
   */
  @Test
  void anUnreadableEnactedUpdateForgetsTheKeyDeposit() {
    LedgerState sigma = sigmaWithKeyDeposit(AT_REGISTRATION);
    sigma.beginBlock(point(1));
    sigma.applyEnactedParameterUpdates(1, List.of(new byte[] {(byte) 0xFF}));
    sigma.commitBlock();
    fold(sigma, 2, registerTag0(STAKE));
    assertEquals(Optional.empty(), sigma.stakeDepositOf(STAKE));
  }

  /**
   * (+) A state whose parameter is unknown keeps the older checkpoint bytes (v8 here), and an older
   * checkpoint restores the parameter as unknown.
   */
  @Test
  void anUnknownKeyDepositKeepsTheOlderCheckpointLayout() {
    byte[] older = LedgerStateCheckpointCodec.encode(new LedgerState().snapshot());
    CborReader r = new CborReader(MemorySegment.ofArray(older));
    r.readArrayHeader();
    r.readTextString();
    assertEquals(8L, r.readUInt(), "no new field, no new version");
    assertEquals(-1L, LedgerStateCheckpointCodec.decode(older).keyDeposit());

    byte[] v13 = LedgerStateCheckpointCodec.encode(sigmaWithKeyDeposit(AT_REGISTRATION).snapshot());
    CborReader r13 = new CborReader(MemorySegment.ofArray(v13));
    r13.readArrayHeader();
    r13.readTextString();
    assertEquals(13L, r13.readUInt());
    assertEquals(AT_REGISTRATION, LedgerStateCheckpointCodec.decode(v13).keyDeposit());
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static LedgerState sigmaWithKeyDeposit(long keyDeposit) {
    LedgerState sigma = new LedgerState();
    sigma.seedKeyDeposit(keyDeposit);
    sigma.enableJournal(10);
    return sigma;
  }

  private static TxStakeCerts registerTag0(Credential stake) {
    return new TxStakeCerts(List.of(), List.of(stake), List.of(), List.of(), List.of());
  }

  private static void fold(LedgerState sigma, long slot, TxStakeCerts certs) {
    sigma.beginBlock(point(slot));
    sigma.applyStakeCerts(certs);
    sigma.commitBlock();
  }

  /** The production path: the enacted {@code protocol_param_update} {@code {5: keyDeposit}}. */
  private static void enactKeyDeposit(LedgerState sigma, long slot, long keyDeposit) {
    byte[] update =
        new CborWriter().writeMapHeader(1).writeUInt(5).writeUInt(keyDeposit).toByteArray();
    sigma.beginBlock(point(slot));
    sigma.applyEnactedParameterUpdates(1, List.of(update));
    sigma.commitBlock();
  }

  /**
   * The validation projection as {@code LedgerStateTracker.validationCertState} builds it: each
   * registered credential with the deposit σ recorded, or {@link CertState#DEPOSIT_UNKNOWN}.
   */
  private static CertState trackerProjection(LedgerState sigma, Credential... credentials) {
    Map<Credential, Long> registered = new HashMap<>();
    for (Credential credential : credentials) {
      if (sigma.isRegistered(credential)) {
        registered.put(
            credential, sigma.stakeDepositOf(credential).orElse(CertState.DEPOSIT_UNKNOWN));
      }
    }
    return new CertState(registered, Map.of(), Map.of(), Map.of(), Map.of());
  }

  /** Today's parameters carry the enacted {@code keyDeposit}. */
  private static LedgerValidator validator(LedgerState sigma) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    LedgerValidator validator = new LedgerValidator(utxo, new ProtocolParams(0, 0, ENACTED, 0), 1);
    validator.setCertState(trackerProjection(sigma, STAKE));
    validator.setEpochOfSlot(slot -> slot / 86_400);
    return validator;
  }

  /** One input of {@link #FUNDED}, one output of {@code out}, no fee, and the certificates. */
  private static Transaction tx(long out, Cert... certs) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = (byte) 0x61; // enterprise, key payment, mainnet
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        List.of(new Transaction.Output(address, Transaction.Value.ada(out))),
        0,
        0,
        0,
        new Certificates(0, 1, false, 0, 0, List.of(certs)));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
  }

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    return new LedgerPoint(slot, hash);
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
