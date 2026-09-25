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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>L-RWPP</b> — ρ / τ / a₀ / nOpt were seeded once at boot and never refreshed by
 * an enacted {@code ParameterChange}, so every reward update after such an enactment kept using the
 * boot-time constants.
 *
 * <p><b>Which epoch's parameters.</b> Upstream's reward update ({@code PulsingReward.startStep},
 * cardano-ledger {@code a8202cd7f3}) reads {@code pr = es ^. prevPParamsEpochStateL} for ρ, τ, a₀,
 * nOpt, d and the protocol version. It is started during epoch {@code E} over {@code nesBprev} (the
 * blocks of {@code E - 1}) and applied at the {@code E -> E+1} boundary. The Conway EPOCH rule sets
 * {@code cgsPrevPParams .~ curPParams} at each boundary ({@code Conway/Rules/Epoch.hs:328}), so
 * during {@code E} the previous parameters are those in force during {@code E - 1}: <b>the reward
 * for an epoch uses the parameters in force during that epoch</b>. bean computes the update at the
 * {@code E -> E+1} boundary from {@code blocksPrevEpoch} (the blocks of {@code E - 1}), so it must
 * use the parameters in force during {@code E - 1} — a change enacted entering {@code E} first
 * reaches the reward update at the {@code E+1 -> E+2} boundary.
 */
