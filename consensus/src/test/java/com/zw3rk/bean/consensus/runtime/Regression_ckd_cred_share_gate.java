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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.MirMove;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * CKD-cred share gate ({@link LedgerStateTracker#shareIncrementalStakeWith}).
 *
 * <p>T3 (gate refusal): once the live tracker has folded a block, the share must be refused and
 * the settled state's six credential maps left exactly as seeded — the caller then seeds settled
 * from the UTxO and the snapshot itself.
 *
 * <p>C2 (fail closed): when both trackers are still at the seed point but their six credential
 * maps differ (a future seed-path change), the share must likewise return {@code false} with
 * nothing shared — never overwrite the settled payload with live's. That mismatch case FAILS on
 * the pre-fix tree (which shares on the "live has not folded" gate alone).
 */
final class Regression_ckd_cred_share_gate {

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

  /**
   * A Dijkstra (Leios) ranking block wrapping the given raw tx bodies — the same envelope {@link
   * LedgerStateTrackerTest} folds. With zero bodies the block parses but folds nothing, so the
   * live maps still match the seed while the live tracker has a point.
   */
  private static byte[] dijkstraBlock(long slot, byte[] issuerVkey, byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1)
            .writeUInt(slot)
            .writeNull()
            .writeBytes(issuerVkey)
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33))
            .writeBytes(filled(80, 0x44))
            .writeUInt(0)
            .writeBytes(filled(32, 0x00))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(filled(448, 0x77))
            .toByteArray();
    CborWriter txSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      txSeg.writeEncoded(b);
    }
    CborWriter witSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      witSeg.writeMapHeader(0);
    }
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(7)
        .writeEncoded(header)
        .writeEncoded(txSeg.toByteArray())
        .writeEncoded(witSeg.toByteArray())
        .writeEncoded(emptyMap)
        .writeEncoded(emptyArray)
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  /** A detached snapshot of a settled candidate's six credential maps plus its checkpoint bytes. */
  private record SettledSeed(
      Map<Credential, Long> stakeDeposits,
      Map<Credential, Long> bootstrapStakeDeposits,
      Map<Credential, Long> drepDeposits,
      Map<Credential, Long> rewardBalances,
      Set<Credential> registeredStake,
      Map<Credential, byte[]> delegations,
      byte[] checkpoint) {}

  private static SettledSeed capture(LedgerState settled) {
    Map<Credential, byte[]> delegations = new HashMap<>();
    settled.snapshot().delegations().forEach((k, v) -> delegations.put(k, v.clone()));
    return new SettledSeed(
        settled.stakeDeposits(),
        settled.bootstrapStakeDeposits(),
        settled.drepDeposits(),
        settled.rewardBalancesView(),
        new HashSet<>(settled.snapshot().registeredStake()),
        delegations,
        LedgerStateCheckpointCodec.encode(settled.snapshot()));
  }

  private static void assertSettledUnchanged(SettledSeed before, LedgerState settled) {
    assertEquals(before.stakeDeposits(), settled.stakeDeposits(), "stake deposits must be as seeded");
    assertEquals(
        before.bootstrapStakeDeposits(), settled.bootstrapStakeDeposits(),
        "bootstrap deposits must be as seeded");
    assertEquals(before.drepDeposits(), settled.drepDeposits(), "DRep deposits must be as seeded");
    assertEquals(
        before.rewardBalances(), settled.rewardBalancesView(), "reward balances must be as seeded");
    assertEquals(
        before.registeredStake(), settled.snapshot().registeredStake(),
        "registered stake must be as seeded");
    Map<Credential, byte[]> after = settled.snapshot().delegations();
    assertEquals(before.delegations().keySet(), after.keySet(), "delegation keys must be as seeded");
    for (Credential k : before.delegations().keySet()) {
      assertArrayEquals(before.delegations().get(k), after.get(k),
          "delegation target of " + k + " must be as seeded");
    }
    assertArrayEquals(
        before.checkpoint(), LedgerStateCheckpointCodec.encode(settled.snapshot()),
        "the settled checkpoint must be byte for byte as seeded");
  }

  @Test
  void refusesOnceLiveHasFolded() {
    LedgerState liveState = new LedgerState();
    seed(liveState);
    LedgerState settled = new LedgerState();
    seed(settled);
    SettledSeed before = capture(settled);

    LedgerStateTracker live = new LedgerStateTracker(liveState);
    // An empty block: parses and advances the live point, but folds nothing, so the six maps
    // still match the seed and only the "live has folded" gate can refuse.
    live.applyBlock(
        new LedgerPoint(100L, filled(32, 0xD0)), dijkstraBlock(100L, filled(32, 0xC0)));

    assertFalse(
        live.shareIncrementalStakeWith(settled),
        "T3: the share must be refused once the live tracker has folded a block");
    assertSettledUnchanged(before, settled);
  }

  @Test
  void refusesOnSeedMismatchSharingNothing() {
    LedgerState liveState = new LedgerState();
    seed(liveState);
    // Same seed point, but live's reward balances moved: the "same seed" precondition is
    // unverified by anything but the content check.
    liveState.applyMir(MirMove.toRewards(true, Map.of(stake(0), 1L)));
    LedgerState settled = new LedgerState();
    seed(settled);
    SettledSeed before = capture(settled);

    LedgerStateTracker live = new LedgerStateTracker(liveState);

    assertFalse(
        live.shareIncrementalStakeWith(settled),
        "C2: differing seeds must fail closed — return false with nothing shared");
    assertSettledUnchanged(before, settled);
  }

  @Test
  void sharesOnIdenticalSeed() {
    LedgerState liveState = new LedgerState();
    seed(liveState);
    LedgerState settled = new LedgerState();
    seed(settled);

    assertTrue(
        new LedgerStateTracker(liveState).shareIncrementalStakeWith(settled),
        "identical seeds must still share");
    assertEquals(
        liveState.stakeDeposits(), settled.stakeDeposits(), "stake deposits must match live");
    assertEquals(
        liveState.rewardBalancesView(), settled.rewardBalancesView(), "rewards must match live");
  }
}
