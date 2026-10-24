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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.FutureStakePool;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * WS37 H2 + H3: a registration certificate for an ALREADY-registered pool is staged, not applied.
 *
 * <p>cardano-ledger {@code a8202cd7f3}. {@code EraRule "POOL"} is {@code Shelley.POOL} in every era
 * (Shelley through Dijkstra, e.g. {@code Dijkstra/Era.hs:302}). Its re-registration branch ({@code
 * Shelley/Rules/Pool.hs:277-306}) writes only {@code psFutureStakePoolParams} ({@code Map.insert},
 * so the newest re-registration wins), deletes the pool from {@code psRetiring}, and leaves {@code
 * psStakePools} alone. POOLREAP ({@code Shelley/Rules/PoolReap.hs:150-166}) copies the future row
 * onto the pool, keeping {@code spsDeposit} and {@code spsDelegators}. SNAP freezes {@code
 * psStakePools} only ({@code SnapShots.hs:447-448}).
 *
 * <p>The order of SNAP and POOLREAP differs by EPOCH rule:
 *
 * <ul>
 *   <li>Shelley–Babbage ({@code Shelley/Rules/Epoch.hs:157-162}) and Conway ({@code
 *       Conway/Rules/Epoch.hs:289-294}): SNAP, then POOLREAP. The mark frozen at the boundary right
 *       after a re-registration carries the OLD parameters and VRF. bean's {@link
 *       LeiosPrototype#W35} arm.
 *   <li>Dijkstra ({@code Dijkstra/Rules/Epoch.hs:166-168} POOLREAP, {@code :231-237} SNAP):
 *       POOLREAP, then SNAP. That mark already carries the new ones. bean's {@link
 *       LeiosPrototype#W42} arm.
 * </ul>
 *
 * <p>The leader VRF of an epoch is the mark's pool distribution ({@code SnapShots.hs:471-488}
 * {@code individualPoolStakeVrf = spssVrf}; {@code Conway/Rules/NewEpoch.hs:178} {@code nesPd =
 * ssStakeMarkPoolDistr (esSnapshots es0)}), so the header VRF-key binding follows the same timing.
 */
