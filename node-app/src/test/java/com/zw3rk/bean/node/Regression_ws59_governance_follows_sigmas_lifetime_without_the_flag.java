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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS59 item 2. On a snapshot boot WITHOUT {@code -Dcardano.bean.ratify.enact}, governance's {@code
 * govActionLifetime} supplier read the served pparams ({@code SnapshotNodeQueryState}), which only
 * the flag-gated enact sink ever writes — so after the first boundary governance never learned of a
 * later enacted lifetime change, while σ ({@link
 * com.zw3rk.bean.ledger.conway.LedgerState#govActionLifetime()}) already does (WS58, via
 * {@code RatifyMonitor.enactedParameterUpdatesForEpoch}, wired unconditionally). {@code
 * GovernanceBoot#buildRatifyMonitor} must instead point governance's supplier at the same
 * enacted-chain source σ uses, so the two agree regardless of the flag.
 *
 * <p>The fixture mirrors {@code Regression_ws41_m1_fork_path_follows_ratify_enact_flag}: a minimal
 * {@code GovernanceBoot.buildRatifyMonitor} wiring with no snapshot query state, so the OLD served-
 * pparams source can never move (modelled directly, by seeding the tracker with a supplier that
 * never changes — exactly a snapshot's served pparams without the flag). The flag is off throughout
 * (=false, the escape hatch; on by default since C5-PP).
 */
final class Regression_ws59_governance_follows_sigmas_lifetime_without_the_flag {

  private static final String PROPERTY = "cardano.bean.ratify.enact";
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP = 4;
  private static final long E = BOOTSTRAP + 1; // firstEpoch
  private static final int MAJOR = 10;
  private static final long GENESIS_LIFETIME = 100;
  private static final long NEW_LIFETIME = 3;

  @Test
  void aSnapshotBootWithoutTheFlagStillFollowsTheEnactedLifetime() {
    String previous = System.getProperty(PROPERTY);
    try {
      System.setProperty(PROPERTY, "false"); // the escape hatch (on by default since C5-PP)

      GovState gov = GovState.seeded(Map.of(proposalId(), procedure(lifetimeChange())), Map.of());
      // The supplier models a snapshot boot's ORIGINAL wiring: it reads the served pparams, which
      // without the flag nothing but this fixture ever sets — i.e. a source that never moves on its
      // own. buildRatifyMonitor below must replace it.
      GovernanceTracker governanceTracker =
          new GovernanceTracker(
              gov, VoteDelegationState.EMPTY, EPOCHS::epochOf, () -> GENESIS_LIFETIME);

      LedgerStateTracker ledgerStateTracker = new LedgerStateTracker();
      ledgerStateTracker.ledgerState().seedGovActionLifetime(GENESIS_LIFETIME);

      GovernanceBoot.RatifySeed seed =
          new GovernanceBoot.RatifySeed(
              EPOCHS,
              BOOTSTRAP,
              GovRelation.ROOT,
              () -> pparams(MAJOR, GENESIS_LIFETIME),
              bestEffortInputs(),
              pp -> {
                /* adoptCandidatePParams: nothing else consumes it in this fixture */
              },
              "test",
              (g, o) -> {
                /* adoptOutcome: nothing else consumes it in this fixture */
              });

      RatifyMonitor monitor =
          GovernanceBoot.buildRatifyMonitor(
              seed, governanceTracker, ledgerStateTracker, null, null, null);

      // Entering E, the candidate enacts the lifetime change; RatifyMonitor.applyBlock adopts it
      // (WS59 item 2) from that SAME candidate array. A single ask, like production's own first
      // monitored boundary always is (a from-genesis boot's era-entry pulser, or a snapshot boot's
      // decoded RatifyState, each answer their OWN first boundary from a fixed source rather than a
      // live tally — see GovernanceBoot#buildRatifyMonitor's seedEmptyEraEntryPulser /
      // seedSnapshotOutcome): candidateForEpoch's freeze-and-retarget bookkeeping is written on an
      // epoch's FIRST ask and read by every later one, so a second, out-of-order ask for the SAME
      // epoch in a fixture with no true prior-epoch freeze (as this minimal one has none) does not
      // reproduce that first ask's answer. σ and governance agreeing on a LIVE tally across a real
      // multi-boundary chain is Regression_ws58_sigma_follows_the_enacted_gov_action_lifetime's own
      // job; this fixture isolates the WIRING this item fixes.
      monitor.applyBlock(point(E), new byte[0]);
      assertEquals(
          NEW_LIFETIME,
          monitor.currentGovActionLifetime(),
          "fixture: the monitor's own enacted-chain lifetime follows P1");

      // A proposal tabled after the boundary must carry the SAME lifetime governance gives it. A
      // LATER point, still in epoch E: monitor.applyBlock's own onOutcome already pruned P1 out of
      // governanceTracker at point(E) itself (pruneRatified commits a checkpoint there when
      // governance has not folded that exact point yet, as this fixture — unlike the production
      // composite, where governance always folds a block before the monitor sees it — has not).
      LedgerPoint pxPoint = new LedgerPoint(point(E).slot() + 1, new byte[32]);
      governanceTracker.applyBlock(pxPoint, Ws58ChainFixtures.block(new byte[][] {pxBody()}));
      GovState.ProposalMeta meta = governanceTracker.govState().proposalMeta(pxId()).orElseThrow();
      assertEquals(
          E + NEW_LIFETIME,
          meta.expiresAfter(),
          "governance must follow the same enacted-chain source sigma uses, flag or no flag");
    } finally {
      if (previous == null) {
        System.clearProperty(PROPERTY);
      } else {
        System.setProperty(PROPERTY, previous);
      }
    }
  }

  private static java.util.function.LongFunction<Inputs> bestEffortInputs() {
    return epoch ->
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(),
            0L,
            // healthy=true: RatifyThresholds.committeeGate returns NoVotingThreshold (auto-reject)
            // for an unhealthy, non-bootstrap committee regardless of the threshold value — this
            // fixture needs the proposal to actually enact, not just to clear a zero threshold.
            new CommitteeState(List.of(), Ratio.ZERO, false, true),
            id -> 1_000_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  /** {@code protocol_param_update { 29: NEW_LIFETIME }}. */
  private static GovAction lifetimeChange() {
    byte[] update =
        new CborWriter().writeMapHeader(1).writeUInt(29).writeUInt(NEW_LIFETIME).toByteArray();
    return new Governance.GovAction.ParameterChange(Optional.empty(), update, Optional.empty());
  }

  private static ProposalProcedure procedure(GovAction action) {
    return new ProposalProcedure(0, new byte[0], action);
  }

  private static GovActionId proposalId() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return new GovActionId(tx, 0);
  }

  /** {@code transaction_body { 0: [], 1: [], 2: 0, 20: [ [deposit, reward, [6], anchor] ] } }. */
  private static byte[] pxBody() {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(20)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(2_000_000L)
            .writeBytes(filled(29, 0xE1))
            .writeArrayHeader(1)
            .writeUInt(6); // InfoAction
    w.writeArrayHeader(2).writeText("u").writeBytes(filled(32, 2)); // anchor
    return w.toByteArray();
  }

  private static GovActionId pxId() {
    return new GovActionId(com.zw3rk.bean.ledger.conway.ConwayTx.txId(pxBody()), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint point(long epoch) {
    return new LedgerPoint(
        EPOCHS.shelleyFirstSlot()
            + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength(),
        new byte[32]);
  }

  /**
   * Conway PParams, 31 fields, ALL voting thresholds ZERO so the tabled proposal is vacuously
   * ratified with no votes, no stake and no committee (mirrors {@code
   * Regression_ws41_m1_fork_path_follows_ratify_enact_flag}).
   */
  private static byte[] pparams(int major, long lifetime) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    w.writeUInt(0); // 0 minFeeA
    w.writeUInt(0); // 1 minFeeB
    w.writeUInt(0); // 2 maxBlockBodySize
    w.writeUInt(0); // 3 maxTxSize
    w.writeUInt(0); // 4 maxBlockHeaderSize
    w.writeUInt(0); // 5 keyDeposit
    w.writeUInt(0); // 6 poolDeposit
    w.writeUInt(0); // 7 eMax
    w.writeUInt(0); // 8 nOpt
    zeroRational(w); // 9 a0
    zeroRational(w); // 10 rho
    zeroRational(w); // 11 tau
    w.writeArrayHeader(2).writeUInt(major).writeUInt(0); // 12 protocolVersion
    w.writeUInt(0); // 13 minPoolCost
    w.writeUInt(0); // 14 coinsPerUTxOByte
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    zeroRational(w);
    zeroRational(w);
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 18 maxBlockExUnits
    w.writeUInt(0); // 19 maxValSize
    w.writeUInt(0); // 20 collateralPercentage
    w.writeUInt(0); // 21 maxCollateralInputs
    zeroThresholds(w, 5); // 22 poolVotingThresholds
    zeroThresholds(w, 10); // 23 dRepVotingThresholds
    w.writeUInt(0); // 24 committeeMinSize
    w.writeUInt(0); // 25 committeeMaxTermLength
    w.writeUInt(lifetime); // 26 govActionLifetime
    w.writeUInt(0); // 27 govActionDeposit
    w.writeUInt(0); // 28 dRepDeposit
    w.writeUInt(0); // 29 dRepActivity
    zeroRational(w); // 30 minFeeRefScriptCostPerByte
    return w.toByteArray();
  }

  private static void zeroThresholds(CborWriter w, int n) {
    w.writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      zeroRational(w);
    }
  }

  private static void zeroRational(CborWriter w) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
  }
}
