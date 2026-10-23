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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.FutureStakePool;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * X52: a snapshot seed must not keep a pool the snapshot's own pool state has already reaped.
 *
 * <p>The snapshot's {@code nesPd} can list such a pool. cardano-ledger {@code a8202cd7f3} sets
 * {@code nesPd = ssStakeMarkPoolDistr (esSnapshots es0)} ({@code Conway/Rules/NewEpoch.hs:178}),
 * the pool distribution of the mark frozen one boundary earlier. That mark was frozen by SNAP
 * before POOLREAP ({@code Conway/Rules/Epoch.hs:290} SNAP, {@code :293} POOLREAP) and keeps every
 * pool that still had delegators ({@code State/SnapShots.hs:471-475}). POOLREAP then removed the
 * pool from {@code psStakePools} ({@code Shelley/Rules/PoolReap.hs:172,222}). So a pool reaped at
 * either of the last two boundaries is in {@code nesPd} and not in {@code psStakePools}. The
 * mainnet snapshot of epoch 643 has four such pools.
 *
 * <p>The POOL rule decides new versus re-registration by membership of {@code psStakePools} alone
 * ({@code Shelley/Rules/Pool.hs:262}). A pool absent from it registers anew ({@code :263-276}): it
 * enters {@code psStakePools} now, with the {@code ppPoolDeposit} in force as its deposit, and the
 * transaction pays that deposit ({@code Shelley/TxCert.hs:618-630}). Only a pool present in it is a
 * re-registration ({@code :277-306}): its parameters go to {@code psFutureStakePoolParams} and the
 * deposit does not change. The relays' revision (cardano-ledger-conway-1.22.1.0) has the same rule
 * at {@code Pool.hs:266-310}, {@code PoolReap.hs:173,223}, {@code NewEpoch.hs:182}, {@code
 * Epoch.hs:293,296}, {@code SnapShots.hs:449-453} and {@code TxCert.hs:614-626}.
 *
 * <p>The seed calls run in the order of the production snapshot seeds ({@code
 * LedgerAccountingSnapshotSeed.fromSnapshot}, {@code SnapshotLedgerStateFactory}): {@code nesPd},
 * then {@code psStakePools}' VRF keys, then the {@code go} rows, then {@code psStakePools}' current
 * parameters.
 */
final class Regression_x52_a_pool_reaped_before_the_snapshot_registers_anew {

  private static final HexFormat HEX = HexFormat.of();

  /** Registered at the snapshot point, with delegators: in {@code nesPd} and in psStakePools. */
  private static final byte[] LIVE = filled(28, 0xA1);

  private static final String LIVE_HEX = HEX.formatHex(LIVE);
  private static final byte[] VRF_LIVE = filled(32, 0xB1);

  /** Reaped at the snapshot's boundary: in {@code nesPd} and the {@code go} rows only. */
  private static final byte[] REAPED = filled(28, 0xA2);

  private static final String REAPED_HEX = HEX.formatHex(REAPED);
  private static final byte[] VRF_REAPED = filled(32, 0xB2);

  /** Registered at the snapshot point with no delegators: in psStakePools, not in {@code nesPd}. */
  private static final byte[] IDLE = filled(28, 0xA3);

  private static final String IDLE_HEX = HEX.formatHex(IDLE);
  private static final byte[] VRF_IDLE = filled(32, 0xB3);

  private static final byte[] VRF_NEW = filled(32, 0xB4);

  private static final Credential REWARD = new Credential(false, filled(28, 0x03));
  private static final Credential OWNER = new Credential(false, filled(28, 0x01));

  /** The {@code go} rows: two epochs stale. */
  private static final PoolParameters GO_LIVE = params(Ratio.of(1, 50), 340_000_000L);

  private static final PoolParameters GO_REAPED = params(Ratio.of(1, 20), 340_000_000L);

  /** psStakePools' current row of the live pool. */
  private static final PoolParameters CURRENT_LIVE = params(Ratio.of(1, 25), 170_000_000L);

  private static final PoolParameters CURRENT_IDLE = params(Ratio.of(1, 10), 170_000_000L);

  /** The parameters a certificate after the snapshot point registers. */
  private static final PoolParameters NEW = params(Ratio.of(3, 100), 170_000_000L);

  private static final long SEED_EPOCH = 643L;
  private static final long LIVE_DEPOSIT = 123_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static PoolParameters params(Ratio margin, long cost) {
    return new PoolParameters(10_000_000_000L, cost, margin, REWARD, List.of(OWNER), List.of());
  }

