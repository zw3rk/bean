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

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * PLT37-2: on pre-Conway ledgers (protocol major 1..8) the {@code CERT} redeemer pointer of a
 * duplicate certificate is the index of the first structurally equal certificate ({@code
 * Map.fromList} over {@code zip [0..]}, {@code Cardano/Ledger/Alonzo/UTxO.hs:324-361}), not a fresh
 * index per occurrence.
 */
final class Plt37_2CertRedeemerPointerTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential scriptCred() {
    return Credential.scriptHash(filled(28, 0x71));
  }

  private static Transaction txWith(Cert... certs) {
    return new Transaction(
        new byte[32],
        List.of(),
        List.of(),
        0L,
        0L,
        0L,
        new Certificates(0, 0, false, 0, 0, List.copyOf(Arrays.asList(certs))),
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        0,
        0L,
        List.of(),
        List.of(),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY,
        false,
        List.of());
  }

  private static List<Integer> certIndexes(Transaction tx, int protocolMajor) {
    return ScriptPurposePlan.scriptsNeeded(tx, Map.of(), protocolMajor).stream()
        .filter(n -> n.tag() == WitnessSet.Redeemer.Tag.CERT)
        .map(ScriptPurposePlan.ScriptNeed::index)
        .toList();
  }

  @Test
  void duplicateScriptCertsFoldToFirstIndexBeforeConway() {
    // Two distinct instances with equal content (separate poolId arrays, same bytes).
    Cert first = new Cert.DelegStaking(scriptCred(), new Cert.Delegatee.Stake(filled(28, 0x11)));
    Cert second = new Cert.DelegStaking(scriptCred(), new Cert.Delegatee.Stake(filled(28, 0x11)));
    assertFalse(first == second, "test setup: distinct instances");
    assertTrue(
        ScriptPurposePlan.certEquals(first, second), "content-equal despite distinct arrays");

    assertEquals(List.of(0, 0), certIndexes(txWith(first, second), 8));
    assertEquals(List.of(0, 0), certIndexes(txWith(first, second), 1));
  }

  @Test
  void duplicateScriptCertsKeepFreshIndexesAtConway() {
    Cert first = new Cert.DelegStaking(scriptCred(), new Cert.Delegatee.Stake(filled(28, 0x11)));
    Cert second = new Cert.DelegStaking(scriptCred(), new Cert.Delegatee.Stake(filled(28, 0x11)));
    assertEquals(List.of(0, 1), certIndexes(txWith(first, second), 9));
    assertEquals(List.of(0, 1), certIndexes(txWith(first, second), 10));
  }

  /**
   * WB-11: the duplicate index is era-indexed, not ledger-version-indexed. A Conway-born chain at
   * major 8 carries the birth-era floor 9, so duplicates keep their own index exactly like enacted
   * major 9; enacted major 8 without a floor keeps the pre-Conway first-equal fold.
   */
  @Test
  void duplicateScriptCertsKeepFreshIndexesOnConwayBornMajor8() {
    Cert first = new Cert.DelegStaking(scriptCred(), new Cert.Delegatee.Stake(filled(28, 0x11)));
    Cert second = new Cert.DelegStaking(scriptCred(), new Cert.Delegatee.Stake(filled(28, 0x11)));
    assertEquals(List.of(0, 1), certIndexes(txWith(first, second), 9));
    assertEquals(
        List.of(0, 0),
        certIndexes(txWith(first, second), 8),
        "enacted major 8 with no birth era still folds");
  }

  @Test
  void distinctScriptCertsKeepFreshIndexesBeforeConway() {
    Cert first = new Cert.DelegStaking(scriptCred(), new Cert.Delegatee.Stake(filled(28, 0x11)));
    Cert other = new Cert.DelegStaking(scriptCred(), new Cert.Delegatee.Stake(filled(28, 0x22)));
    assertFalse(ScriptPurposePlan.certEquals(first, other));
    assertEquals(List.of(0, 1), certIndexes(txWith(first, other), 8));
  }

  @Test
  void tripleDuplicateFoldsToZeroBeforeConway() {
    Cert a = new Cert.DelegStaking(scriptCred(), new Cert.Delegatee.Stake(filled(28, 0x11)));
    Cert b = new Cert.DelegStaking(scriptCred(), new Cert.Delegatee.Stake(filled(28, 0x11)));
    Cert c = new Cert.DelegStaking(scriptCred(), new Cert.Delegatee.Stake(filled(28, 0x11)));
    assertEquals(List.of(0, 0, 0), certIndexes(txWith(a, b, c), 8));
  }

  @Test
  void certEqualsDistinguishesVariantsAndCredentials() {
    Credential script = scriptCred();
    Credential key = Credential.keyHash(filled(28, 0x71));
    Cert a = new Cert.DelegStaking(script, new Cert.Delegatee.Stake(filled(28, 0x11)));
    // Same stake, different delegatee kind.
    assertFalse(
        ScriptPurposePlan.certEquals(
            a,
            new Cert.DelegStaking(script, new Cert.Delegatee.Vote(new Cert.DRep.AlwaysAbstain()))));
    // Same bytes, key vs script credential.
    assertFalse(
        ScriptPurposePlan.certEquals(
            a, new Cert.DelegStaking(key, new Cert.Delegatee.Stake(filled(28, 0x11)))));
    // Different variant entirely.
    assertFalse(
        ScriptPurposePlan.certEquals(
            a, new Cert.UnRegStaking(script, java.util.OptionalLong.of(3))));
    // Unit-like historical certs equal by variant.
    assertTrue(ScriptPurposePlan.certEquals(new Cert.MirCert(), new Cert.MirCert()));
    assertFalse(ScriptPurposePlan.certEquals(new Cert.MirCert(), new Cert.GenesisDelegCert()));
  }
}
