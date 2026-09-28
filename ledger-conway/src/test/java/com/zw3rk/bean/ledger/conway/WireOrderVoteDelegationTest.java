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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * One transaction's DRep certificates fold in wire order, the same left fold as upstream CERTS
 * ({@code GovCert.hs:233-254}, {@code Deleg.hs} {@code processDelegationInternal} at {@code
 * a8202cd7f3}). {@link VoteDelegationState} and {@link LedgerState}'s {@code delegatorChanges} must
 * agree. Regrouping by certificate type is the WS25 High 2 defect.
 */
final class WireOrderVoteDelegationTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static void cred(CborWriter w, byte[] hash) {
    w.writeArrayHeader(2).writeUInt(0).writeBytes(hash);
  }

  private static void drepKey(CborWriter w, byte[] hash) {
    w.writeArrayHeader(2).writeUInt(0).writeBytes(hash);
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  /** {@code (9, stake_credential, drep)} — {@code vote_deleg_cert}. */
  private static void voteDeleg(CborWriter w, byte[] staker, byte[] drep) {
    w.writeArrayHeader(3).writeUInt(9);
    cred(w, staker);
    drepKey(w, drep);
  }

  /** {@code (8, stake_credential, coin)} — Conway {@code unreg_cert}. */
  private static void unregCert(CborWriter w, byte[] staker) {
    w.writeArrayHeader(3).writeUInt(8);
    cred(w, staker);
    w.writeUInt(2_000_000L);
  }

  /** {@code (16, drep_credential, coin, anchor/nil)} — {@code reg_drep_cert}. */
  private static void regDRep(CborWriter w, byte[] drep) {
    w.writeArrayHeader(4).writeUInt(16);
    cred(w, drep);
    w.writeUInt(500_000_000L);
    w.writeNull();
  }

  /** {@code (17, drep_credential, coin)} — {@code unreg_drep_cert}. */
  private static void unregDRep(CborWriter w, byte[] drep) {
    w.writeArrayHeader(3).writeUInt(17);
    cred(w, drep);
    w.writeUInt(500_000_000L);
  }

  /**
   * {@code vote_deleg S} then {@code unreg_cert S} in one transaction. Upstream deletes the account
   * after the delegation, so S is not delegated. A type-grouped fold deregisters first and then
   * records the vote, leaving S delegated.
   */
  @Test
  void voteDelegThenUnregCertLeavesStakeUndelegated() {
    byte[] stakerBytes = filled(28, 0x51);
    byte[] drepBytes = filled(28, 0xD1);
    Credential staker = Credential.keyHash(stakerBytes);
    Credential drep = Credential.keyHash(drepBytes);
    CborWriter w = new CborWriter().writeArrayHeader(2);
    voteDeleg(w, stakerBytes, drepBytes);
    unregCert(w, stakerBytes);
    byte[] certs = w.toByteArray();

    TxDelegations decoded = DelegationCerts.decodeCertificates(reader(certs));
    TxDelegations registerDRep =
        new TxDelegations(java.util.List.of(), java.util.List.of(drep), java.util.List.of());
    VoteDelegationState vote = VoteDelegationState.EMPTY.applyTx(registerDRep).applyTx(decoded);

    LedgerState ledger = new LedgerState();
    ledger.applyStakeCerts(StakeDelegationCerts.decodeCertificates(reader(regDRepOnly(drepBytes))));
    ledger.applyStakeCerts(StakeDelegationCerts.decodeCertificates(reader(certs)));

    assertTrue(ledger.drepDelegationCleared(staker), "ledger index drops S");
    assertFalse(ledger.delegatorsOf(drep).contains(staker));
    assertTrue(vote.delegationOf(staker).isEmpty(), "S ends undelegated");
    assertFalse(vote.delegatorsOf(drep).contains(staker));
    assertEquals(ledger.delegatorsOf(drep), vote.delegatorsOf(drep), "both indexes agree");
  }

  /**
   * {@code unreg_drep D} then {@code reg_drep D} in one transaction. Upstream's left fold leaves D
   * registered. A type-grouped fold registers first and unregisters last, so D ends unregistered.
   */
  @Test
  void unregDRepThenRegDRepLeavesDRepRegistered() {
    byte[] drepBytes = filled(28, 0xD2);
    Credential drep = Credential.keyHash(drepBytes);
    CborWriter prior = new CborWriter().writeArrayHeader(1);
    regDRep(prior, drepBytes);
    byte[] priorCerts = prior.toByteArray();

    CborWriter w = new CborWriter().writeArrayHeader(2);
    unregDRep(w, drepBytes);
    regDRep(w, drepBytes);
    byte[] certs = w.toByteArray();

    VoteDelegationState vote =
        VoteDelegationState.EMPTY
            .applyTx(DelegationCerts.decodeCertificates(reader(priorCerts)))
            .applyTx(DelegationCerts.decodeCertificates(reader(certs)));

    LedgerState ledger = new LedgerState();
    ledger.applyStakeCerts(StakeDelegationCerts.decodeCertificates(reader(priorCerts)));
    ledger.applyStakeCerts(StakeDelegationCerts.decodeCertificates(reader(certs)));

    assertTrue(ledger.drepDepositOf(drep).isPresent(), "ledger deposit follows wire order");
    assertTrue(vote.isRegistered(drep), "D ends registered");
  }

  private static byte[] regDRepOnly(byte[] drep) {
    CborWriter w = new CborWriter().writeArrayHeader(1);
    regDRep(w, drep);
    return w.toByteArray();
  }
}
