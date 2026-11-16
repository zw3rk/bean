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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * NDC fix round 2, items 1 and 2: a value built from a live {@link CertState.Accumulator} view is
 * never live, and a validator whose caller folded keeps in step with the committee of the pass.
 */
final class CertStateFix2Test {

  private static Credential key(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.keyHash(hash);
  }

  private static CertState known() {
    return CertState.EMPTY.withCommittee(
        ConstitutionalCommitteeState.of(Map.of(), Map.of(key(1), 10L)));
  }

  private static Certificates certs(Cert... certs) {
    return new Certificates(0, 0, false, 0L, 0L, List.of(certs));
  }

  // ---- item 2: no live-aliased value ------------------------------------------------------------

  /** (-) A committee-only fold FROM a live view is a value: it must not follow the accumulator. */
  @Test
  void aCommitteeOnlyFoldFromALiveViewIsAValue() {
    CertState.Accumulator acc = new CertState.Accumulator(known());
    CertState live = acc.state();
    assertTrue(live.isLive());

    CertState folded =
        live.applyCertificates(certs(new Cert.AuthHotCommittee(key(1), key(9))), 0L, 0L, 0L);

    assertFalse(folded.isLive(), "a committee-only fold from a live view is a value");
    assertEquals(Set.of(key(9)), folded.committee().authorizedHot());
    acc.apply(certs(new Cert.RegStaking(key(5), java.util.OptionalLong.of(2L))), 2L, 0L, 0L);
    assertTrue(
        folded.stakeDeposits().isEmpty(), "and does not see a later write to the accumulator");
  }

  /** (-) The same through withCommittee, and for the per-certificate fold. */
  @Test
  void withCommitteeFromALiveViewIsAValue() {
    CertState.Accumulator acc = new CertState.Accumulator(known());
    CertState live = acc.state();
    ConstitutionalCommitteeState other =
        ConstitutionalCommitteeState.of(Map.of(), Map.of(key(2), 10L));

    CertState viaWith = live.withCommittee(other);
    CertState viaCert = live.applyCert(new Cert.ResignColdCommittee(key(1)), 0L, 0L, 0L);

    assertFalse(viaWith.isLive());
    assertFalse(viaCert.isLive());
    assertEquals(other, viaWith.committee());
    assertTrue(viaCert.committee().isResigned(key(1)));
    assertTrue(live.isLive(), "the live view itself is untouched");
  }

  /** (+) A fold that writes a map, and a fold that writes nothing, keep their old behaviour. */
  @Test
  void otherFoldsFromALiveViewAreUnchanged() {
    CertState.Accumulator acc = new CertState.Accumulator(known());
    CertState live = acc.state();
    assertFalse(
        live.applyCert(new Cert.RegStaking(key(5), java.util.OptionalLong.of(2L)), 2L, 0L, 0L)
            .isLive());
    assertEquals(live, live.applyCertificates(Certificates.NONE, 0L, 0L, 0L));
    assertTrue(
        CertState.EMPTY.applyCert(new Cert.ResignColdCommittee(key(1)), 0L, 0L, 0L)
            == CertState.EMPTY,
        "an unwired committee is still the identity");
  }

  /** (+) applyCommittee advances only the committee, and state() hands out the new view. */
  @Test
  void applyCommitteeAdvancesOnlyTheCommittee() {
    CertState.Accumulator acc = new CertState.Accumulator(known());
    CertState before = acc.state();
    acc.applyCommittee(
        certs(
            new Cert.AuthHotCommittee(key(1), key(9)),
            new Cert.RegStaking(key(5), java.util.OptionalLong.of(2L))));
    CertState after = acc.state();
    assertNotSame(before, after);
    assertEquals(Set.of(key(9)), after.committee().authorizedHot());
    assertTrue(after.stakeDeposits().isEmpty(), "deposits need parameters: left alone");
    assertTrue(after.isLive());
  }

  // ---- item 1: the validator follows the caller's fold ------------------------------------------

  private static Transaction tx(int seed, Transaction.Input in, Certificates certs) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) seed);
    byte[] addr = com.zw3rk.bean.testkit.TestAddresses.noCredential();
    return new Transaction(
        id,
        List.of(in),
        List.of(new Transaction.Output(addr, Transaction.Value.ada(1_000))),
        0,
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
        Governance.TxGovernance.EMPTY);
  }

  private static LedgerValidator validatorOver(CertState view) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0x41);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(hash, 0), UtxoEntry.ofCoin(1_000));
    LedgerValidator v = new LedgerValidator(utxo, new ProtocolParams(0, 0));
    v.setProtocolMajor(11);
    v.enforceRegistrationRules();
    v.requireCertState();
    v.setCertState(view);
    v.setGovState(GovState.EMPTY);
    return v;
  }

  private static Transaction.Input in() {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0x41);
    return new Transaction.Input(hash, 0);
  }

  /**
   * (-) The caller (the mempool) folded a resignation into its accumulator and re-read the view;
   * the validator, which never ran applyTransaction on it, must judge the re-authorisation that
   * follows against the resignation. Before the fix it kept the old view and accepted it.
   */
  @Test
  void aReplayedResignationIsSeenByTheNextAuthorisation() {
    CertState.Accumulator acc = new CertState.Accumulator(known());
    LedgerValidator v = validatorOver(acc.state());
    Transaction resign = tx(1, in(), certs(new Cert.ResignColdCommittee(key(1))));
    Transaction reauth = tx(2, in(), certs(new Cert.AuthHotCommittee(key(1), key(9))));
    assertDoesNotThrow(() -> v.requireLevelStateRules(reauth), "accepted before the resignation");

    acc.applyCommittee(resign.certificates()); // the caller's fold
    v.replayCertificateEffects(resign, acc.state());

    assertThrows(ValidationException.class, () -> v.requireLevelStateRules(reauth));
  }
}