final class Regression_l_rwpp_enacted_reward_params_reach_the_reward_update {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] POOL = filled(28, 0xAA);
  private static final String POOL_HEX = HEX.formatHex(POOL);
  private static final Credential OWNER = new Credential(false, filled(28, 0x01));

  private static final long SLOT_COEFF_INVERSE = 20L;
  private static final long EPOCH_LENGTH = 432_000L;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private static final RewardParams BOOT =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500);

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  /**
   * A state operating in epoch 100 whose reward update depends on ρ: d = 1 forces η = 1, so the
   * monetary expansion is exactly {@code floor(ρ × reserves)} whatever the block count.
   */
  private static LedgerState live() {
    StakeSnapshot go = new StakeSnapshot(Map.of(OWNER, 1_000_000_000_000L), Map.of(OWNER, POOL));
    LedgerState s = new LedgerState();
    s.seedSnapshots(go, go, go, 100L);
    s.seedDelegations(Map.of(OWNER, POOL));
    s.seedRegisteredStake(List.of(OWNER));
    s.seedPoolParams(
        Map.of(
            POOL_HEX,
            new PoolParameters(
                0L, 340_000_000L, Ratio.of(1, 100), OWNER, List.of(OWNER), List.of())));
    s.seedPots(new Pots(0L, 8_000_000_000_000_000L, 0L));
    s.seedRewardParams(BOOT);
    s.setDecentralisation(Ratio.of(1, 1));
    return s;
  }

  /** A Conway positional pparams array with ρ = {@code rhoNum}/1000 and the BOOT τ, a₀, nOpt. */
  private static byte[] pparams(long rhoNum) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      switch (i) {
        case 8 -> w.writeUInt(500); // nOpt
        case 9 -> w.writeTag(30).writeArrayHeader(2).writeUInt(3).writeUInt(10); // a0
        case 10 -> w.writeTag(30).writeArrayHeader(2).writeUInt(rhoNum).writeUInt(1000); // rho
        case 11 -> w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(5); // tau
        case 12 -> w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
        default -> w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  private static RewardsCalculator.Result reward(LedgerState s) {
    return s.computeRewardUpdate(SLOT_COEFF_INVERSE, EPOCH_LENGTH, MAX_SUPPLY).orElseThrow();
  }

  @Test
  @DisplayName("the pparams decoder reads idx 8..11 exactly as the snapshot loader does")
  void rewardParamsFromArrayReadsTheFourFields() {
    RewardParams p = SnapshotLoader.rewardParamsFromArray(pparams(6));
    assertEquals(new RewardParams(Ratio.of(6, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500), p);
  }

  @Test
  @DisplayName("(-) a ρ enacted entering E reaches the reward for E, and not the one for E - 1")
  void anEnactedRhoReachesTheRewardForTheEpochItWasInForce() {
    LedgerState s = live();
    LedgerState control = live();

    // A ParameterChange doubling ρ is enacted entering epoch 100 (the state's operating epoch).
    s.stageRewardParams(100L, SnapshotLoader.rewardParamsFromArray(pparams(6)));

    // Boundary 100 -> 101: this update rewards epoch 99, which ran under the OLD ρ.
    RewardsCalculator.Result forEpoch99 = reward(s);
    assertEquals(
        reward(control).deltaReserves(),
        forEpoch99.deltaReserves(),
        "the reward for epoch 99 must use the parameters in force during 99, not the ones enacted"
            + " entering 100");
    s.tickEpoch(forEpoch99);
    control.tickEpoch(reward(control));

    // Boundary 101 -> 102: this update rewards epoch 100, which ran under the NEW ρ.
    RewardsCalculator.Result forEpoch100 = reward(s);
    long stale = reward(control).deltaReserves();
    assertNotEquals(
        stale,
        forEpoch100.deltaReserves(),
        "the reward for epoch 100 must use the ρ enacted entering 100 — L-RWPP kept the boot ρ");
    assertEquals(
        2 * stale,
        forEpoch100.deltaReserves(),
        "d = 1 makes the monetary expansion floor(ρ × reserves): doubling ρ doubles it exactly");
    assertEquals(
        Ratio.of(6, 1000),
        s.snapshot().rewardParams().orElseThrow().rho(),
        "after the boundary into 101 the enacted ρ is the one in force for the next update");
    assertEquals(
        Ratio.of(1, 1),
        s.snapshot().rewardParams().orElseThrow().d(),
        "the enacted pparams carry no d; the one already in force is kept");
  }

  @Test
  @DisplayName("(+) an enactment that changes no reward parameter leaves the state byte-identical")
  void anUnchangedEnactmentIsByteIdentical() {
    LedgerState s = live();
    LedgerState control = live();
    s.stageRewardParams(100L, SnapshotLoader.rewardParamsFromArray(pparams(3)));
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(control.snapshot()),
        LedgerStateCheckpointCodec.encode(s.snapshot()),
        "re-enacting the parameters already in force must not touch the state at all");
    s.tickEpoch(reward(s));
    control.tickEpoch(reward(control));
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(control.snapshot()),
        LedgerStateCheckpointCodec.encode(s.snapshot()),
        "nor the boundary after it");
  }

  @Test
  @DisplayName("(+) an enactment staged before the boundary travels through a checkpoint")
  void aStagedEnactmentSurvivesACheckpoint() {
    LedgerState s = live();
    s.stageRewardParams(100L, SnapshotLoader.rewardParamsFromArray(pparams(6)));
    byte[] cbor = LedgerStateCheckpointCodec.encode(s.snapshot());
    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(cbor));
    assertArrayEquals(
        cbor,
        LedgerStateCheckpointCodec.encode(restored.snapshot()),
        "the staged parameters round-trip byte-identically");

    restored.tickEpoch(reward(restored));
    assertEquals(
        Ratio.of(6, 1000),
        restored.snapshot().rewardParams().orElseThrow().rho(),
        "a restart between the enactment and the next boundary must not lose the enacted ρ");
  }

  @Test
  @DisplayName("(+) a rollback across the promoting boundary restores the parameters in force")
  void aRollbackAcrossThePromotionRestoresTheOldParameters() {
    LedgerState s = live();
    s.enableJournal(10);
    s.stageRewardParams(100L, SnapshotLoader.rewardParamsFromArray(pparams(6)));
    byte[] before = LedgerStateCheckpointCodec.encode(s.snapshot());

    LedgerPoint atBoundary = new LedgerPoint(1_000L, filled(32, 0x11));
    s.beginBlock(atBoundary);
    s.tickEpoch(reward(s));
    s.commitBlock();
    assertEquals(Ratio.of(6, 1000), s.snapshot().rewardParams().orElseThrow().rho());

    s.rollbackTo(new LedgerPoint(999L, filled(32, 0x10)));
    assertArrayEquals(
        before,
        LedgerStateCheckpointCodec.encode(s.snapshot()),
        "the rollback restores both the boot parameters and the staged enactment");
    assertTrue(s.snapshot().rewardParams().orElseThrow().rho().equals(BOOT.rho()));
  }

  @Test
  @DisplayName("(+) a stage after the block's frame committed is undone with that block")
  void aStageAfterTheFrameCommittedIsUndoneWithThatBlock() {
    // The recurring enact sink sits after the ledger tracker in the composite follow sink, so it
    // stages once the enacting block's frame is already committed.
    LedgerState s = live();
    s.enableJournal(10);
    byte[] before = LedgerStateCheckpointCodec.encode(s.snapshot());
    LedgerPoint enactingBlock = new LedgerPoint(1_000L, filled(32, 0x11));
    s.beginBlock(enactingBlock);
    s.commitBlock();
    s.stageRewardParams(100L, SnapshotLoader.rewardParamsFromArray(pparams(6)));

    s.rollbackTo(new LedgerPoint(999L, filled(32, 0x10)));
    assertArrayEquals(
        before,
        LedgerStateCheckpointCodec.encode(s.snapshot()),
        "rolling the enacting block back unstages its enactment");
  }
}
