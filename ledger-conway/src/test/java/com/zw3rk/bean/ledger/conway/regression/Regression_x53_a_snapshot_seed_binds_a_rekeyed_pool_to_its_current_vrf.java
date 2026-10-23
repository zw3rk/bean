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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * X53: a snapshot seed registers a pool with the VRF key hash of its current {@code psStakePools}
 * entry, not the one its {@code nesPd} entry still carries.
 *
 * <p>The two differ for a pool whose VRF-changing re-registration took effect at one of the two
 * boundaries before the snapshot. cardano-ledger {@code a8202cd7f3}: the re-registration waits in
 * {@code psFutureStakePoolParams} ({@code Shelley/Rules/Pool.hs:301-306}); POOLREAP replaces the
 * pool's {@code psStakePools} row with it at the next boundary ({@code
 * Shelley/Rules/PoolReap.hs:150-166}) and drops the old VRF key hash from {@code psVRFKeyHashes}
 * ({@code :136-148,224-227}). SNAP runs before POOLREAP ({@code Conway/Rules/Epoch.hs:290,293}) and
 * takes each pool's VRF from {@code psStakePools} as it is then ({@code Shelley/Rules/Snap.hs:84},
 * {@code State/SnapShots.hs:215,447-448}); {@code nesPd} is the pool distribution of the mark
 * frozen one boundary back ({@code Conway/Rules/NewEpoch.hs:178}, {@code State/SnapShots.hs:480}).
 * So {@code nesPd} still names the old key while {@code psStakePools} names the new one, and the
 * next SNAP freezes the new one into the mark that governs leadership two epochs later. The relays'
 * revision (cardano-ledger-conway-1.22.1.0) has the same rule at {@code Pool.hs:305-310}, {@code
 * PoolReap.hs:137-149,151-167,225-228}, {@code Epoch.hs:293,296}, {@code Snap.hs:85}, {@code
 * SnapShots.hs:206,425-426,458} and {@code NewEpoch.hs:182}.
 *
 * <p>The seed calls run in the order of the production snapshot seeds ({@code
 * LedgerAccountingSnapshotSeed.fromSnapshot}, {@code SnapshotLedgerStateFactory}): {@code nesPd},
 * then {@code psStakePools}' VRF keys, then the {@code go} rows, then {@code psStakePools}' current
 * parameters.
 */
final class Regression_x53_a_snapshot_seed_binds_a_rekeyed_pool_to_its_current_vrf {

  private static final HexFormat HEX = HexFormat.of();

  /** Re-keyed at one of the two boundaries before the snapshot. */
  private static final byte[] REKEYED = filled(28, 0xC1);

  private static final String REKEYED_HEX = HEX.formatHex(REKEYED);

  /** Its VRF key hash before the re-registration: what {@code nesPd} still carries. */
  private static final byte[] VRF_OLD = filled(32, 0xD1);

  /** Its VRF key hash after the re-registration: what {@code psStakePools} carries. */
  private static final byte[] VRF_NEW = filled(32, 0xD2);

  /** Not re-keyed: the same VRF key hash in {@code nesPd} and {@code psStakePools}. */
  private static final byte[] STEADY = filled(28, 0xC2);

  private static final String STEADY_HEX = HEX.formatHex(STEADY);
  private static final byte[] VRF_STEADY = filled(32, 0xD3);

  /** Any third pool id, for the VRF-uniqueness owner query. */
  private static final String OTHER_HEX = HEX.formatHex(filled(28, 0xC3));

  private static final Credential DELEGATOR_A = new Credential(false, filled(28, 0x11));
  private static final Credential DELEGATOR_B = new Credential(false, filled(28, 0x12));
  private static final Credential REWARD = new Credential(false, filled(28, 0x03));
  private static final Credential OWNER = new Credential(false, filled(28, 0x01));

  private static final PoolParameters PARAMS =
      new PoolParameters(
          10_000_000_000L, 170_000_000L, Ratio.of(1, 50), REWARD, List.of(OWNER), List.of());

  private static final long SEED_EPOCH = 643L;

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static PoolDistribution nesPd() {
    return new PoolDistribution(
        List.of(
            new PoolDistribution.PoolStake(REKEYED, VRF_OLD, 3L, 4L, 3_000_000L),
            new PoolDistribution.PoolStake(STEADY, VRF_STEADY, 1L, 4L, 1_000_000L)),
        4_000_000L);
  }

  private static Map<String, byte[]> psStakePoolsVrfs() {
    return Map.of(REKEYED_HEX, VRF_NEW, STEADY_HEX, VRF_STEADY);
  }

  /**
   * The snapshot's own set and mark: both frozen before the re-key took effect (or the mark at the
   * boundary that activated it, SNAP before POOLREAP), so both still bind the old key.
   */
  private static StakeSnapshot frozenBeforeTheRekey() {
    return new StakeSnapshot(
        Map.of(DELEGATOR_A, 3_000_000L, DELEGATOR_B, 1_000_000L),
        Map.of(DELEGATOR_A, REKEYED, DELEGATOR_B, STEADY),
        Map.of(REKEYED_HEX, VRF_OLD, STEADY_HEX, VRF_STEADY),
        Map.of(REKEYED_HEX, PARAMS, STEADY_HEX, PARAMS));
  }