  /** A state seeded from a snapshot whose {@code nesPd} still lists the reaped pool. */
  private static LedgerState seededFromTheSnapshot() {
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.NONE);
    s.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    s.seedPoolVrf(
        new PoolDistribution(
            List.of(
                new PoolDistribution.PoolStake(LIVE, VRF_LIVE, 3L, 4L, 3_000_000L),
                new PoolDistribution.PoolStake(REAPED, VRF_REAPED, 1L, 4L, 1_000_000L)),
            4_000_000L));
    s.seedPoolVrfKeys(Map.of(LIVE_HEX, VRF_LIVE, IDLE_HEX, VRF_IDLE));
    s.seedPoolParams(Map.of(LIVE_HEX, GO_LIVE, REAPED_HEX, GO_REAPED));
    s.seedCurrentPoolParams(Map.of(LIVE_HEX, CURRENT_LIVE, IDLE_HEX, CURRENT_IDLE));
    s.seedPoolDeposits(Map.of(LIVE_HEX, LIVE_DEPOSIT, IDLE_HEX, LIVE_DEPOSIT));
    s.seedPoolDeposit(POOL_DEPOSIT);
    return s;
  }

  /** The production path of a followed pool registration certificate. */
  private static void register(LedgerState s, byte[] pool, byte[] vrf, PoolParameters params) {
    s.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(pool, vrf, params)),
            List.of()));
  }

  private static Map<String, PoolParameters> futureParams(LedgerState s) {
    Map<String, FutureStakePool> future = s.snapshot().futureStakePools();
    Map<String, PoolParameters> out = new HashMap<>();
    future.forEach((k, v) -> out.put(k, v.params()));
    return out;
  }

  @Test
  @DisplayName("(-) a pool reaped before the snapshot point is not registered after the seed")
  void aReapedPoolIsNotRegisteredAfterTheSeed() {
    LedgerState s = seededFromTheSnapshot();

    assertFalse(
        s.isPoolRegistered(REAPED_HEX),
        "PoolReap.hs:222 removed it from psStakePools; nesPd listing it does not register it");
    assertFalse(s.registeredPoolIds().contains(REAPED_HEX));
    assertEquals(
        Optional.empty(),
        s.poolParametersOf(REAPED_HEX),
        "a reaped pool keeps no live parameters, not even its go row");
    assertEquals(Optional.empty(), s.currentPoolParametersOf(REAPED_HEX));
    assertEquals(
        Optional.empty(),
        s.poolVrfKeyHashOwner(HEX.formatHex(VRF_REAPED), IDLE_HEX),
        "PoolReap.hs:224-226 drops a reaped pool's VRF key hash from psVRFKeyHashes");
  }

  @Test
  @DisplayName("(-) its registration after the snapshot point is a new registration, with deposit")
  void itsRegistrationIsNewWithADeposit() {
    LedgerState s = seededFromTheSnapshot();
    register(s, REAPED, VRF_NEW, NEW); // epoch 643, after the snapshot point

    assertEquals(
        Map.of(),
        futureParams(s),
        "Pool.hs:262-276: a pool absent from psStakePools is not staged as a re-registration");
    assertTrue(s.isPoolRegistered(REAPED_HEX));
    assertEquals(NEW, s.currentPoolParametersOf(REAPED_HEX).orElseThrow(), "in force now");
    assertEquals(NEW, s.poolParametersOf(REAPED_HEX).orElseThrow());
    assertArrayEquals(VRF_NEW, s.poolVrfKeyHash(REAPED_HEX).orElseThrow());
    assertEquals(
        POOL_DEPOSIT,
        s.snapshot().poolDeposits().get(REAPED_HEX),
        "Pool.hs:274-275 mkStakePoolState (pp ^. ppPoolDepositCompactL): the deposit is recorded");
    assertEquals(
        Optional.of(SEED_EPOCH),
        s.leiosKeyStampFor(REAPED_HEX, SEED_EPOCH + 1),
        "a new registration takes effect in the current epoch");

    s.tickEpoch(); // → 644: Conway SNAP freezes psStakePools, which holds the new pool
    LedgerState.Snapshot.Snapshots frozen = s.snapshot().snapshots().orElseThrow();
    assertEquals(NEW, frozen.mark().poolParams().get(REAPED_HEX));
    assertArrayEquals(VRF_NEW, frozen.mark().poolVrfs().get(REAPED_HEX));
  }

  @Test
  @DisplayName("(+) a pool registered at the snapshot point still re-registers into the future map")
  void aRegisteredPoolStillReRegistersIntoTheFutureMap() {
    LedgerState s = seededFromTheSnapshot();

    assertTrue(s.isPoolRegistered(LIVE_HEX));
    assertTrue(s.isPoolRegistered(IDLE_HEX), "psStakePools registers a pool with no delegators");
    assertArrayEquals(VRF_LIVE, s.poolVrfKeyHash(LIVE_HEX).orElseThrow());
    assertArrayEquals(VRF_IDLE, s.poolVrfKeyHash(IDLE_HEX).orElseThrow());
    assertEquals(GO_LIVE, s.poolParametersOf(LIVE_HEX).orElseThrow(), "the go row is kept");
    assertEquals(CURRENT_LIVE, s.currentPoolParametersOf(LIVE_HEX).orElseThrow());

    register(s, LIVE, VRF_LIVE, NEW);
    assertEquals(
        Map.of(LIVE_HEX, NEW),
        futureParams(s),
        "Pool.hs:277-306: a pool in psStakePools re-registers into psFutureStakePoolParams");
    assertEquals(CURRENT_LIVE, s.currentPoolParametersOf(LIVE_HEX).orElseThrow());
    assertEquals(
        LIVE_DEPOSIT,
        s.snapshot().poolDeposits().get(LIVE_HEX),
        "Pool.hs:300: the deposit does not change on a re-registration");

    s.tickEpoch(); // → 644: SNAP (pre-activation), then POOLREAP activates the future row
    assertEquals(
        CURRENT_LIVE, s.snapshot().snapshots().orElseThrow().mark().poolParams().get(LIVE_HEX));
    assertEquals(NEW, s.currentPoolParametersOf(LIVE_HEX).orElseThrow());
  }
}
