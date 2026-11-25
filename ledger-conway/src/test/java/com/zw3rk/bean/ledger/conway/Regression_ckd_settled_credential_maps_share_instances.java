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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.DRepRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.MirMove;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * CKD-cred (owner decision 2026-11-24): the settled tracker's credential maps must share the
 * live tracker's <em>instances</em>, not just its values. A value-equal copy would still pass
 * the checkpoint test in {@link Regression_ckd_settled_credential_maps_share_the_live_state}
 * while holding two copies of every credential key and boxed total — the heap duplication the
 * fix exists to remove.
 *
 * <p>All tested totals sit outside the {@link Long} cache, so {@code assertSame} is meaningful:
 * distinct boxes would fail. Delegation targets ({@code byte[]}) are the one exception: no
 * public accessor returns the stored array (the snapshot clones it), so they are asserted
 * content-equal here while the checkpoint byte-identity in the companion test covers the bytes.
 */
final class Regression_ckd_settled_credential_maps_share_instances {

  private static final int STAKE_CREDS = 8;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential stake(int i) {
    return Credential.keyHash(filled(28, 0x10 + i));
  }

  private static Credential boot(int i) {
    return Credential.keyHash(filled(28, 0x30 + i));
  }

  private static Credential drep(int i) {
    return Credential.keyHash(filled(28, 0xD0 + i));
  }

  private static void seed(LedgerState s) {
    s.seedPots(new Pots(1_000_000_000L, 10_000_000_000L, 0L));
    List<Credential> regs = new ArrayList<>();
    Map<Credential, Long> deposits = new HashMap<>();
    for (int i = 0; i < STAKE_CREDS; i++) {
      Credential c = stake(i);
      regs.add(c);
      deposits.put(c, 2_000_000L + i);
    }
    regs.add(boot(0));
    deposits.put(boot(0), 2_000_100L);
    s.applyStakeCerts(new TxStakeCerts(List.of(), regs, List.of(), List.of(), List.of(), deposits));
    List<PoolDelegation> delegations = new ArrayList<>();
    for (int i = 0; i < STAKE_CREDS; i++) {
      delegations.add(new PoolDelegation(stake(i), filled(28, 0xA0)));
    }
    s.applyStakeCerts(new TxStakeCerts(delegations, List.of(), List.of(), List.of(), List.of()));
    s.seedStakeDeposits(Map.of(boot(0), 500_000L, boot(1), 500_001L));
    s.seedRegisteredStake(List.of(boot(1)));
    s.seedDRepDeposits(Map.of(drep(0), 500_000L));
    Map<Credential, Long> rewards = new HashMap<>();
    for (int i = 0; i < STAKE_CREDS; i++) {
      rewards.put(stake(i), 1_000L + i);
    }
    s.seedRewards(rewards);
  }

  private static Credential storedKey(Set<Credential> stored, Credential probe) {
    for (Credential c : stored) {
      if (c.equals(probe)) {
        return c;
      }
    }
    throw new AssertionError("no stored key for " + probe);
  }

  private static void assertKeysShared(Map<Credential, ?> liveMap, Map<Credential, ?> settledMap) {
    assertEquals(liveMap.keySet(), settledMap.keySet(), "key sets must match");
    for (Credential probe : liveMap.keySet()) {
      assertSame(
          storedKey(liveMap.keySet(), probe), storedKey(settledMap.keySet(), probe),
          "credential key " + probe + " must be the live instance");
    }
  }

  private static void assertValuesShared(
      Map<Credential, Long> liveMap, Map<Credential, Long> settledMap) {
    assertEquals(liveMap, settledMap, "values must match before asserting identity");
    for (Credential probe : liveMap.keySet()) {
      assertSame(
          liveMap.get(probe), settledMap.get(probe),
          "boxed total for " + probe + " must be the live instance");
    }
  }

