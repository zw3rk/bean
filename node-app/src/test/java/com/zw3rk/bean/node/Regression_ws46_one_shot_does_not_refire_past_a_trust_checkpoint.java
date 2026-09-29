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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.DecodedRatifyState;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS46 (a). A TRUST resume restores σ and governance from the settled checkpoint, but the one-shot
 * {@link GovernanceEnactor} is still armed from the snapshot ({@code
 * GovernanceBoot.buildGovernance} builds it whenever the snapshot's governance seed decodes). Its
 * trigger is {@code epochOf(slot) >= bootstrapEpoch + 1}, so it fires at the first replayed block
 * even when the checkpoint is epochs past that boundary, and its enact sink ({@code
 * GovernanceBoot.oneShotEnactSink}) hands the boundary's pparams to the governance tracker's major
 * and to σ's staged reward parameters. The checkpoint already holds that boundary (the settled pair
 * replays the one-shot's effects from WS39's decision log), so the re-delivery puts back the
 * snapshot-era major and reward parameters over whatever the chain enacted since.
 *
 * <p>The consumers a TRUST resume does NOT restore from the checkpoint (the served pparams, the
 * block validator and the mempool start from the snapshot) still take the boundary, as they do in a
 * run that never restarted.
 *
 * <p>(−) Resumed past the boundary: governance and σ keep the checkpoint's major and reward
 * parameters. (+) Resumed before it: the boundary reaches every consumer, as before.
 */
final class Regression_ws46_one_shot_does_not_refire_past_a_trust_checkpoint {

  /** epochOf(slot) = slot / 100. The snapshot is in epoch 2; the one-shot's boundary is 3. */
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);

  private static final long BOOTSTRAP_EPOCH = 2;

  /** The snapshot's served pparams: PV9, nOpt 500. */
  private static final byte[] SNAPSHOT_PP = pparams(9, 500);

  /** What the snapshot's RatifyState enacts entering epoch 3: PV9, nOpt 510. */
  private static final byte[] EPOCH3_PP = pparams(9, 510);

  /** What the chain enacted later (a hard fork and nOpt 520), held by the checkpoint. */
  private static final byte[] EPOCH5_PP = pparams(10, 520);

  @Test
  void aResumePastTheBoundaryKeepsTheCheckpointsMajorAndRewardParameters() {
    Fixture f = new Fixture(EPOCH5_PP);

    boolean held = f.resume(520); // the settled point is in epoch 5
    f.enactor.applyBlock(point(530), new byte[0]); // the first replayed block

    assertEquals(10, f.gov.delegationState().enactedMajor(), "governance keeps major 10");
    assertEquals(10, f.sigma.ledgerState().drepDelegationProtocolMajor(), "σ keeps major 10");
    assertTrue(
        f.sigma.ledgerState().snapshot().stagedRewardParams().isEmpty(),
        "epoch 3's reward parameters are not staged over the checkpoint's");
    assertEquals(rewardParams(EPOCH5_PP), f.sigma.ledgerState().snapshot().rewardParams().get());
    assertArrayEquals(EPOCH3_PP, f.served[0], "the served pparams still take the boundary");
    assertEquals(9, f.mempool.protocolMajor(), "the mempool takes the served major, as before");
    assertTrue(held, "epoch 5 is past the one-shot's boundary");
  }

  @Test
  void aResumeAtTheBoundarysFirstSlotAlsoHoldsIt() {
    Fixture f = new Fixture(EPOCH5_PP);

    boolean held = f.resume(300); // the crossing block itself is settled
    f.enactor.applyBlock(point(301), new byte[0]);

    assertEquals(10, f.gov.delegationState().enactedMajor());
    assertTrue(f.sigma.ledgerState().snapshot().stagedRewardParams().isEmpty());
    assertArrayEquals(EPOCH3_PP, f.served[0]);
    assertTrue(held, "a settled point in epoch 3 was folded after the crossing");
  }

  @Test
  void aResumeBeforeTheBoundaryStillEnactsItEverywhere() {
    Fixture f = new Fixture(SNAPSHOT_PP);

    assertFalse(f.resume(250), "a settled point in epoch 2 has not crossed it");
    f.enactor.applyBlock(point(300), new byte[0]); // the crossing

    assertEquals(
        Map.of(3L, rewardParams(EPOCH3_PP)),
        f.sigma.ledgerState().snapshot().stagedRewardParams(),
        "σ stages epoch 3's reward parameters, as a continuous run does");
    assertArrayEquals(EPOCH3_PP, f.served[0]);
  }

  /**
   * The live pair as a TRUST resume restores it, with the one-shot wired as production wires it.
   */
  private static final class Fixture {
    final byte[][] served = {SNAPSHOT_PP};
    final Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    final BlockValidator validator =
        new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), -1, true);
    final LedgerStateTracker sigma;
    final GovernanceTracker gov;
    final GovernanceEnactor enactor;

    /** {@code checkpointPp}: the pparams whose major and reward parameters the checkpoint holds. */
    Fixture(byte[] checkpointPp) {
      int major = Math.toIntExact(Enact.protocolVersionOf(checkpointPp).major());
      LedgerState ls = new LedgerState();
      ls.seedRewardParams(rewardParams(checkpointPp));
      sigma = new LedgerStateTracker(ls, EPOCHS);
      gov =
          new GovernanceTracker(
              GovState.EMPTY, VoteDelegationState.restore(Map.of(), Set.of(), Map.of(), major));
      // ValidationStage's listener, then StatefulValidationWiring's TRUST seed (drepMajorAtBoot).
      gov.onDRepProtocolMajor(
          m -> sigma.setDRepDelegationProtocolMajor(m, gov.delegationState().registeredDReps()));
      gov.seedProtocolMajor(major);
      enactor =
          GovernanceEnactor.pointAware(
              EPOCHS,
              BOOTSTRAP_EPOCH,
              emptySeed(),
              Map.of(),
              0,
              gov::govState,
              () -> served[0],
              () -> 0L,
              // LedgerStage's reward-parameter sink, as buildGovernance receives it.
              GovernanceBoot.oneShotEnactSink(
                  validator,
                  mempool,
                  (epoch, pp) -> sigma.stageEnactedRewardParams(epoch, pp),
                  pp -> served[0] = pp,
                  gov));
      enactor.adoptSnapshotRatifyState(
          new DecodedRatifyState(EPOCH3_PP, 0L, GovRelation.ROOT, List.of(), List.of(), false));
    }

    boolean resume(long settledSlot) {
      return GovernanceBoot.resumeOneShot(
          enactor, point(settledSlot), validator, mempool, pp -> served[0] = pp);
    }
  }

  private static SnapshotGovState emptySeed() {
    return new SnapshotGovState(
        GovState.EMPTY,
        Map.of(),
        Ratio.of(1, 2),
        Map.of(),
        List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
        new DRepStakeDistribution(Map.of()),
        Map.of(),
        Map.of());
  }

  private static RewardParams rewardParams(byte[] pp) {
    return SnapshotLoader.rewardParamsFromArray(pp);
  }

  /** The deployed-Conway baseline at protocol major {@code major} with {@code nOpt} (key 8). */
  private static byte[] pparams(long major, long nOpt) {
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(8).writeUInt(nOpt).toByteArray();
    return Enact.applyHardFork(
        Enact.applyParameterChange(ConwayProtocolParams.pparams(), update),
        new ProtocolVersion(major, 0));
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, new byte[32]);
  }
}