final class Regression_ws40_pool_reregistration_staged_until_poolreap {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] POOL = filled(28, 0xA4);
  private static final String POOL_HEX = HEX.formatHex(POOL);
  private static final byte[] VRF_OLD = filled(32, 0xB1);
  private static final byte[] VRF_SEEDED = filled(32, 0xB2);
  private static final byte[] VRF_NEW = filled(32, 0xB3);

  private static final Credential OWNER = cred(0x01);
  private static final Credential MEMBER = cred(0x02);
  private static final Credential REWARD = cred(0x03);

  private static final long PLEDGE = 7_000_000_000_000L;
  private static final long OWNER_STAKE = 7_000_000_000_000L;
  private static final long MEMBER_STAKE = 63_000_000_000_000L;

  /** In force before the re-registration: a 20% margin, so the member is paid. */
  private static final PoolParameters OLD = params(Ratio.of(1, 5), 34_000_000L);

  /** A pending row the bootstrap snapshot carries. */
  private static final PoolParameters SEEDED = params(Ratio.of(1, 2), 35_000_000L);

  /** The chain re-registration: margin 1, so the member is paid nothing. */
  private static final PoolParameters NEW = params(Ratio.of(1, 1), 36_000_000L);

  private static final long SEED_EPOCH = 100L;
  private static final long SLOT_COEFF_INVERSE = 20L;
  private static final long EPOCH_LENGTH = 432_000L;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static Credential cred(int b) {
    return new Credential(false, filled(28, b));
  }

  private static PoolParameters params(Ratio margin, long cost) {
    return new PoolParameters(PLEDGE, cost, margin, REWARD, List.of(OWNER), List.of());
  }

  /** One registered pool with OLD parameters and VRF, an owner and a member delegating to it. */
  private static LedgerState seeded(LeiosPrototype generation) {
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(generation);
    s.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    s.seedRegisteredStake(List.of(OWNER, MEMBER, REWARD));
    s.seedDelegations(Map.of(OWNER, POOL, MEMBER, POOL));
    s.seedIncrementalStakeByCredential(Map.of(OWNER, OWNER_STAKE, MEMBER, MEMBER_STAKE));
    s.seedPoolVrfKeys(Map.of(POOL_HEX, VRF_OLD));
    s.seedPoolParams(Map.of(POOL_HEX, OLD));
    s.seedCurrentPoolParams(Map.of(POOL_HEX, OLD));
    s.seedPoolDeposits(Map.of(POOL_HEX, 123_000_000L));
    s.seedPoolDeposit(500_000_000L);
    s.seedPots(new Pots(0L, 8_000_000_000_000_000L, 0L));
    s.seedRewardParams(new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500));
    return s;
  }

  /** The production path of a followed pool registration certificate. */
  private static void register(LedgerState s, byte[] vrf, PoolParameters params) {
    s.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(POOL, vrf, params)),
            List.of()));
  }

  private static LedgerState.Snapshot.Snapshots snapshotsOf(LedgerState s) {
    return s.snapshot().snapshots().orElseThrow();
  }

  private static PoolParameters markParams(LedgerState s) {
    return snapshotsOf(s).mark().poolParams().get(POOL_HEX);
  }

  private static byte[] markVrf(LedgerState s) {
    return snapshotsOf(s).mark().poolVrfs().get(POOL_HEX);
  }

  private static PoolParameters liveParams(LedgerState s) {
    return s.currentPoolParametersOf(POOL_HEX).orElseThrow();
  }

  private static byte[] liveVrf(LedgerState s) {
    return s.poolVrfKeyHash(POOL_HEX).orElseThrow();
  }

  /** The VRF key hash a header of this pool in {@code epoch} is bound to. */
  private static byte[] leaderVrf(LedgerState s, long epoch) {
    PoolDistribution pd = s.poolDistributionForEpoch(epoch).orElseThrow();
    for (PoolDistribution.PoolStake p : pd.pools()) {
      if (Arrays.equals(p.poolId(), POOL)) {
        return p.vrfKeyHash();
      }
    }
    throw new AssertionError("pool absent from the distribution of epoch " + epoch);
  }

  private static long memberReward(LedgerState s) {
    s.seedBlocksPrevEpoch(Map.of(POOL_HEX, 100L));
    return s.computeRewardUpdate(SLOT_COEFF_INVERSE, EPOCH_LENGTH, MAX_SUPPLY)
        .orElseThrow()
        .rewards()
        .getOrDefault(MEMBER, 0L);
  }

  @Test
  @DisplayName("(-) Conway: a margin change reaches the reward one boundary after POOLREAP")
  void conwayMarginChangeReachesTheRewardOneBoundaryLater() {
    LedgerState s = seeded(LeiosPrototype.NONE);
    register(s, VRF_OLD, NEW); // epoch 100

    assertEquals(
        OLD,
        liveParams(s),
        "Pool.hs:301-306: a re-registration leaves psStakePools alone until POOLREAP");

    s.tickEpoch(); // → 101: SNAP (mark 101), then POOLREAP activates NEW
    assertEquals(
        OLD.margin(),
        markParams(s).margin(),
        "Conway/Rules/Epoch.hs:289-294: SNAP runs before POOLREAP, so mark(101) is pre-activation");
    assertEquals(NEW, liveParams(s), "PoolReap.hs:150-166 activates the future row");

    s.tickEpoch(); // → 102: mark(102) is the first to carry NEW
    assertEquals(NEW.margin(), markParams(s).margin());

    s.tickEpoch(); // → 103: go = mark(101), the OLD margin
    assertTrue(
        memberReward(s) > 0,
        "the reward paid from go = mark(101) must use the OLD 20% margin (member paid)");

    s.tickEpoch(); // → 104: go = mark(102), the NEW margin
    assertEquals(0L, memberReward(s), "margin 1 pays the member nothing once mark(102) is go");
  }

  @Test
  @DisplayName("(+) Dijkstra: POOLREAP before SNAP, so the activating boundary's mark has it")
  void dijkstraMarginChangeIsFrozenAtTheActivatingBoundary() {
    LedgerState s = seeded(LeiosPrototype.W42);
    register(s, VRF_OLD, NEW); // epoch 100
    assertEquals(OLD, liveParams(s), "still staged within the epoch");

    s.tickEpoch(); // → 101: POOLREAP, then SNAP
    assertEquals(
        NEW.margin(),
        markParams(s).margin(),
        "Dijkstra/Rules/Epoch.hs:166-168 then :231-237: mark(101) is post-activation");

    s.tickEpoch(); // → 102
    s.tickEpoch(); // → 103: go = mark(101), the NEW margin
    assertEquals(0L, memberReward(s));
  }

  @Test
  @DisplayName("(-) Conway: a VRF rotation binds headers from epoch E+3, not E+2")
  void conwayVrfRotationBindsFromTheUpstreamEpoch() {
    LedgerState s = seeded(LeiosPrototype.NONE);
    s.tickEpoch(); // → 101: mark(101) carries VRF_OLD
    register(s, VRF_NEW, OLD); // re-registration in E = 101 rotates the VRF only

    assertArrayEquals(VRF_OLD, liveVrf(s), "the live VRF is unchanged until POOLREAP");
    assertArrayEquals(VRF_OLD, leaderVrf(s, 102));

    s.tickEpoch(); // → 102: SNAP freezes VRF_OLD into mark(102), POOLREAP activates VRF_NEW
    assertArrayEquals(VRF_NEW, liveVrf(s));
    assertArrayEquals(
        VRF_OLD,
        leaderVrf(s, 103),
        "epoch E+2 = 103 headers are bound to the OLD VRF (nesPd = mark frozen before POOLREAP)");
    assertArrayEquals(VRF_OLD, markVrf(s));

    s.tickEpoch(); // → 103
    assertArrayEquals(VRF_OLD, leaderVrf(s, 103));
    assertArrayEquals(VRF_NEW, leaderVrf(s, 104), "E+3 = 104 is the first NEW-VRF epoch");

    s.tickEpoch(); // → 104
    assertArrayEquals(VRF_NEW, leaderVrf(s, 104));
  }

  @Test
  @DisplayName("(+) Dijkstra: a VRF rotation binds headers from epoch E+2")
  void dijkstraVrfRotationBindsOneEpochEarlier() {
    LedgerState s = seeded(LeiosPrototype.W42);
    s.tickEpoch(); // → 101
    register(s, VRF_NEW, OLD);
    assertArrayEquals(VRF_OLD, liveVrf(s), "staged within the epoch");

    s.tickEpoch(); // → 102: POOLREAP activates VRF_NEW, then SNAP freezes it into mark(102)
    assertArrayEquals(VRF_OLD, leaderVrf(s, 102));
    assertArrayEquals(VRF_NEW, leaderVrf(s, 103), "E+2 = 103 is the first NEW-VRF epoch");
  }

  @Test
  @DisplayName("(-) a chain re-registration supersedes a snapshot-seeded pending row")
  void chainReRegistrationSupersedesTheSeededPendingRow() {
    LedgerState s = seeded(LeiosPrototype.NONE);
    s.seedFutureStakePools(Map.of(POOL_HEX, new FutureStakePool(VRF_SEEDED, SEEDED)));
    register(s, VRF_NEW, NEW); // after the snapshot point, before the boundary

    assertEquals(
        Map.of(POOL_HEX, NEW),
        futureParams(s),
        "Pool.hs:303-304 Map.insert: the newest re-registration replaces the pending row");

    s.tickEpoch(); // → 101: SNAP (pre-activation), then POOLREAP activates the NEWEST row
    assertEquals(OLD, markParams(s), "Conway SNAP still freezes the pre-activation parameters");
    assertArrayEquals(VRF_OLD, markVrf(s));
    assertEquals(NEW, liveParams(s), "the seeded row must not overwrite the newer chain row");
    assertArrayEquals(VRF_NEW, liveVrf(s));
    assertEquals(Map.of(), futureParams(s), "POOLREAP empties psFutureStakePoolParams");
    assertEquals(
        123_000_000L,
        s.snapshot().poolDeposits().get(POOL_HEX),
        "PoolReap.hs:158-159 keeps spsDeposit across activation");

    s.tickEpoch(); // → 102
    assertEquals(NEW, markParams(s), "mark(102) carries the chain row, never the seeded one");
    assertArrayEquals(VRF_NEW, markVrf(s));
    assertEquals(
        MEMBER_STAKE + OWNER_STAKE,
        snapshotsOf(s).mark().stakeByPool().get(POOL_HEX),
        "PoolReap.hs:160 keeps spsDelegators: both delegators are still frozen with the pool");
  }

  @Test
  @DisplayName("(+) newest wins within an epoch, and a rollback restores the pending row")
  void newestWinsAndRollbackRestoresThePendingRow() {
    LedgerState s = seeded(LeiosPrototype.NONE);
    s.enableJournal(10);
    s.beginBlock(new LedgerPoint(10, filled(32, 0x10)));
    register(s, VRF_SEEDED, SEEDED);
    s.commitBlock();
    s.beginBlock(new LedgerPoint(20, filled(32, 0x20)));
    register(s, VRF_NEW, NEW);
    s.commitBlock();
    assertEquals(Map.of(POOL_HEX, NEW), futureParams(s), "the newest re-registration wins");

    s.rollbackTo(new LedgerPoint(10, filled(32, 0x10)));
    assertEquals(Map.of(POOL_HEX, SEEDED), futureParams(s), "the rollback restores the prior row");
    assertEquals(OLD, liveParams(s));

    s.rollbackTo(new LedgerPoint(0, filled(32, 0x00)));
    assertEquals(Map.of(), futureParams(s), "and a deeper one removes it");
    assertArrayEquals(VRF_OLD, liveVrf(s));
  }

  @Test
  @DisplayName("(-) a staged re-registration survives a checkpoint and activates after restore")
  void aStagedReRegistrationSurvivesTheCheckpoint() {
    LedgerState s = seeded(LeiosPrototype.NONE);
    register(s, VRF_NEW, NEW);

    LedgerState restored = new LedgerState();
    restored.setLeiosPrototype(LeiosPrototype.NONE);
    restored.restore(
        LedgerStateCheckpointCodec.decode(LedgerStateCheckpointCodec.encode(s.snapshot())));
    assertEquals(Map.of(POOL_HEX, NEW), futureParams(restored));
    assertEquals(OLD, liveParams(restored));

    restored.tickEpoch();
    assertEquals(OLD, markParams(restored), "Conway SNAP freezes the pre-activation parameters");
    assertEquals(NEW, liveParams(restored));
    assertArrayEquals(VRF_NEW, liveVrf(restored));
  }

  private static Map<String, PoolParameters> futureParams(LedgerState s) {
    Map<String, FutureStakePool> future = s.snapshot().futureStakePools();
    java.util.Map<String, PoolParameters> out = new java.util.HashMap<>();
    future.forEach((k, v) -> out.put(k, v.params()));
    return out;
  }
}