  private static LedgerState seeded(boolean psStakePoolsFirst) {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.NONE);
    StakeSnapshot frozen = frozenBeforeTheRekey();
    s.seedSnapshots(frozen, frozen, frozen, SEED_EPOCH);
    if (psStakePoolsFirst) {
      s.seedPoolVrfKeys(psStakePoolsVrfs());
      s.seedPoolVrf(nesPd());
    } else {
      s.seedPoolVrf(nesPd());
      s.seedPoolVrfKeys(psStakePoolsVrfs());
    }
    s.seedPoolParams(Map.of(REKEYED_HEX, PARAMS, STEADY_HEX, PARAMS));
    s.seedCurrentPoolParams(Map.of(REKEYED_HEX, PARAMS, STEADY_HEX, PARAMS));
    s.seedDelegations(Map.of(DELEGATOR_A, REKEYED, DELEGATOR_B, STEADY));
    return s;
  }

  /** The VRF key hash the distribution binds pool {@code pool} to, or {@code null}. */
  private static byte[] vrfIn(Optional<PoolDistribution> distribution, byte[] pool) {
    for (PoolDistribution.PoolStake p : distribution.orElseThrow().pools()) {
      if (Arrays.equals(pool, p.poolId())) {
        return p.vrfKeyHash();
      }
    }
    return null;
  }

  @Test
  @DisplayName("(-) after the seed the re-keyed pool is registered with its psStakePools VRF")
  void theSeedRegistersThePsStakePoolsVrf() {
    LedgerState s = seeded(false);

    assertArrayEquals(
        VRF_NEW,
        s.poolVrfKeyHash(REKEYED_HEX).orElseThrow(),
        "PoolReap.hs:150-166 put the re-registration into psStakePools; nesPd's key is stale");
    assertEquals(
        Optional.of(REKEYED_HEX),
        s.poolVrfKeyHashOwner(HEX.formatHex(VRF_NEW), OTHER_HEX),
        "Pool.hs:283-294 recorded the new key in psVRFKeyHashes");
    assertEquals(
        Optional.empty(),
        s.poolVrfKeyHashOwner(HEX.formatHex(VRF_OLD), OTHER_HEX),
        "PoolReap.hs:136-148,224-227 dropped the overwritten key from psVRFKeyHashes");
  }

  @Test
  @DisplayName("(-) the first mark the node freezes binds the re-keyed pool to its new VRF")
  void theFirstFrozenMarkBindsTheNewVrf() {
    LedgerState s = seeded(false);

    s.tickEpoch(); // → 644: SNAP freezes psStakePools as it is, with the new key
    LedgerState.Snapshot.Snapshots frozen = s.snapshot().snapshots().orElseThrow();
    assertArrayEquals(
        VRF_NEW,
        frozen.mark().poolVrfs().get(REKEYED_HEX),
        "Snap.hs:84 / SnapShots.hs:215,447-448: the mark takes spsVrf from psStakePools");
    assertArrayEquals(
        VRF_NEW,
        vrfIn(s.poolDistributionForEpoch(SEED_EPOCH + 2), REKEYED),
        "the leader check of epoch 645 binds the pool's headers to the new key");
  }

  @Test
  @DisplayName("(-) the psStakePools VRF wins whichever of the two seeds runs first")
  void theSeedOrderDoesNotMatter() {
    LedgerState s = seeded(true);

    assertArrayEquals(VRF_NEW, s.poolVrfKeyHash(REKEYED_HEX).orElseThrow());
    s.tickEpoch();
    assertArrayEquals(
        VRF_NEW, s.snapshot().snapshots().orElseThrow().mark().poolVrfs().get(REKEYED_HEX));
  }

  @Test
  @DisplayName("(+) the snapshot's own set and mark still bind the old VRF for epochs 643 and 644")
  void theSeededSnapshotsKeepTheirOwnVrfs() {
    LedgerState s = seeded(false);

    assertArrayEquals(
        VRF_OLD,
        vrfIn(s.poolDistributionForEpoch(SEED_EPOCH), REKEYED),
        "nesPd@643 is the set frozen before the re-key took effect (NewEpoch.hs:178)");
    assertArrayEquals(VRF_OLD, vrfIn(s.poolDistributionForEpoch(SEED_EPOCH + 1), REKEYED));
    assertArrayEquals(VRF_STEADY, s.poolVrfKeyHash(STEADY_HEX).orElseThrow());
    assertArrayEquals(VRF_STEADY, vrfIn(s.poolDistributionForEpoch(SEED_EPOCH), STEADY));

    s.tickEpoch(); // → 644: the seeded mark becomes the set and still governs 644
    assertArrayEquals(VRF_OLD, vrfIn(s.poolDistributionForEpoch(SEED_EPOCH + 1), REKEYED));
    assertArrayEquals(VRF_STEADY, vrfIn(s.poolDistributionForEpoch(SEED_EPOCH + 2), STEADY));
    assertArrayEquals(
        VRF_STEADY, s.snapshot().snapshots().orElseThrow().mark().poolVrfs().get(STEADY_HEX));
  }
}
