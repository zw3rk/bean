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
package com.zw3rk.bean.ledger.conway.api;

import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.bytes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.credentialed;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>LED12-2</b> — the snapshot seed read only {@code cgsCurPParams} (ConwayGovState
 * field 3, the parameters of the snapshot's epoch {@code E}) into {@code seedRewardParams}. The
 * reward update computed at the {@code E -> E + 1} boundary rewards epoch {@code E - 1} and so must
 * read the parameters in force during {@code E - 1} ({@code cgsPrevPParams}, field 4;
 * cardano-ledger {@code PulsingReward.hs:120}), with field 3 staged at {@code E} for the boundary
 * after. Seeding field 3 as the base made the first post-snapshot reward update run under the wrong
 * ρ / τ / a₀ / nOpt whenever the two differed.
 *
 * <p>The snapshot is hand-built at epoch 42 with {@code cgsPrevPParams} ρ = 3/1000 and {@code
 * cgsCurPParams} ρ = 6/1000 (τ, a₀, nOpt identical), and is seeded through the production {@link
 * LedgerAccountingSnapshotSeed#fromSnapshot} path.
 */
final class Regression_led12_2_snapshot_previous_reward_params {

  private static final Comparator<Credential> BY_HASH =
      Comparator.comparing(Credential::hash, Arrays::compareUnsigned);

  private static final long SNAPSHOT_EPOCH = 42L;
  private static final long TIP_SLOT = 50_000L;
  private static final byte[] TIP_HASH = bytes(32, 0x73);

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] POOL_VRF = bytes(32, 0x62);
  private static final Credential POOL_REWARD_ACCOUNT = Credential.keyHash(bytes(28, 0x63));

  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final long STAKE = 9L;

  private static final long PREV_RHO = 3L;
  private static final long CUR_RHO = 6L;

  @Test
  @DisplayName("the loader reads cgsPrevPParams from field 4, falling back to field 3")
  void loaderReadsPreviousRewardParams() {
    byte[] state = snapshot(PREV_RHO, CUR_RHO);
    assertEquals(
        new RewardParams(Ratio.of(PREV_RHO, 1000), Ratio.of(0, 1000), Ratio.of(0, 1000), 500),
        SnapshotLoader.loadPreviousRewardParams(state));
    assertEquals(
        new RewardParams(Ratio.of(CUR_RHO, 1000), Ratio.of(0, 1000), Ratio.of(0, 1000), 500),
        SnapshotLoader.loadRewardParams(state));
    // A fixture with no previous parameters falls back to the current ones.
    assertEquals(
        SnapshotLoader.loadRewardParams(state),
        SnapshotLoader.loadPreviousRewardParams(
            snapshot(null, CUR_RHO), SnapshotLoader.loadRewardParams(snapshot(null, CUR_RHO))));
  }

  @Test
  @DisplayName("(-) the seed bases the first reward update on cgsPrevPParams, not cgsCurPParams")
  void seedBasesTheFirstRewardUpdateOnThePreviousParams() {
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(snapshot(PREV_RHO, CUR_RHO), List.of());
    assertEquals(
        Ratio.of(PREV_RHO, 1000),
        seed.ledger().snapshot().rewardParams().orElseThrow().rho(),
        "the base parameters for the boundary into 43 (rewarding epoch 41) are cgsPrevPParams");
  }

  @Test
  @DisplayName(
      "(+) the staged cgsCurPParams is promoted at the next boundary and survives a checkpoint")
  void stagedCurrentParamsArePromotedAtTheNextBoundary() {
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(snapshot(PREV_RHO, CUR_RHO), List.of());
    LedgerState ledger = seed.ledger();

    // A checkpoint taken before the 42 -> 43 boundary preserves both the base and the staged
    // parameters.
    byte[] checkpoint = LedgerStateCheckpointCodec.encode(ledger.snapshot());
    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(checkpoint));
    assertArrayEquals(
        checkpoint,
        LedgerStateCheckpointCodec.encode(restored.snapshot()),
        "the staged parameters round-trip byte-identically");

    restored.tickEpoch();
    assertEquals(
        Ratio.of(CUR_RHO, 1000),
        restored.snapshot().rewardParams().orElseThrow().rho(),
        "after the boundary into 43 (rewarding epoch 42) the staged cgsCurPParams is in force");

    // The un-checkpointed seed promotes identically.
    ledger.tickEpoch();
    assertEquals(Ratio.of(CUR_RHO, 1000), ledger.snapshot().rewardParams().orElseThrow().rho());
  }

  @Test
  @DisplayName("(+) equal cur/prev parameters stage nothing and stay byte-identical")
  void equalParamsStageNothing() {
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(snapshot(CUR_RHO, CUR_RHO), List.of());
    LedgerAccountingSnapshotSeed.Seeded again =
        LedgerAccountingSnapshotSeed.fromSnapshot(snapshot(CUR_RHO, CUR_RHO), List.of());
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(again.ledger().snapshot()),
        LedgerStateCheckpointCodec.encode(seed.ledger().snapshot()));
    assertEquals(
        Ratio.of(CUR_RHO, 1000), seed.ledger().snapshot().rewardParams().orElseThrow().rho());
  }

  // ---- a hand-built ledger snapshot (reduced to what the accounting seed reads) ---------------

  /**
   * A ledger-state snapshot of epoch 42: one pool, one staker delegated to it in every stake
   * snapshot, no proposal and no committee.
   *
   * @param prevRho the ρ of {@code cgsPrevPParams} (field 4), or {@code null} to write a null field
   *     4
   * @param curRho the ρ of {@code cgsCurPParams} (field 3)
   */
  private static byte[] snapshot(Long prevRho, long curRho) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(1L); // [version, [ledger state, header state]]
    w.writeArrayHeader(2);
    // The ledger state: a telescope of one era, [bound, [2, [tip, NewEpochState]]].
    w.writeArrayHeader(1).writeArrayHeader(2);
    w.writeArrayHeader(3).writeUInt(0L).writeUInt(0L).writeUInt(0L);
    w.writeArrayHeader(2).writeUInt(2L).writeArrayHeader(2).writeUInt(0L);
    // NewEpochState = [nesEL, nesBprev, nesBcur, nesEs, nesRu, nesPd]
    w.writeArrayHeader(6).writeUInt(SNAPSHOT_EPOCH);
    w.writeMapHeader(1).writeBytes(POOL).writeUInt(3L);
    w.writeMapHeader(1).writeBytes(POOL).writeUInt(4L);
    // nesEs = [AccountState, LedgerState, SnapShots]
    w.writeArrayHeader(3);
    w.writeArrayHeader(2).writeUInt(1_000L).writeUInt(45_000_000_000_000_000L - 1_000L);
    // LedgerState = [CertState, UTxOState]; CertState = [VState, PState, DState]
    w.writeArrayHeader(2).writeArrayHeader(3);
    // VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]
    w.writeArrayHeader(3).writeMapHeader(0);
    w.writeMapHeader(0).writeUInt(0L);
    // PState = [psVRFKeyHashes, psStakePools]; one registered pool
    w.writeArrayHeader(2).writeMapHeader(0).writeMapHeader(1).writeBytes(POOL);
    w.writeArrayHeader(8).writeBytes(POOL_VRF).writeUInt(0L).writeUInt(0L);
    writeRatio(w, 0L, 1L);
    w.writeEncoded(credentialed(POOL_REWARD_ACCOUNT));
    w.writeArrayHeader(0).writeArrayHeader(0).writeNull();
    // DState = [dsAccounts]; an account is [rewards, deposit, pool, drep]
    w.writeArrayHeader(1).writeMapHeader(1);
    w.writeEncoded(credentialed(STAKER));
    w.writeArrayHeader(4).writeUInt(0L).writeUInt(2_000_000L).writeBytes(POOL).writeNull();
    // UTxOState = [utxo, deposited, fees, govState, instantStake, donation]
    w.writeArrayHeader(6).writeMapHeader(0).writeUInt(0L).writeUInt(0L);
    w.writeEncoded(govState(prevRho, curRho));
    w.writeMapHeader(0).writeUInt(0L);
    // SnapShots = [mark, set, go, fee]
    w.writeArrayHeader(4);
    for (int index = 0; index < 3; index++) {
      writeStakeSnapshot(w);
    }
    w.writeUInt(0L);
    w.writeArrayHeader(0); // nesRu: no reward update
    // nesPd = [{pool => [fraction, total stake, vrf]}, total]
    w.writeArrayHeader(2).writeMapHeader(1).writeBytes(POOL).writeArrayHeader(3);
    writeRatio(w, 1L, 1L);
    w.writeUInt(STAKE).writeBytes(POOL_VRF).writeUInt(STAKE);
    // The header state: its tip is [era index, [slot, hash, block number]], era 6 being Conway.
    w.writeArrayHeader(2).writeArrayHeader(1).writeArrayHeader(2).writeUInt(6L);
    w.writeArrayHeader(3).writeUInt(TIP_SLOT).writeBytes(TIP_HASH).writeUInt(0L);
    w.writeUInt(0L);
    return w.toByteArray();
  }

  /** ConwayGovState with distinct cur/prev pparams and an empty pulser (null RatifyState). */
  private static byte[] govState(Long prevRho, long curRho) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    w.writeArrayHeader(2).writeArrayHeader(4); // proposals = [four roots, the proposals]
    for (int root = 0; root < 4; root++) {
      w.writeArrayHeader(0);
    }
    w.writeArrayHeader(0);
    w.writeArrayHeader(0); // no committee
    w.writeNull(); // the constitution is not read
    w.writeEncoded(snapshotProtocol(curRho));
    if (prevRho == null) {
      w.writeNull();
    } else {
      w.writeEncoded(snapshotProtocol(prevRho));
    }
    w.writeNull(); // futurePParams is not read by the seed
    w.writeArrayHeader(2).writeArrayHeader(4).writeArrayHeader(0);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeNull(); // the pulser's RatifyState is not read by the seed
    return w.toByteArray();
  }

  /** A Conway positional pparams array with ρ = {@code rhoNum}/1000. */
  private static byte[] snapshotProtocol(long rhoNum) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 6) {
        w.writeUInt(500_000_000L);
      } else if (index == 8) {
        w.writeUInt(500L); // nOpt
      } else if (index == 9 || index == 10 || index == 11 || index == 30) {
        writeRatio(w, index == 10 ? rhoNum : 0L, 1000L);
      } else if (index == 12) {
        w.writeArrayHeader(2).writeUInt(10L).writeUInt(0L);
      } else if (index == 15) {
        w.writeMapHeader(0);
      } else if (index == 16) {
        w.writeArrayHeader(2);
        writeRatio(w, 1L, 10L);
        writeRatio(w, 1L, 10L);
      } else if (index == 17 || index == 18) {
        w.writeArrayHeader(2).writeUInt(1L).writeUInt(1L);
      } else if (index == 22 || index == 23) {
        int thresholds = index == 22 ? 5 : 10;
        w.writeArrayHeader(thresholds);
        for (int threshold = 0; threshold < thresholds; threshold++) {
          writeRatio(w, 1L, 2L);
        }
      } else {
        w.writeUInt(index);
      }
    }
    return w.toByteArray();
  }

  private static Map<Credential, Long> stakes() {
    Map<Credential, Long> stakes = new TreeMap<>(BY_HASH);
    stakes.put(STAKER, STAKE);
    return stakes;
  }

  private static void writeStakeSnapshot(CborWriter w) {
    Map<Credential, Long> stakes = stakes();
    w.writeArrayHeader(2).writeMapHeader(stakes.size());
    stakes.forEach(
        (staker, stake) -> {
          w.writeEncoded(credentialed(staker));
          w.writeArrayHeader(2).writeUInt(stake).writeBytes(POOL);
        });
    w.writeMapHeader(1).writeBytes(POOL).writeArrayHeader(10);
    w.writeUInt(0L).writeUInt(0L).writeArrayHeader(0).writeUInt(0L).writeBytes(POOL_VRF);
    w.writeUInt(0L).writeUInt(0L);
    writeRatio(w, 0L, 1L);
    w.writeUInt(0L).writeEncoded(credentialed(POOL_REWARD_ACCOUNT));
  }

  private static void writeRatio(CborWriter w, long numerator, long denominator) {
    w.writeTag(30L).writeArrayHeader(2).writeUInt(numerator).writeUInt(denominator);
  }
}
