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
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS49 item 1. With {@code -Dcardano.bean.ratify.enact}, the recurring monitor APPLIES each
 * boundary's candidate to the served pparams/validator/mempool, so a run that never restarts serves
 * the latest enacted array. A TRUST resume's one-shot {@link GovernanceEnactor} only knows the
 * bootstrap boundary ({@code E+1}: {@link GovernanceBoot#resumeOneShot} narrows it to the
 * snapshot-restored consumers, but it still re-delivers {@code E+1}), so between the resume and the
 * next crossed boundary the resumed node serves/validates/admits under stale {@code E+1} pparams
 * while a never-restarted twin is already on a later boundary's array.
 *
 * <p>The installed pulser-freeze sidecar already carries the latest enacted array for the settled
 * epoch ({@link RatifyMonitor#installedPParams}). {@link
 * GovernanceBoot#resumeServedPParamsFromFreeze} hands it to the same three snapshot-restored
 * consumers, then narrows the one-shot to a true no-op so it cannot re-deliver {@code E+1} over it.
 *
 * <p>(−) A resume two boundaries past the snapshot: the freeze's latest array is served, and the
 * one-shot's first fire changes nothing. (+) A resume not yet past the bootstrap boundary: the fix
 * is a no-op and the one-shot still reaches the boundary normally, as WS46 left it.
 */
final class Regression_ws49_trust_resume_serves_the_latest_enacted_pparams {

  /** epochOf(slot) = slot / 100. The snapshot is in epoch 2; the one-shot's boundary is 3. */
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);

  private static final long BOOTSTRAP_EPOCH = 2;

  /** The snapshot's served pparams: PV9, nOpt 500. */
  private static final byte[] SNAPSHOT_PP = pparams(9, 500);

  /** What the snapshot's RatifyState enacts entering epoch 3 (the one-shot's stale answer). */
  private static final byte[] EPOCH3_PP = pparams(9, 510);

  /** What the chain enacted since, held by the freeze installed at the settled point (epoch 5). */
  private static final byte[] EPOCH5_PP = pparams(10, 530);

  @Test
  void aResumeTwoBoundariesPastTheSnapshotServesTheFreezesLatestPparamsNotTheOneShots() {
    Fixture f = new Fixture();

    boolean held = f.resumeOneShot(520); // settled epoch 5, two boundaries past the bootstrap
    assertTrue(held, "fixture: epoch 5 is past the one-shot's boundary");

    f.installFreezeAndResumeFromIt(5, EPOCH5_PP);
    f.enactor.applyBlock(point(521), new byte[0]); // the one-shot's first (and only) replayed block

    assertArrayEquals(
        EPOCH5_PP, f.served[0], "the freeze's latest enacted pparams, not the one-shot's E+1");
    assertEquals(10, f.mempool.protocolMajor(), "the mempool takes major 10, from the freeze");
  }

  /**
   * C5-PP: with {@code -Dcardano.bean.ratify.enact} unset (ON by default now) the resume path
   * ValidationStage takes ({@link GovernanceBoot#resumeFromFreeze}) hands the freeze's WHOLE array
   * to the served pparams and the validator, not only its protocol version.
   */
  @Test
  void theShippedDefaultResumeHandsTheFreezesWholeArray() {
    String previous = System.getProperty("cardano.bean.ratify.enact");
    System.clearProperty("cardano.bean.ratify.enact");
    try {
      Fixture f = new Fixture();
      assertTrue(f.resumeOneShot(520));
      byte[] payload =
          PulserFreezeSidecarCodec.encode(
              5, GovState.EMPTY, emptyInputs(), EPOCH5_PP, GovRelation.ROOT);
      Point settled = Point.at(500, new byte[32]);
      assertTrue(f.monitor.installPulserSidecar(settled, payload));
      byte[] installed = f.monitor.installedPParams(5).orElseThrow();
      GovernanceBoot.resumeFromFreeze(
          com.zw3rk.bean.ledger.conway.Enact.ratifyEnactConfigured(),
          f.enactor,
          new LedgerPoint(settled.slotNo(), settled.hash()),
          5,
          f.validator,
          f.mempool,
          () -> f.served[0],
          p -> f.served[0] = p,
          installed);
      f.enactor.applyBlock(point(521), new byte[0]);

      assertArrayEquals(EPOCH5_PP, f.served[0], "the freeze's array, not only its major");
      assertEquals(
          SnapshotLoader.protocolParamsFromArray(EPOCH5_PP),
          f.validator.protocolParamsForEpoch(5).orElseThrow(),
          "the validator judges under it");
    } finally {
      if (previous != null) {
        System.setProperty("cardano.bean.ratify.enact", previous);
      }
    }
  }

  /** C5-PP: a resume that installs no sidecar leaves the parameters unknown from its epoch. */
  @Test
  void aResumeWithoutASidecarMarksTheParametersUnknown() {
    Fixture f = new Fixture();
    f.validator.setEpochOfSlot(EPOCHS::epochOf);
    assertEquals(null, f.validator.protocolParamsUncertainty(5));
    GovernanceBoot.markResumeWithoutSidecar(f.validator, 5, 520);
    assertTrue(f.validator.protocolParamsUncertainty(5).contains("TRUST resume"));
    assertTrue(f.validator.protocolParamsUncertainty(9).contains("TRUST resume"), "and after");
    assertEquals(null, f.validator.protocolParamsUncertainty(4), "not before");
  }

  @Test
  void aResumeBeforeTheBoundaryIsUnaffectedAndTheOneShotStillReachesIt() {
    Fixture f = new Fixture();

    boolean held = f.resumeOneShot(250); // settled epoch 2: the boundary is still ahead
    assertFalse(held, "fixture: epoch 2 has not crossed the boundary");

    // No freeze pparams exist yet to hand over; the fix must not disarm the one-shot.
    f.installFreezeAndResumeFromIt(2, new byte[0]);
    f.enactor.applyBlock(point(300), new byte[0]); // the crossing block fires the one-shot

    assertArrayEquals(EPOCH3_PP, f.served[0], "the one-shot still reaches the boundary normally");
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
    final RatifyMonitor monitor;

    Fixture() {
      LedgerState ls = new LedgerState();
      sigma = new LedgerStateTracker(ls, EPOCHS);
      gov = new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY);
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
      // A minimal monitor whose freeze(epoch) is set directly via installPulserSidecar below —
      // production wires this from FullNodeMain.buildRatifyMonitor; the fixture only needs the
      // part WS49 touches (installedPParams over an installed freeze).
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
     * Install a decodable freeze for {@code epoch} carrying {@code pp} (empty = no freeze pparams),
     * then run WS49's fix over it exactly as {@code ValidationStage} does after a successful
     * install.
     */
    void installFreezeAndResumeFromIt(long epoch, byte[] pp) {
      byte[] payload =
          PulserFreezeSidecarCodec.encode(
              epoch, GovState.EMPTY, emptyInputs(), pp, GovRelation.ROOT);
      Point settled = Point.at(epoch * 100, new byte[32]);
      assertTrue(monitor.installPulserSidecar(settled, payload), "fixture: the freeze installs");
      monitor
          .installedPParams(epoch)
          .ifPresent(
              installed ->
                  GovernanceBoot.resumeServedPParamsFromFreeze(
                      enactor,
                      new LedgerPoint(settled.slotNo(), settled.hash()),
                      epoch,
                      validator,
                      mempool,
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
