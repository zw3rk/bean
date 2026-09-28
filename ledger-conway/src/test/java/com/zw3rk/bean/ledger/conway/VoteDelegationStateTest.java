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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Increment 3b: folding per-tx delegations into the accumulating {@link VoteDelegationState}. */
final class VoteDelegationStateTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static DRep.Credentialed drep(int b) {
    return new DRep.Credentialed(key(b));
  }

  private static TxDelegations delegate(Credential staker, DRep target) {
    return new TxDelegations(List.of(new VoteDelegation(staker, target)), List.of(), List.of());
  }

  @Test
  void recordsAndOverwritesDelegation() {
    Credential staker = key(0x11);
    VoteDelegationState s = VoteDelegationState.EMPTY.applyTx(delegate(staker, drep(0xA1)));
    assertEquals(drep(0xA1), s.delegationOf(staker).orElseThrow());

    // A later tx redelegates the same staker — the latest wins.
    s = s.applyTx(delegate(staker, drep(0xA2)));
    assertEquals(drep(0xA2), s.delegationOf(staker).orElseThrow());
    assertEquals(1, s.delegations().size());
  }

  @Test
  void tracksRegisteredDRepSet() {
    VoteDelegationState s =
        VoteDelegationState.EMPTY.applyTx(
            new TxDelegations(List.of(), List.of(key(0xB1), key(0xB2)), List.of()));
    assertTrue(s.isRegistered(key(0xB1)));
    assertTrue(s.isRegistered(key(0xB2)));

    // Unregister one — it leaves the registered set.
    s = s.applyTx(new TxDelegations(List.of(), List.of(), List.of(key(0xB1))));
    assertFalse(s.isRegistered(key(0xB1)));
    assertTrue(s.isRegistered(key(0xB2)));
    assertEquals(1, s.registeredDReps().size());
  }

  @Test
  void unregisterClearsDelegatorsAndDropsFromRegisteredSet() {
    // Owner-approved 2026-09-28. ConwayUnRegDRep (GovCert.hs:233-254) sets dRepDelegation to
    // Nothing for every staker in that DRep's drepDelegs. Another DRep's delegator is untouched.
    Credential staker = key(0x21);
    Credential other = key(0x22);
    VoteDelegationState s =
        VoteDelegationState.EMPTY
            .applyTx(new TxDelegations(List.of(), List.of(key(0xC1), key(0xC2)), List.of()))
            .applyTx(delegate(staker, drep(0xC1)))
            .applyTx(delegate(other, drep(0xC2)))
            .applyTx(new TxDelegations(List.of(), List.of(), List.of(key(0xC1))));

    assertTrue(s.delegationOf(staker).isEmpty(), "unreg_drep clears that DRep's delegators");
    assertEquals(drep(0xC2), s.delegationOf(other).orElseThrow());
    assertFalse(s.isRegistered(key(0xC1)));
    assertTrue(s.isRegistered(key(0xC2)));
  }

  @Test
  void delegationToAbstainIsRetained() {
    Credential staker = key(0x31);
    VoteDelegationState s = VoteDelegationState.EMPTY.applyTx(delegate(staker, new DRep.Abstain()));
    assertInstanceOf(DRep.Abstain.class, s.delegationOf(staker).orElseThrow());
  }

  @Test
  void applyTxIsFunctional() {
    VoteDelegationState s0 = VoteDelegationState.EMPTY;
    VoteDelegationState s1 = s0.applyTx(delegate(key(0x41), drep(0xD1)));
    assertTrue(s0.delegations().isEmpty(), "original state unchanged");
    assertEquals(1, s1.delegations().size());
    // An empty TxDelegations is a no-op (same instance).
    assertTrue(s1 == s1.applyTx(TxDelegations.EMPTY));
  }

  @Test
  void applyAllEqualsSequentialApplyTx() {
    Credential s1 = key(0x51);
    Credential s2 = key(0x52);
    // Per-tx folding (s1→D1, then s1 re-delegates→D2, then s2→D1) vs one batched fold.
    VoteDelegationState seq =
        VoteDelegationState.EMPTY
            .applyTx(delegate(s1, drep(0xD1)))
            .applyTx(delegate(s1, drep(0xD2)))
            .applyTx(delegate(s2, drep(0xD1)));
    VoteDelegationState batch =
        VoteDelegationState.EMPTY.applyAll(
            List.of(delegate(s1, drep(0xD1)), delegate(s1, drep(0xD2)), delegate(s2, drep(0xD1))));

    assertEquals(seq.delegations().size(), batch.delegations().size());
    // The later delegation wins (s1 → D2), exactly as the sequential fold.
    assertEquals(seq.delegationOf(s1), batch.delegationOf(s1));
    assertEquals(seq.delegationOf(s2), batch.delegationOf(s2));
    assertTrue(
        VoteDelegationState.EMPTY == VoteDelegationState.EMPTY.applyAll(List.of()),
        "empty batch is a no-op");
  }
}
