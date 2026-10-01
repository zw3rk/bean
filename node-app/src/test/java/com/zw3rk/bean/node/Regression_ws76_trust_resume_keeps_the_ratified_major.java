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
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS76 F2, the TRUST-resume half (owner decision 2026-10-01: the served major follows the RATIFY
 * monitor whatever {@code -Dcardano.bean.ratify.enact} says). A TRUST resume restores σ and
 * governance from the checkpoint but starts the served pparams, the block validator and the mempool
 * from the SNAPSHOT, and the bootstrap one-shot then re-delivers the snapshot's {@code E+1} array
 * at the first replayed block. With the flag, WS49 hands those consumers the installed freeze's
 * array. Without it (the shipped default) nothing did, so a node that had followed a hard fork
 * since its snapshot went back to the snapshot's major on every restart. The installed freeze
 * carries the major the monitor enacted ({@link RatifyMonitor#installedPParams}); the other
 * deferred parameters stay the one-shot's.
 *
 * <p>Fixture: the WS49 shape. Snapshot at PV9 in epoch 2; the one-shot's {@code E+1} array is PV9
 * with nOpt 510; the freeze installed at the settled point (epoch 5) carries PV10 with nOpt 530.
 */
final class Regression_ws76_trust_resume_keeps_the_ratified_major {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP_EPOCH = 2;
  private static final byte[] SNAPSHOT_PP = pparams(9, 500);
  private static final byte[] EPOCH3_PP = pparams(9, 510);
  private static final byte[] EPOCH5_PP = pparams(10, 530);

  /**
   * (−) Without the flag, a resume two boundaries past the snapshot serves, validates and admits
   * under the freeze's major (10) — on the one-shot's other parameters (nOpt 510, not 530).
   */
  @Test
  void withoutTheFlagTheResumeKeepsTheFreezesMajor() {
    Fixture f = new Fixture();
    assertTrue(f.resumeOneShot(520), "fixture: epoch 5 is past the one-shot's boundary");

    f.installFreezeAndResume(false, 5, EPOCH5_PP);
    f.enactor.applyBlock(point(521), new byte[0]); // the one-shot's first replayed block

    assertArrayEquals(
        Enact.applyHardFork(EPOCH3_PP, new ProtocolVersion(10, 0)),
        f.served[0],
        "the one-shot's deferred parameters under the freeze's major");
    assertEquals(10, f.mempool.protocolMajor(), "mempool");
    assertEquals(10, f.validator.enactedProtocolMajorForEpoch(5), "block validator, epoch 5");
  }

  /** (+) With the flag the WS49 behaviour stands: the freeze's whole array is served. */
  @Test
  void withTheFlagTheFreezesWholeArrayIsServed() {
    Fixture f = new Fixture();
    assertTrue(f.resumeOneShot(520));

    f.installFreezeAndResume(true, 5, EPOCH5_PP);
    f.enactor.applyBlock(point(521), new byte[0]);

    assertArrayEquals(EPOCH5_PP, f.served[0]);
    assertEquals(10, f.mempool.protocolMajor());
  }

  /** (+) A resume before the boundary is untouched: the one-shot still reaches it normally. */
  @Test
  void aResumeBeforeTheBoundaryIsUntouched() {
    Fixture f = new Fixture();
    assertFalse(f.resumeOneShot(250));

    f.installFreezeAndResume(false, 2, SNAPSHOT_PP);
    f.enactor.applyBlock(point(300), new byte[0]);

    assertArrayEquals(EPOCH3_PP, f.served[0]);
  }

  /** The WS49 fixture: the live pair as a TRUST resume restores it, the one-shot as production. */
  private static final class Fixture {
    final byte[][] served = {SNAPSHOT_PP};
    final Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    final BlockValidator validator =
        new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), -1, true);
    final GovernanceTracker gov = new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY);
    final GovernanceEnactor enactor;
    final RatifyMonitor monitor;

    Fixture() {
      validator.setEnactedProtocolMajor(
          () -> Math.toIntExact(Enact.protocolVersionOf(served[0]).major()));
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
              GovernanceBoot.oneShotEnactSink(
                  validator, mempool, (epoch, pp) -> {}, pp -> served[0] = pp, gov));
      enactor.adoptSnapshotRatifyState(
          new com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.DecodedRatifyState(
              EPOCH3_PP, 0L, GovRelation.ROOT, List.of(), List.of(), false));
      monitor =
          RatifyMonitor.pointAware(
              EPOCHS,
              BOOTSTRAP_EPOCH,
              GovRelation.ROOT,
              () -> GovState.EMPTY,
              () -> VoteDelegationState.EMPTY,
              c -> 0L,
              Map::of,
              () -> served[0],
              epoch -> emptyInputs(),
              (epoch, pp) -> {});
    }

    boolean resumeOneShot(long settledSlot) {
      return GovernanceBoot.resumeOneShot(
          enactor, point(settledSlot), validator, mempool, pp -> served[0] = pp);
    }

    /**
     * Install a freeze for {@code epoch} carrying {@code pp}, then hand over as ValidationStage.
     */
    void installFreezeAndResume(boolean ratifyEnact, long epoch, byte[] pp) {
      byte[] payload =
          PulserFreezeSidecarCodec.encode(
              epoch, GovState.EMPTY, emptyInputs(), pp, GovRelation.ROOT);
      Point settled = Point.at(epoch * 100, new byte[32]);
      assertTrue(monitor.installPulserSidecar(settled, payload), "fixture: the freeze installs");
      monitor
          .installedPParams(epoch)
          .ifPresent(
              installed ->
                  GovernanceBoot.resumeFromFreeze(
                      ratifyEnact,
                      enactor,
                      new LedgerPoint(settled.slotNo(), settled.hash()),
                      epoch,
                      validator,
                      mempool,
                      () -> served[0],
                      p -> served[0] = p,
                      installed));
    }
  }

  private static Inputs emptyInputs() {
    return new Inputs(
        new DRepStakeDistribution(Map.of()),
        cred -> false,
        List.of(),
        0L,
        new CommitteeState(List.of(), Ratio.ZERO, false, false),
        id -> 0L,
        0L);
  }

  private static com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState
      emptySeed() {
    return new com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState(
        GovState.EMPTY,
        Map.of(),
        Ratio.of(1, 2),
        Map.of(),
        List.of(
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            java.util.Optional.empty()),
        new DRepStakeDistribution(Map.of()),
        Map.of(),
        Map.of());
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
