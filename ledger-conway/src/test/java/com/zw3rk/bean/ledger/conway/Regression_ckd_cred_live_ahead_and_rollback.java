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
import static org.junit.jupiter.api.Assertions.assertNotSame;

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
 * CKD-cred negatives: the settled tracker's shared credential maps must never observe a
 * live-only value.
 *
 * <p>T1 (live ahead): the live state folds rounds 0 AND 1 while the settled state folds round 0
 * only. Settled must equal a control that folded round 0, and where the values differ the settled
 * box must NOT be the live instance (the aliasing test: a live mutation must not leak into
 * settled, the fallback box must be taken instead).
 *
 * <p>T2 (live rollback): a live reorg — of a block settled already folded, and of one settled
 * never folded — must leave the settled state (and its checkpoint bytes) exactly as a control
 * that never saw the rolled-back block.
 */
final class Regression_ckd_cred_live_ahead_and_rollback {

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

  private static LedgerPoint pt(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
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

  private static void assertCheckpointBytesEqual(LedgerState expected, LedgerState actual,
      String what) {
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(expected.snapshot()),
        LedgerStateCheckpointCodec.encode(actual.snapshot()),
        what);
  }

  @Test
  void liveAheadDoesNotLeakIntoSettled() {
    LedgerState live = new LedgerState();
    LedgerState control = new LedgerState();
    seed(live);
    seed(control);
    LedgerState settled = new LedgerState();
    seed(settled);
    settled.shareCredentialMapsFrom(live);
    settled.internCredentialMapsAgainst(live);

    // The live state runs ahead: rounds 0 AND 1. Settled and control fold round 0 only.
    foldPostBoot(live, 0);
    foldPostBoot(live, 1);
    foldPostBoot(control, 0);
    foldPostBoot(settled, 0);

    // Settled must read as the control, not as live ...
    assertCredentialMapsEqual(control, settled);
    assertCheckpointBytesEqual(control, settled,
        "settled must checkpoint like a round-0-only fold, not like live-ahead");
    // ... and where live moved away, settled holds a box of its own. stake(1): seed 1001,
    // round 0 credits 500 (settled: 1501), round 1 credits 100 more (live: 1601).
    assertEquals(1501L, settled.rewardBalancesView().get(stake(1)));
    assertEquals(1601L, live.rewardBalancesView().get(stake(1)));
    assertNotSame(
        live.rewardBalancesView().get(stake(1)), settled.rewardBalancesView().get(stake(1)),
        "the diverged reward box must be settled's own, never the live instance");

    // Settled catching up to round 1 rejoins the control exactly.
    foldPostBoot(control, 1);
    foldPostBoot(settled, 1);
    assertCredentialMapsEqual(control, settled);
    assertCheckpointBytesEqual(control, settled,
        "round 1: the caught-up checkpoint must stay byte for byte like an own fold");
  }

  @Test
  void liveRollbackOfAFoldedBlockLeavesSettledUnchanged() {
    LedgerState live = new LedgerState();
    LedgerState control = new LedgerState();
    LedgerState seedRef = new LedgerState();
    seed(live);
    seed(control);
    seed(seedRef);
    LedgerState settled = new LedgerState();
    seed(settled);
    settled.shareCredentialMapsFrom(live);
    settled.internCredentialMapsAgainst(live);

    // Both folds see round 0; then live drops it again.
    foldPostBoot(settled, 0);
    foldPostBoot(control, 0);
    live.enableJournal(10);
    live.beginBlock(pt(1));
    foldPostBoot(live, 0);
    live.commitBlock();
    live.rollbackTo(pt(0));

    // Settled is exactly the control (values and bytes); live is back at its seed.
    assertCredentialMapsEqual(control, settled);
    assertCheckpointBytesEqual(control, settled,
        "a live rollback of a folded block must not touch the settled payload");
    assertCredentialMapsEqual(seedRef, live);
    assertCheckpointBytesEqual(seedRef, live, "live must be back at its seed after the rollback");
  }

  @Test
  void liveRollbackOfAnUnsettledBlockLeavesSettledUnchanged() {
    LedgerState live = new LedgerState();
    LedgerState control = new LedgerState();
    LedgerState seedRef = new LedgerState();
    seed(live);
    seed(control);
    seed(seedRef);
    LedgerState settled = new LedgerState();
    seed(settled);
    settled.shareCredentialMapsFrom(live);
    settled.internCredentialMapsAgainst(live);

    // Live folds round 0 and rolls it back before settled ever sees it; settled and control
    // then fold round 1 (applicable on the seed: stake(11) is registered, boot(1) seeded).
    live.enableJournal(10);
    live.beginBlock(pt(1));
    foldPostBoot(live, 0);
    live.commitBlock();
    live.rollbackTo(pt(0));
    foldPostBoot(settled, 1);
    foldPostBoot(control, 1);

    assertCredentialMapsEqual(control, settled);
    assertCheckpointBytesEqual(control, settled,
        "a live-only block dropped by a rollback must never reach the settled payload");
    assertCredentialMapsEqual(seedRef, live);
    assertCheckpointBytesEqual(seedRef, live, "live must be back at its seed after the rollback");
  }
}