  @Test
  void theSharedSeedHoldsTheLiveInstances() {
    LedgerState live = new LedgerState();
    seed(live);
    LedgerState settled = new LedgerState();
    // Like production: the settled tracker first seeds from the same snapshot, then replaces
    // its maps with the live tracker's instances.
    seed(settled);
    settled.shareCredentialMapsFrom(live);
    settled.internCredentialMapsAgainst(live);

    assertKeysShared(live.stakeDeposits(), settled.stakeDeposits());
    assertValuesShared(live.stakeDeposits(), settled.stakeDeposits());
    assertKeysShared(live.bootstrapStakeDeposits(), settled.bootstrapStakeDeposits());
    assertValuesShared(live.bootstrapStakeDeposits(), settled.bootstrapStakeDeposits());
    assertKeysShared(live.drepDeposits(), settled.drepDeposits());
    assertValuesShared(live.drepDeposits(), settled.drepDeposits());
    assertKeysShared(live.rewardBalancesView(), settled.rewardBalancesView());
    assertValuesShared(live.rewardBalancesView(), settled.rewardBalancesView());

    // Delegations: the stored keys are shared; the stored pool-id arrays are only observable
    // through the snapshot's defensive copies, so they are asserted content-equal.
    Map<Credential, byte[]> liveDelegations = live.snapshot().delegations();
    Map<Credential, byte[]> settledDelegations = settled.snapshot().delegations();
    assertKeysShared(liveDelegations, settledDelegations);
    for (Credential probe : liveDelegations.keySet()) {
      assertArrayEquals(
          liveDelegations.get(probe), settledDelegations.get(probe),
          "delegation target of " + probe + " must match");
    }

    // The registered-stake set shares its credential instances too.
    Set<Credential> liveRegistered = live.snapshot().registeredStake();
    Set<Credential> settledRegistered = settled.snapshot().registeredStake();
    assertEquals(liveRegistered, settledRegistered, "registered stake must match");
    for (Credential probe : liveRegistered) {
      assertSame(
          storedKey(liveRegistered, probe), storedKey(settledRegistered, probe),
          "registered credential " + probe + " must be the live instance");
    }
  }

  @Test
  void foldedEntriesReuseTheLiveInstances() {
    LedgerState live = new LedgerState();
    LedgerState control = new LedgerState();
    seed(live);
    seed(control);
    LedgerState settled = new LedgerState();
    seed(settled);
    settled.shareCredentialMapsFrom(live);
    settled.internCredentialMapsAgainst(live);

    // The live state folds first; settled and control fold the same content from fresh instances.
    Credential fresh = Credential.keyHash(filled(28, 0x40));
    TxStakeCerts registration =
        new TxStakeCerts(
            List.of(new PoolDelegation(fresh, filled(28, 0xB0))),
            List.of(fresh),
            List.of(), List.of(), List.of(),
            Map.of(fresh, 2_000_111L));
    TxStakeCerts drepRegistration =
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(), Map.of(), List.of(),
            List.of(), List.of(new DRepRegistration(drep(1), 600_001L)), List.of());
    live.applyStakeCerts(registration);
    live.applyStakeCerts(drepRegistration);
    Map<Credential, Long> credit = new HashMap<>();
    credit.put(stake(1), 500L);
    credit.put(stake(2), 700L);
    live.applyMir(MirMove.toRewards(true, credit));

    settled.applyStakeCerts(registration);
    settled.applyStakeCerts(drepRegistration);
    Map<Credential, Long> settledCredit = new HashMap<>();
    settledCredit.put(stake(1), 500L);
    settledCredit.put(stake(2), 700L);
    settled.applyMir(MirMove.toRewards(true, settledCredit));

    control.applyStakeCerts(registration);
    control.applyStakeCerts(drepRegistration);
    Map<Credential, Long> controlCredit = new HashMap<>();
    controlCredit.put(stake(1), 500L);
    controlCredit.put(stake(2), 700L);
    control.applyMir(MirMove.toRewards(true, controlCredit));

    // The values the settled state folded are the live state's instances ...
    assertSame(
        live.stakeDeposits().get(fresh), settled.stakeDeposits().get(fresh),
        "the folded registration deposit must be the live instance");
    assertSame(
        live.drepDeposits().get(drep(1)), settled.drepDeposits().get(drep(1)),
        "the folded DRep deposit must be the live instance");
    assertSame(
        live.rewardBalancesView().get(stake(1)), settled.rewardBalancesView().get(stake(1)),
        "the credited reward balance must be the live instance");
    assertSame(
        live.rewardBalancesView().get(stake(2)), settled.rewardBalancesView().get(stake(2)),
        "the credited reward balance must be the live instance");
    // ... while holding the same values as a state that folded everything itself.
    assertEquals(control.stakeDeposits(), settled.stakeDeposits());
    assertEquals(control.drepDeposits(), settled.drepDeposits());
    assertEquals(control.rewardBalancesView(), settled.rewardBalancesView());
    assertEquals(
        control.delegatedPool(fresh), settled.delegatedPool(fresh),
        "the folded delegation must match");
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(control.snapshot()),
        LedgerStateCheckpointCodec.encode(settled.snapshot()),
        "the folded checkpoint must stay byte for byte like an own fold");
  }
}
