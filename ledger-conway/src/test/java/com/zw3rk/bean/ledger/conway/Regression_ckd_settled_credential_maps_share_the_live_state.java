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

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.DRepRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.MirMove;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CKD-cred (owner decision 2026-11-24, "share the settled credential maps"). With the ledger
 * checkpoint on, the settled checkpointer's tracker seeded its credential-keyed accounting maps
 * (delegations, registered stake, stake deposits, bootstrap stake deposits, DRep deposits, reward
 * balances) from the decoded snapshot while the live tracker holds the same content. The settled
 * state now starts as a sharing copy of the live state's maps and reuses the live entries for the
 * certificates and rewards it folds later. Only instance identity may change: the folded state,
 * and its checkpoint encoding, must equal a state that seeded and folded everything itself.
 *
 * <p>Mirrors {@link Regression_ckd_settled_stake_shares_the_live_index}: live and control seed
 * identically, the settled state shares from live, the live state runs ahead, and settled and
 * control fold the same content. (The incremental stake needs no UTxO here: the snapshot — and
 * hence the checkpoint — carries every map asserted here but omits the per-output index.)
 */
final class Regression_ckd_settled_credential_maps_share_the_live_state {

  private static final int STAKE_CREDS = 12;
  private static final int BOOT_CREDS = 3;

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

  private static byte[] poolA() {
    return filled(28, 0xA0);
  }

  private static byte[] poolB() {
    return filled(28, 0xB0);
  }

  /** The same seed for every state: registrations with explicit deposits, delegations, and all. */
  private static void seed(LedgerState s) {
    s.seedPots(new Pots(1_000_000_000L, 10_000_000_000L, 0L));
    List<Credential> regs = new ArrayList<>();
    Map<Credential, Long> deposits = new HashMap<>();
    for (int i = 0; i < STAKE_CREDS; i++) {
      Credential c = stake(i);
      regs.add(c);
      deposits.put(c, 2_000_000L + i);
    }
    for (int i = 0; i < BOOT_CREDS; i++) {
      Credential c = boot(i);
      regs.add(c);
      deposits.put(c, 2_000_100L + i);
    }
    s.applyStakeCerts(new TxStakeCerts(List.of(), regs, List.of(), List.of(), List.of(), deposits));
    List<PoolDelegation> delegations = new ArrayList<>();
    for (int i = 0; i < STAKE_CREDS; i++) {
      delegations.add(new PoolDelegation(stake(i), i % 2 == 0 ? poolA() : poolB()));
    }
    s.applyStakeCerts(new TxStakeCerts(delegations, List.of(), List.of(), List.of(), List.of()));
    Map<Credential, Long> bootDeposits = new HashMap<>();
    for (int i = 0; i < BOOT_CREDS; i++) {
      bootDeposits.put(boot(i), 500_000L + i);
    }
    s.seedStakeDeposits(bootDeposits);
    s.seedDRepDeposits(Map.of(drep(0), 500_000L, drep(1), 600_000L));
    Map<Credential, Long> rewards = new HashMap<>();
    for (int i = 0; i < STAKE_CREDS; i++) {
      rewards.put(stake(i), 1_000L + i);
    }
    rewards.put(boot(0), 42L);
    s.seedRewards(rewards);
  }

  /**
   * One post-boot fold, built fresh on every call so each state folds equal but distinct
   * instances. Round 0 re-delegates, registers (stake + DRep) and credits rewards; round 1
   * deregisters, delegates a pre-snapshot credential and credits again.
   */
  private static void foldPostBoot(LedgerState s, int round) {
    if (round == 0) {
      s.applyStakeCerts(
          new TxStakeCerts(
              List.of(new PoolDelegation(stake(0), poolB())), List.of(), List.of(), List.of(),
              List.of()));
      Credential fresh = Credential.keyHash(filled(28, 0x40));
      s.applyStakeCerts(
          new TxStakeCerts(
              List.of(new PoolDelegation(fresh, poolA())),
              List.of(fresh),
              List.of(),
              List.of(),
              List.of(),
              Map.of(fresh, 2_000_111L)));
      s.applyStakeCerts(
          new TxStakeCerts(
              List.of(), List.of(), List.of(), List.of(), List.of(), Map.of(), List.of(),
              List.of(), List.of(new DRepRegistration(drep(2), 500_002L)), List.of()));
      Map<Credential, Long> credit = new HashMap<>();
      credit.put(stake(1), 500L);
      credit.put(stake(2), 700L);
      s.applyMir(MirMove.toRewards(true, credit));
    } else {
      s.applyStakeCerts(
          new TxStakeCerts(
              List.of(), List.of(), List.of(stake(11)), List.of(),
              List.of()));
      s.applyStakeCerts(
          new TxStakeCerts(
              List.of(new PoolDelegation(boot(1), poolA())), List.of(), List.of(), List.of(),
              List.of()));
      s.applyMir(MirMove.toRewards(true, Map.of(stake(1), 100L)));
    }
  }

  /** Delegation maps compare by content: {@code byte[]} values never implement value equality. */
  private static void assertDelegationsEqual(LedgerState expected, LedgerState actual) {
    Map<Credential, byte[]> a = expected.snapshot().delegations();
    Map<Credential, byte[]> b = actual.snapshot().delegations();
    assertEquals(a.keySet(), b.keySet(), "delegation key sets must match");
    for (Credential k : a.keySet()) {
      assertArrayEquals(a.get(k), b.get(k), "delegation target of " + k + " must match");
    }
  }

  private static void assertCredentialMapsEqual(LedgerState expected, LedgerState actual) {
    assertEquals(expected.stakeDeposits(), actual.stakeDeposits(), "stake deposits must match");
    assertEquals(
        expected.bootstrapStakeDeposits(), actual.bootstrapStakeDeposits(),
        "bootstrap stake deposits must match");
    assertEquals(expected.drepDeposits(), actual.drepDeposits(), "DRep deposits must match");
    assertEquals(
        expected.rewardBalancesView(), actual.rewardBalancesView(), "reward balances must match");
    assertEquals(
        expected.snapshot().registeredStake(), actual.snapshot().registeredStake(),
        "registered stake must match");
    assertDelegationsEqual(expected, actual);
  }

  @Test
  void aSharingSeedFoldsToTheStateAndCheckpointOfAnOwnSeed() {
    LedgerState live = new LedgerState();
    LedgerState control = new LedgerState();
    seed(live);
    seed(control);
    LedgerState settled = new LedgerState();
    // Like production: the settled tracker first seeds from the same snapshot (pots included —
    // MIR and withdrawals need them), then replaces its maps with the live tracker's instances.
    seed(settled);
    settled.shareCredentialMapsFrom(live);
    settled.internCredentialMapsAgainst(live);

    assertCredentialMapsEqual(control, settled);
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(control.snapshot()),
        LedgerStateCheckpointCodec.encode(settled.snapshot()),
        "the shared seed must checkpoint byte for byte like an own seed");

    for (int round = 0; round < 2; round++) {
      // The live state runs ahead (the settled one folds k blocks later); settled and control
      // then fold the same content.
      foldPostBoot(live, round);
      foldPostBoot(settled, round);
      foldPostBoot(control, round);
      assertCredentialMapsEqual(control, settled);
      assertArrayEquals(
          LedgerStateCheckpointCodec.encode(control.snapshot()),
          LedgerStateCheckpointCodec.encode(settled.snapshot()),
          "round " + round + ": the checkpoint must stay byte for byte like an own fold");
    }
  }
}
