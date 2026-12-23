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

import static com.zw3rk.bean.node.FullNodeMain.MAX_LOVELACE_SUPPLY;
import static com.zw3rk.bean.node.FullNodeMain.spoVotingPoolStakes;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotLedgerStateFactory;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.FullNodeMain.GovernanceWiring;
import com.zw3rk.bean.node.FullNodeMain.LiveCommittee;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LedgerReadGate;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Governance boot wiring for {@link FullNodeMain}: the governance tracker and its seed, the
 * one-shot enactment sinks, the ratify monitor and its recurring inputs, and binding the live
 * ledger into the local state queries.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain} (a pure move; no behaviour change). The
 * logger keeps {@code FullNodeMain}'s name so the log lines are unchanged. The static helpers that
 * tests call as {@code FullNodeMain.xxx} keep a delegating static there.
 */
final class GovernanceBoot {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private GovernanceBoot() {}

  /**
   * Feed {@code pp}'s enacted protocol major to the DRep-delegation indexes. Same number the block
   * path reads from served pparams ({@link BlockValidator#enactedProtocolMajorOrDefault}), not the
   * header signal. A crossing into major 10 migrates once; the same major again does not.
   */
  /**
   * #6379: the stake-pool key hashes the boundary just crossed retired — {@code sigma}'s
   * accumulation over every tick of its last advance (a multi-epoch jump must not lose a pool
   * retired in an earlier, empty epoch to the last tick's empty set). Only the Dijkstra POOLREAP
   * under {@code W51A} records a reaped set (and cleans the votes); every other boundary leaves the
   * votes tabled, as the rc-2026w51 and Conway pins do. Empty when unreadable — logged, never
   * silent: a swallowed failure here would resurrect a retired pool's vote unnoticed.
   */
  private static java.util.List<byte[]> retiredPoolIds(LedgerStateTracker sigma) {
    if (sigma == null) {
      return java.util.List.of();
    }
    try {
      com.zw3rk.bean.ledger.conway.LedgerState ledger = sigma.ledgerState();
      if (ledger == null
          || !ledger.leiosPrototype().atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W51A)) {
        return java.util.List.of();
      }
      java.util.Set<String> reaped = sigma.reapedPoolIdsAtLastBoundary();
      if (reaped.isEmpty()) {
        return java.util.List.of();
      }
      java.util.List<byte[]> ids = new java.util.ArrayList<>(reaped.size());
      for (String hex : reaped) {
        ids.add(HexFormat.of().parseHex(hex));
      }
      return ids;
    } catch (RuntimeException unreadable) {
      LOG.log(
          System.Logger.Level.WARNING,
          "governance: the boundary's retired-pool ids could not be read; its stake-pool votes"
              + " stay tabled this boundary: "
              + unreadable);
      return java.util.List.of();
    }
  }

  /**
   * #6379: drop the stake-pool votes of the pools the boundary at {@code point} retired, from
   * {@code tracker}'s tabled proposals (point-aware: the undo seals in {@code point}'s checkpoint,
   * and the crossing block's own post-tick votes stand). A failure is logged, not swallowed — the
   * votes staying tabled is a divergence the operator must see.
   */
  private static void dropRetiredPoolVotes(
      LedgerStateTracker sigma, GovernanceTracker tracker, LedgerPoint point) {
    if (sigma == null || tracker == null || point == null) {
      return;
    }
    try {
      java.util.List<byte[]> ids = retiredPoolIds(sigma);
      if (!ids.isEmpty()) {
        tracker.dropRetiredStakePoolVotes(point, ids);
      }
    } catch (RuntimeException unreadable) {
      LOG.log(
          System.Logger.Level.WARNING,
          "governance: dropping the retired pools' stake-pool votes at "
              + point
              + " failed; the votes stay tabled this boundary: "
              + unreadable);
    }
  }

  private static void adoptDelegatedProtocolMajor(GovernanceTracker tracker, byte[] pp) {
    if (tracker == null || pp == null) {
      return;
    }
    try {
      tracker.setProtocolMajor(Math.toIntExact(Enact.protocolVersionOf(pp).major()));
    } catch (RuntimeException unreadable) {
      // Keep the previous major. Guessing 10 would skip the bootstrap migration.
    }
  }

  /**
   * The governance tracker hands each enacted major to σ's DRep-delegation index, so both indexes
   * migrate together. Moved out of {@link ValidationStage} (WS56): a from-genesis boot attaches it
   * before its rebuild folds the chain, so a major enacted in the local history reaches σ as it did
   * on the cold fold.
   */
  static void followDRepMajor(GovernanceTracker governance, LedgerStateTracker sigma) {
    governance.onDRepProtocolMajor(
        major ->
            sigma.setDRepDelegationProtocolMajor(
                major, governance.delegationState().registeredDReps()));
    // CN18: the major the crossing block's own tick adopted reaches σ inside that block's frame.
    sigma.followDRepMajorAtTick(governance::tickMajorFor);
  }

  /**
   * Boot stage: the HE-B1 recurring-RATIFY monitor (and, behind its flag, the enact sink).
   *
   * <p><b>K-ENACTSEED.</b> This block used to be guarded by {@code govSeed != null && … &&
   * snapshotQueryState != null} — i.e. by a SNAPSHOT — and the guard also covered the single line
   * that installs {@link LedgerStateTracker#setEnactedIdsForEpoch}. From genesis {@code govSeed} is
   * always null ({@code snapshotStateBytes} is null, so {@code decodeGovernanceSeed} is never
   * called), so the tracker kept its default {@code e -> List.of()} and the deposit of an ENACTED
   * governance action was never returned to its return account. Two things are separated here:
   *
   * <ul>
   *   <li>the <b>monitor</b> — armed from whichever {@link RatifySeed} this boot has (snapshot or
   *       conway-genesis) — and with it the enacted-ids source the deposit return needs;
   *   <li>the <b>pparam-enact sink</b> and the enacted-protocol-major supplier, which write into
   *       the N2C-served state and the block validator and therefore still require a snapshot.
   * </ul>
   */
  static RatifyMonitor buildRatifyMonitor(
      RatifySeed ratifySeed,
      GovernanceTracker governanceTracker,
      LedgerStateTracker ledgerStateTracker,
      SnapshotNodeQueryState snapshotQueryState,
      BlockValidator blockValidatorForEnact,
      Mempool mempoolForEnact) {
    // HE-B1: the recurring-RATIFY MONITOR — run RATIFY each epoch boundary on the LIVE
    // ratification distributions (vs the one-shot GovernanceEnactor on the snapshot's frozen
    // ones)
    // and LOG the candidate enacted pparams for the cardano-node cross-check soak. Monitor-only:
    // it
    // never applies them or removes the ProposalDepositIncorrect carve-out — that flip is gated
    // on
    // the soak (enacting wrong pparams forks the node). See RatifyMonitor / the
    // conway-governance-
    // pparam-enactment sub-plan. The live DRep-stake + SPO inputs come from the governance/ledger
    // trackers; the committee/expiry inputs are the seed's best-effort
    // (RatifySeed.bestEffortInputs).
    //
    // WS74: the served major reaches the block validator first, whether or not the monitor can be
    // armed below. It used to be wired after the early return, so a snapshot boot without a RATIFY
    // seed or trackers (fail-soft paths) judged every block under the compiled-in PV11.
    wireServedProtocolMajor(blockValidatorForEnact, snapshotQueryState);
    if (ratifySeed == null || governanceTracker == null || ledgerStateTracker == null) {
      if (ledgerStateTracker != null) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚖️  no RATIFY seed (no snapshot governance state, and no conway-genesis voting"
                + " thresholds beside the shelley genesis) — the recurring monitor stays OFF and"
                + " an ENACTED governance action's deposit is returned only when the action later"
                + " EXPIRES, not at enactment (K-ENACTSEED). sigma is low by those deposits until"
                + " then.");
      }
      return null;
    }
    final LedgerStateTracker lst = ledgerStateTracker;
    final RatifySeed seed = ratifySeed;
    // HE-B1 flip: the recurring monitor APPLIES each boundary's candidate enacted pparams to the
    // served state + phase-1 validation + mempool (the same consumers the one-shot
    // GovernanceEnactor feeds). C5-PP (2026-11-14, owner "fix and flip everything"): ON by
    // default. Off, a snapshot boot validated for ever under the snapshot's parameters: the live
    // preprod producer judged txs under the 16.5M maxTxExUnits.mem that preprod raised to 17.5M at
    // epoch 305, which the C5 ENFORCE gate would have refused. Upstream every rule reads the
    // ledger state's curPParams, replaced at each EPOCH (cardano-ledger a8202cd7f3
    // Conway/Rules/Epoch.hs:327). -Dcardano.bean.ratify.enact=false keeps the snapshot's
    // parameters (major only follows), and the validator then holds, never refuses, where they may
    // be stale (markUnappliedEnactment). The RATIFY-enact shadow keeps checking the candidate.
    boolean ratifyEnact = Enact.ratifyEnactConfigured();
    // In lock-step: with recurring enactment applying, enforce ProposalDepositIncorrect on the
    // follow path (the served govActionDeposit now tracks the network — carve-out removed).
    if (blockValidatorForEnact != null) {
      blockValidatorForEnact.setRatifyEnact(ratifyEnact);
    }
    final SnapshotNodeQueryState sqs = snapshotQueryState;
    // WS59 item 3: split out from ratifyEnactSink below, MINUS the reward-parameter staging — σ's
    // own rollback (LedgerState's undo-log, WS58) already reverts that correctly when the blocks of
    // an undone boundary roll back through the normal BlockSink composite, so re-staging it here
    // too would be a second, unjournaled writer of σ's internal state outside any block frame.
    // These three consumers are NOT part of that composite (the served pparams, the block
    // validator and the mempool sit outside it), so nothing else reverts them: WS58 made
    // RatifyMonitor.rollbackTo put back its OWN relation/committee/parameter-holder, but the
    // served/validator/mempool trio — the actual consensus-visible effect of the flag — was still
    // left on the POST-boundary values after a rollback across the boundary that applied them.
    // Reused for both directions (trackConsensusParams below) so they can never disagree about what
    // "apply this array for this epoch" means.
    java.util.function.BiConsumer<Long, byte[]> consensusParamsSink =
        ratifyEnact && sqs != null
            ? (effectiveEpoch, pp) -> {
              // L-ENACT2: decode first and commit the N2C-served blob LAST (below), exactly like
              // the one-shot sink, so a partial fan-out never serves pparams that validation and
              // admission do not use. RatifyMonitor re-delivers the same candidate on a throw.
              ProtocolParams en = SnapshotLoader.protocolParamsFromArray(pp);
              if (blockValidatorForEnact != null) {
                blockValidatorForEnact.refreshProtocolParams(
                    effectiveEpoch, en, enactedMajorOrNull(pp)); // phase-1 + fork history
              }
              if (mempoolForEnact != null) {
                // BEAN-AR2-26: and the enacted MAJOR, not just the scalars. -41 threaded it
                // through the block path only, so the mempool kept costing phase-2 scripts at
                // the compiled-in constant — admitting (or refusing) on different terms than
                // the block path would then apply. Same source as the pparams beside it.
                //
                // WS51 L5: pparams and major are applied in ONE atomic pass (arm once, publish
                // both, one rebuild) — setProtocolParams then setProtocolMajor separately left a
                // window where a concurrent forge read paired the NEW pparams with the OLD major,
                // and paid two full O(pool) rebuilds at every hard-fork boundary.
                try {
                  int enactedMajor = Math.toIntExact(Enact.protocolVersionOf(pp).major());
                  mempoolForEnact.setProtocolParamsAndMajor(en, enactedMajor);
                  // The block path reads BlockValidator.enactedProtocolMajorOrDefault (served
                  // pparams). The header signal is not authority (ProtocolVersionEnactor). The
                  // same enacted major must reach the delegation indexes, not only the mempool.
                  governanceTracker.setProtocolMajor(enactedMajor);
                } catch (RuntimeException unreadable) {
                  // Leave the previous major in place rather than guess; the block path's own
                  // supplier falls back the same way. pparams must still update — admission must
                  // not stay on stale scalars just because the major read failed.
                  mempoolForEnact.setProtocolParams(en);
                }
              }
              // N2C-served pparams (GetCurrentPParams) — committed last. HC21 F5: keyed by the
              // epoch this boundary (or, on a rollback, the boundary it undoes) enters.
              sqs.enactInEpoch(effectiveEpoch, pp);
            }
            // WS76 F2 (owner decision 2026-10-01): without the flag every other candidate parameter
            // stays deferred, but the protocol MAJOR the monitor enacts reaches the same consumers
            // it already reaches in governance (adoptDelegatedProtocolMajor in the sink below).
            : enactedMajorSinkInEpoch(
                blockValidatorForEnact,
                mempoolForEnact,
                sqs == null ? null : sqs::protocolParametersCbor,
                sqs == null ? null : sqs::enactInEpoch);
    // The enact sink writes the candidate pparams into the CONSENSUS-VISIBLE consumers, so it stays
    // gated on both the flip flag AND a snapshot (there is nothing to write into without one).
    java.util.function.BiConsumer<Long, byte[]> ratifyEnactSink =
        ratifyEnact && sqs != null
            ? (effectiveEpoch, pp) -> {
              // L-RWPP: the reward calculation's rho/tau/a0/nOpt, for the reward of the epoch
              // these pparams are in force for (upstream's prevPParams) — not the next update.
              lst.stageEnactedRewardParams(effectiveEpoch, pp);
              consensusParamsSink.accept(effectiveEpoch, pp);
            }
            : consensusParamsSink; // WS76 F2: the major only (see consensusParamsSink)
    // …but the seed always sees the candidate, so a from-genesis boot's own pparams chain advances
    // with its ratification chain (see RatifySeed.adoptCandidatePParams). A no-op on the snapshot
    // arm, so this composition leaves that path byte-identical.
    final java.util.function.BiConsumer<Long, byte[]> consensusSink = ratifyEnactSink;
    // C5-PP: on a snapshot boot with -Dcardano.bean.ratify.enact=false the validator keeps the
    // snapshot's parameters. A boundary that enacts other ones (after the one-shot's, which the
    // GovernanceEnactor applies) makes them unknown from there on.
    final BlockValidator floorValidator =
        !ratifyEnact && sqs != null ? blockValidatorForEnact : null;
    final long firstMonitoredBoundary = seed.bootstrapEpoch() + 1;
    final java.util.function.BiConsumer<Long, byte[]> sink =
        (effectiveEpoch, pp) -> {
          seed.adoptCandidatePParams().accept(pp);
          // Monitor-only and from-genesis do not enter the mempool branch above. The delegation
          // indexes still take the candidate major, or a from-genesis fold stays at major 9
          // after the chain has enacted 10. BlockValidator.enactedProtocolMajorOrDefault is the
          // block path's authority and is unwired without a snapshot (it would return the
          // compiled-in major 11). ProtocolVersionEnactor only observes the header signal.
          adoptDelegatedProtocolMajor(governanceTracker, pp);
          consensusSink.accept(effectiveEpoch, pp);
          if (floorValidator != null && effectiveEpoch > firstMonitoredBoundary) {
            markUnappliedEnactment(floorValidator, effectiveEpoch, pp);
          }
        };
    RatifyMonitor ratifyMonitor =
        RatifyMonitor.pointAware(
            seed.epochs(),
            seed.bootstrapEpoch(),
            seed.initialRelation(),
            governanceTracker::govState,
            governanceTracker::delegationState,
            c -> lst.ledgerState().utxoStakeOf(c) + lst.ledgerState().rewardBalanceOf(c),
            () -> spoVotingPoolStakes(lst),
            seed.currentPParams(),
            seed.bestEffortInputs(),
            sink,
            // L-GOVPRUNE: the boundary removes the enacted/expired proposals (and upstream's
            // siblings and descendants) from the live governance state, reorg-exactly. Not behind
            // -Dcardano.bean.ratify.enact: like the deposit return below, it follows the monitor's
            // enacted chain, and leaving a removed action tabled lets it ratify again.
            (point, outcome) -> {
              // L-RATFRZ: a committee change the chain just enacted must reach the NEXT boundary's
              // committee. Read the enacted actions before the prune below removes them.
              if (seed.committee() != null) {
                // NDC-B18: the members change with the block that folds this boundary.
                seed.committee().adoptingAt(point.slot());
              }
              seed.adoptOutcome().accept(governanceTracker.govState(), outcome);
              governanceTracker.pruneRatified(point, outcome.enactedIds(), outcome.expiredIds());
              // #6379 (W51A): Dijkstra POOLREAP also drops the votes of the pools retiring at
              // this boundary from every remaining proposal. The ledger tick that just ran
              // recorded them (Dijkstra rule only); the on-skip hook below carries the same drop
              // for a boundary whose tally is skipped.
              dropRetiredPoolVotes(lst, governanceTracker, point);
              // WS48: then EPOCH intersects the committee state with the committee just put in
              // force (Conway/Rules/Epoch.hs:345-347, a8202cd7f3), reorg-exactly at this block.
              if (seed.committee() != null) {
                governanceTracker.pruneCommitteeHotKeys(point, seed.committee().members().keySet());
              }
            });
    // CN18: the major the boundary enacts reaches governance before the crossing block's own
    // certificates fold (Epoch.hs:371-375 runs HARDFORK before BBODY). Kill switch for the
    // pre-fold order: -Dcardano.bean.crossing.major.prefold=false.
    if (!"false".equals(System.getProperty("cardano.bean.crossing.major.prefold"))) {
      ratifyMonitor.setOnDecidedBeforeFold(
          pp -> adoptDelegatedProtocolMajor(governanceTracker, pp));
    }
    // WS58: a rollback across a boundary puts the parameter array back where this seed keeps it
    // (the from-genesis holder; a no-op on a snapshot boot, whose served pparams are not the
    // monitor's).
    ratifyMonitor.trackParameters(seed.adoptCandidatePParams());
    // WS59 item 3: and re-deliver it to the served/validator/mempool trio too, the same sink the
    // forward enactment uses (a no-op without the flag, or without a snapshot).
    ratifyMonitor.trackConsensusParams(consensusParamsSink);
    // NDC-3/NDC-4: the constitution the seed was read from, for the GOV guardrails rule. In memory
    // only (RatifyMonitor.EnactedChain): a TRUST resume restores it from the installed freeze's
    // trailing constitution field instead — unknown (never guessed) when the payload predates
    // that field, until a boundary enacts a constitution or a fresh fold reads the snapshot.
    // TRUST-constitution: the seed carries the anchor with the hash (a snapshot that decoded both
    // halves), so the first export already names the enacted constitution; an anchorless seed boots
    // hash-only, exactly as before.
    if (seed.bootGuardrails() != null) {
      ratifyMonitor.bootGuardrails(seed.bootGuardrails().script(), seed.bootConstitutionAnchor());
    }
    if (seed.committee() != null) {
      // WS48: every freeze records the committee its seats are, and a TRUST resume's installed
      // freeze puts it back. WS49: also the live hot keys (captured pre-block, so postEnact's
      // fresh post-enactment membership is not crossed with a hot-key read that already includes
      // the crossing block's own certificate) and committeeMinSize, so postEnact can rebuild the
      // seats itself (committeeStateFrom) instead of re-reading bestEffortInputs live. Before any
      // freeze is seeded below.
      ratifyMonitor.trackCommittee(
          seed.committee()::membership,
          seed.committee()::restore,
          governanceTracker::committeeHotAuthorizations,
          seed.committeeMinSize());
      // NDC-B18 fix4: publish the epoch the monitor has entered (after its adopt and prune) so the
      // committee view of a point in a later epoch is BOUNDARY_PENDING, not the old pair.
      ratifyMonitor.setEnteredEpochSink(seed.committee()::enteredEpoch);
    }
    // WS57 L1 + #6379: the on-skip boundary cleanup — the committee-hot-key prune (needs only the
    // CURRENT committee, not the skipped outcome) and the retired-pool vote drop — installed
    // UNCONDITIONALLY, outside the committee gate above: a committee-less seed (or a boundary
    // before the committee exists) still retires pools at POOLREAP, and their votes must go at
    // that boundary all the same. Each half runs only when its input exists.
    ratifyMonitor.setPruneCommitteeHotKeysOnSkip(
        point -> {
          if (seed.committee() != null) {
            governanceTracker.pruneCommitteeHotKeys(point, seed.committee().members().keySet());
          }
          dropRetiredPoolVotes(lst, governanceTracker, point);
        });
    // #6379: the monitor's frozen pulser gets the same retired-pool vote drop (its pre-block
    // capture predates σ's POOLREAP tick), reading σ's accumulated reap at the boundary.
    ratifyMonitor.setRetiredPoolIdsAtBoundary(() -> retiredPoolIds(lst));
    // NDC fix5 (L2/R4): a boundary that skipped its tally leaves the committee view of its epoch
    // stale; the seam answers FALLBACK for those points until a tallied boundary or a sidecar.
    // C5-PP: and it leaves the protocol parameters unknown from that epoch on, since what the
    // boundary enacted was never applied: the block validator then holds a branch it would refuse
    // under the parameters it has, instead of refusing it as invalid. A rollback below the epoch
    // forgets the mark, and the re-crossing decides again.
    if (blockValidatorForEnact != null) {
      // C5-PP B2: an enactment the monitor gave up delivering leaves the validator on the
      // previous parameters for that epoch on.
      final BlockValidator abandonedJudge = blockValidatorForEnact;
      ratifyMonitor.setEnactAbandonedSink(epoch -> markAbandonedEnactment(abandonedJudge, epoch));
      // C5-PP N1: a boundary decided on inputs known to mislead the tally (DRep FALLBACK, empty SPO
      // stake, a committee with no hot key) where parameters are at stake leaves them unknown;
      // the crossing block, judged before the tip enters the epoch, asks the same question.
      ratifyMonitor.setSuspectDecisionSink(
          (why, epoch) -> abandonedJudge.markProtocolParamsUncertain(epoch, why));
      abandonedJudge.followDecisionSuspicion(
          ratifyMonitor::observedTipEpoch, ratifyMonitor::suspectTally);
      // C5-PP review-4 G2: and a partial σ (the stake the tally reads) makes such a boundary
      // suspect too.
      ratifyMonitor.setSigmaReadiness(lst::sigmaDependentStateReady);
    }
    if (seed.committee() != null || blockValidatorForEnact != null) {
      final BlockValidator paramsJudge = blockValidatorForEnact;
      ratifyMonitor.setBoundarySink(
          new RatifyMonitor.BoundarySink() {
            @Override
            public void skipped(long epoch) {
              if (seed.committee() != null) {
                seed.committee().skipped(epoch);
              }
              if (paramsJudge != null) {
                paramsJudge.markProtocolParamsUncertain(
                    epoch,
                    "the RATIFY monitor could not tally the boundary into epoch "
                        + epoch
                        + ", so what that boundary enacted is not known");
              }
            }

            @Override
            public void tallied(long epoch) {
              if (seed.committee() != null) {
                seed.committee().tallied(epoch);
              }
            }

            @Override
            public void rolledBack(long epoch) {
              if (seed.committee() != null) {
                seed.committee().rolledBack(epoch);
              }
              if (paramsJudge != null) {
                paramsJudge.forgetProtocolParamsUncertaintyAfter(epoch);
              }
            }
          });
    }
    {
      // sigma-8a (#31): return the deposits of the actions enacted each boundary
      // UNCONDITIONALLY — credited to each return account's reward balance inside the
      // boundary's undo frame (LedgerStateTracker.advanceEpochTo, after the freeze), the enact
      // counterpart of tickEpoch's expiry return. This is NOT the pparam-application flip
      // (which stays behind -Dcardano.bean.ratify.enact): upstream returns a removed action's
      // deposit at the removal boundary regardless of anything (Epoch.hs:314-335), and the old
      // "returned later when the action expires" consolation was DOUBLY false — an enacted
      // action is REMOVED, so the expiry pass never reaches it, and the from-genesis path
      // never tracked the deposit at all (sigma-8b). Measured on musashi: the two enacted
      // actions' 2e11 in never-returned deposits deflated bean's total active stake 0.24%,
      // under-paying EVERY pool's rewards every epoch until weight-adjacent seats transposed.
      // Double-return-safe: returnEnactedProposalDeposits removes the tracked entry, so the
      // expiry pass finds nothing.
      //
      // K-ENACTSEED: this is now installed on the from-genesis boot too. It used to sit inside a
      // snapshot-only guard, which made "UNCONDITIONALLY" true of the epoch-boundary CALL and
      // false of the WIRING — the from-genesis producer that this comment's own musashi
      // measurement came from never had a source installed at all.
      final RatifyMonitor rm = ratifyMonitor;
      lst.setEnactedIdsForEpoch(rm::enactedIdsForEpoch);
      // removedDueToEnactment: siblings and their descendants, returned in the same step as the
      // enacted ids (and therefore on the same side of SNAP). The tracked entry is consumed, so
      // the later expiry scan cannot pay them again.
      lst.setRemovedDueToEnactmentForEpoch(rm::removedDueToEnactmentForEpoch);
      // WS58: the pparams the boundary puts in force, as far as σ keeps them itself — the
      // govActionLifetime its deposit tracking uses. Like the deposit return, σ follows the
      // monitor's enacted chain on every boot, whatever -Dcardano.bean.ratify.enact says: the
      // flag gates only the consensus-visible pparams consumers of ratifyEnactSink above.
      lst.setEnactedParameterUpdatesForEpoch(rm::enactedParameterUpdatesForEpoch);
      // The reward keys (8-11, 38) register when sigma holds reward parameters (LedgerState), so a
      // maxSupply == 0 rotation, which has none, names no follower for them.
      com.zw3rk.bean.ledger.conway.EnactedParamUpdate.registerNonRewardFollower(
          com.zw3rk.bean.ledger.conway.LedgerState.SIGMA_FOLLOWER);
      // WS59 item 2: governance's OWN govActionLifetime supplier (constructed above from the
      // served pparams or the from-genesis holder — see liveGovActionLifetime) stays behind
      // -Dcardano.bean.ratify.enact on a snapshot boot, since only the flag-gated enact sink
      // ever writes to snapshotQueryState. Point it at the monitor's OWN tracked lifetime
      // instead — seeded from the SAME base liveGovActionLifetime reads (seed.currentPParams,
      // the served pparams or the from-genesis holder), then kept current by every boundary
      // regardless of the flag (like the deposit return). NOT σ's own LedgerState field: many
      // callers build a LedgerState without seeding it (seedGovActionLifetime is optional there,
      // #158), so reading it here would silently disable governance's proposal-meta capture on
      // any such boot instead of following this seed's own base value.
      try {
        rm.seedGovActionLifetime(
            com.zw3rk.bean.ledger.conway.SnapshotLoader.loadGovActionLifetime(
                seed.currentPParams().get()));
      } catch (RuntimeException unreadable) {
        LOG.log(
            System.Logger.Level.WARNING,
            "governance: the seed's base pparams carry no readable govActionLifetime; governance"
                + " starts unseeded (meta capture disabled until the first boundary enacts one): "
                + unreadable);
      }
      governanceTracker.setGovActionLifetime(rm::currentGovActionLifetime);
      // dRepActivity, the same way: seeded from the same base pparams, then the monitor's own
      // enacted chain, which is in force for a boundary block before governance folds it.
      try {
        rm.seedDRepActivity(dRepActivityOrUnknown(seed.currentPParams().get()));
      } catch (RuntimeException unreadable) {
        LOG.log(
            System.Logger.Level.WARNING,
            "governance: the seed's base pparams are unreadable; dRepActivity starts unknown: "
                + unreadable);
      }
      governanceTracker.setDRepActivity(rm::currentDRepActivity);
      // EPOCH counts a dormant epoch before the block that opens the epoch is applied
      // (Conway/Rules/Epoch.hs:345). The monitor decides it at that block's tick, from the
      // governance captured before the block and what the boundary removes.
      rm.setOnDormantEpoch(governanceTracker::countDormantEpoch);
      // The rest of the pulser's ledger inputs: proposal deposits as stake, and each pool's
      // reward account for the default vote of a pool that did not vote.
      rm.trackLedger(pulserLedger(lst));
      // WS58: and the enacted treasury withdrawals (Epoch.hs:303-304 applyEnactedWithdrawals):
      // registered accounts are credited, the treasury debited, in the same boundary frame.
      lst.setEnactedTreasuryWithdrawalsForEpoch(rm::enactedTreasuryWithdrawalsForEpoch);
      // A14: the same four answers, asked without changing the monitor, for the block judge's view
      // of the state after a boundary the tracker has yet to cross: the first block of an epoch
      // declares the treasury that boundary leaves, enacted withdrawals and returned deposits in.
      lst.setBoundaryGovernance(rm::boundaryGovernanceForEpoch);
      // Conway: after the deposit return (Epoch.hs:376 follows :331). W36: after SNAP.
      // Rewrites stake on the pre-block freeze. It does not change which gov snapshot is
      // stored, or which ids this boundary returns.
      lst.setAfterEpochTick(rm::refreshFreezeStake);
      com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.DecodedRatifyState ratify =
          governanceTracker.snapshotRatify();
      if (ratify != null) {
        // First boundary: the snapshot's own enacted/expired sets. No re-tally.
        rm.seedSnapshotOutcome(
            seed.bootstrapEpoch() + 1,
            new com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome(
                ratify.curPParams(),
                ratify.prevGovActionIds(),
                ratify.enacted(),
                ratify.expired()));
      } else if ("conway-genesis".equals(seed.origin()) && seed.bootstrapEpoch() == 0L) {
        // Conway/Translation.hs:71-83 at a8202cd7f3: era entry installs an empty completed
        // pulser. The boundary into epoch 1 enacts nothing. Bean's live boot has no separate
        // Conway-entry epoch, so this is only the from-genesis chain that starts at epoch 0.
        rm.seedEmptyEraEntryPulser(0L, seed.currentPParams().get(), seed.initialRelation());
      }
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            ratifyEnact && sqs != null
                ? "⚖️  recurring-RATIFY ENACT armed from the %s seed (HE-B1,"
                    + " -Dcardano.bean.ratify.enact) — APPLYING candidate pparams each boundary;"
                    + " enacted gov-action deposits are returned at enactment"
                : "🔬 recurring-RATIFY monitor armed from the %s seed (HE-B1, monitor-only — logs"
                    + " candidate pparams for the cardano-node soak); enacted gov-action deposits"
                    + " are returned at enactment",
            seed.origin()));
    // L-A4r-AHEAD: a candidate in E+1, while the tip is still in E, is judged under this monitor's
    // frozen pulser. Every boundary, not only the snapshot's futurePParams. A missing freeze is
    // unavailable on the fork path.
    //
    // WS38 M1: gated on ratifyEnact, like the enact sink above — the fork path and the live tip
    // must read the SAME parameter source. With the flag off (the shipped default) the monitor's
    // candidate is unverified/best-effort (class docs) and the live tip's served pparams stay on
    // the floor (the enact sink above is a no-op), so a fork wired to the frozen pulser could judge
    // a candidate under parameters the live path never adopts — including enacting a stricter
    // candidate the network did not, or missing a loosening one, and refusing a network fork across
    // that boundary (SinglePeerForkReorg always refuses STATE_UNAVAILABLE, so an unwired fork also
    // means "unavailable", not "the latest known parameters" — see forkForEpoch). With the flag on,
    // both paths follow the monitor.
    //
    // C5-PP B1: the monitor's array is the live tip's parameter source only on a snapshot boot
    // (sqs != null, the enact sink above). On a from-genesis boot its holder starts from the
    // built-in mainnet Conway baseline plus the conway-genesis keys, not the network's parameters,
    // and FromGenesisParamFollower feeds the validator instead: there the major-only wiring stays,
    // and LedgerStage replaces it with the follower's own decided parameters
    // (BlockValidator#followDecidedParameters).
    if (blockValidatorForEnact != null && ratifyEnact && sqs != null) {
      blockValidatorForEnact.followFrozenPulser(ratifyMonitor);
    } else if (blockValidatorForEnact != null) {
      // WS76 F2: without the flag the crossing block still takes the major the monitor decided
      // (the parameters stay on the floor, as the live tip's do).
      blockValidatorForEnact.followFrozenPulserMajor(ratifyMonitor);
      // C5-PP: on a snapshot boot with =false the floor sits beside a monitor deciding others.
      blockValidatorForEnact.setParamsFloorBesideMonitor(!ratifyEnact && sqs != null);
    }
    // WS80: GetProposals serves the pulser this monitor froze for the tip's epoch, as a stock node
    // serves its DRep pulser's proposals (Api/State/Query.hs:417-432 at a8202cd7f3).
    if (snapshotQueryState != null) {
      snapshotQueryState.bindPulserProposals(
          ratifyMonitor::pulserProposals, seed.epochs()::epochOf);
      // DEBUG-EPOCHSTATE (tag 8): the enacted chain (EnactState committee/version gates), the
      // constitution in force, the frozen pulsing inputs per epoch and the enacted withdrawals —
      // all refuse-gated by the splice when absent.
      snapshotQueryState.bindEnactedChain(ratifyMonitor::enactedChain);
      snapshotQueryState.bindConstitution(ratifyMonitor::constitutionInForce);
      snapshotQueryState.bindPulsingInputs(ratifyMonitor::pulsingInputsForEpoch);
      snapshotQueryState.bindEnactedWithdrawals(ratifyMonitor::enactedTreasuryWithdrawalsForEpoch);
    }
    // Q10: the block path, the mempool and (through it) the forge re-check judge a
    // HardForkInitiation's version against one source: the served protocol version, which every
    // enact sink above keeps current with and without -Dcardano.bean.ratify.enact and which the
    // block path's major is read from, and this monitor's enacted hard-fork root.
    //
    // G1 follow-up F1: a from-genesis boot serves no snapshot state. Its enacted parameters are the
    // seed's own chain (conway-genesis + the shelley-genesis version, lifted to 9.0 at the Conway
    // translation and advanced by this monitor's candidate at every boundary,
    // adoptCandidatePParams),
    // so that chain is the version source. Unwired, its mempool refused every HardForkInitiation as
    // unjudged for its whole run.
    //
    // M1: a chain behind a skipped or abandoned boundary is not a base (unknown until a tallied
    // boundary repairs it). L1: nor is a from-genesis version assumed at the Conway translation,
    // until the monitor has enacted a hard fork (a chain with a hard-fork root).
    java.util.function.Supplier<byte[]> enactedPParams =
        sqs != null ? sqs::protocolParametersCbor : seed.currentPParams();
    final RatifyMonitor monitorForBase = ratifyMonitor;
    final boolean versionAssumed = sqs == null && seed.conwayVersionAssumed();
    if (enactedPParams != null) {
      wireHardForkBase(
          blockValidatorForEnact,
          mempoolForEnact,
          enactedPParams,
          ratifyMonitor::enactedChain,
          chain ->
              monitorForBase.enactedChainStale()
                  || (versionAssumed && chain.relation().hardFork().isEmpty()));
      // NDC-3/NDC-4: the prev-action roots and the constitution's guardrails, of the same chain.
      // H1: on the from-genesis arm too. A base without the roots admitted a proposal whose parent
      // is neither the root nor tabled (InvalidPrevGovActionId upstream). From conway-genesis the
      // guardrails are not known, so only the roots are judged.
      // GOV_PREV_ACTION is enforced on the block path: roots of a chain that may be behind the
      // network's (M1) are not known, so a stale chain answers no view (admission then refuses,
      // the block path leaves the parent unjudged).
      // R1: the boot seed's relation is the exact one (a snapshot's pRoots; genesis from genesis);
      // a root the monitor enacted since is its own tally's.
      wireEnactedGovView(
          blockValidatorForEnact,
          mempoolForEnact,
          enactedPParams,
          ratifyMonitor::enactedChain,
          chain -> monitorForBase.enactedChainStale(),
          seed.initialRelation());
    }
    return ratifyMonitor;
  }

  /**
   * Q10: hand {@code blockValidator} and {@code mempool} one source of what a {@code
   * HardForkInitiation}'s version is compared with (see {@link LedgerValidator.HardForkBase}): the
   * protocol version of {@code servedPParams} (index 12 of the served array, major and minor) and
   * the hard-fork root of {@code enactedChain}. The same source for both, so that admission, the
   * forge re-check and the block path cannot disagree about a proposal.
   *
   * <p>The two must be of one instant ({@link RatifyMonitor.EnactedChain#standsAt}). The monitor
   * advances its chain at a boundary before the enact sinks serve that boundary's version, and a
   * root one boundary ahead of the version would refuse the valid proposal chained on the action
   * just enacted. In that window the chain's own version, published with its root, is the pair
   * (G1): the enact sinks are about to serve exactly it, and the mempool's rebuild inside the sink
   * (after its major moved) judges a held proposal chained on the action just enacted rather than
   * refuse it as unjudged.
   *
   * <p>That fallback is bounded to the window (F2): it is taken only when the chain's version is
   * one legal step ahead of the served one ({@code pvCanFollow(served, chain)}, the shape of a
   * boundary that enacted one hard fork, the only shape the window has: a hard fork is a delaying
   * action, so one boundary enacts at most one). Any other disagreement — a served version ahead of
   * the chain, or more than one step behind it, which needs a writer other than the enact sinks
   * (the one-shot enactor, a TRUST-resume freeze, a rollback ordering fault) — keeps the
   * served-version cross-check and answers unknown. Inside the bound the cross-check is dropped:
   * the pair answered is still one instant's (one volatile {@link RatifyMonitor.EnactedChain}), and
   * the served version is the one that pair's own enactment is about to serve.
   *
   * <p>The source answers {@code null}, "unknown", outside that bound, when the chain does not know
   * its version, when either supplier has nothing, or when the array is unreadable; the block path
   * then judges a proposal only against a tabled parent, and the mempool and the forge re-check
   * refuse what they cannot judge (G1). Known bounded gaps, each a refusal or an eviction, never an
   * admission: a rollback undo whose pre-boundary parameters were not captured publishes a chain of
   * unknown version (unknown until that boundary is re-crossed or the next one is enacted), and at
   * the Conway to Dijkstra crossing a rebuild driven by the tip's era (major 12) that runs before
   * this monitor's sink pairs a major-11 base with major 12 (held proposals evicted once, at that
   * block; new ones refused until the sink runs in the same block's application).
   *
   * <p>What the cross-checks cannot catch (G1 follow-up). On a from-genesis boot the version
   * holder, the chain and the mempool's major are all written by this monitor's sink, so their
   * agreement proves nothing about the network. Two cases are therefore made unknown by the
   * caller's {@code untrusted} predicate: a chain behind a boundary the monitor skipped or whose
   * enactment it abandoned (M1, {@link RatifyMonitor#enactedChainStale}, until a tallied boundary),
   * and a from-genesis version only assumed at the Conway translation (L1, {@link
   * RatifySeed#conwayVersionAssumed}, until the chain has a hard-fork root). Beyond those the base
   * is only as good as the monitor's ratification, on either arm (with the flag off the served
   * version follows the monitor too). The roots a proposal's parent is judged against come from
   * {@link #wireEnactedGovView}, wired beside this on both arms; without them an admission
   * validator refuses a proposal whose parent this rule cannot place (H1).
   *
   * <p>L2: on a from-genesis node the block path consuming this base is the MONITOR-mode validator,
   * which never refuses chain data on it. {@code -Dcardano.bean.multipeer.ledgerGate=enforce}
   * refuses a branch on any phase-1 divergence whatever that mode is, so with it a wrong
   * monitor-derived base (M1, L1 above) can refuse a valid branch; making {@code enforce} the
   * default (C5) depends on this base being right.
   *
   * <p>It is read under the mempool's monitor, so neither supplier may take a lock whose holder
   * calls into the mempool (see {@link RatifyMonitor#enactedChain()}). Either consumer may be
   * {@code null}.
   */
  static void wireHardForkBase(
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.Supplier<byte[]> servedPParams,
      java.util.function.Supplier<RatifyMonitor.EnactedChain> enactedChain) {
    wireHardForkBase(blockValidator, mempool, servedPParams, enactedChain, chain -> false);
  }

  /**
   * As above; {@code untrusted} names a chain that is not a base whatever the served version says
   * (M1: behind a skipped boundary; L1: an assumed Conway-translation version), so the source
   * answers unknown for it.
   */
  static void wireHardForkBase(
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.Supplier<byte[]> servedPParams,
      java.util.function.Supplier<RatifyMonitor.EnactedChain> enactedChain,
      java.util.function.Predicate<RatifyMonitor.EnactedChain> untrusted) {
    java.util.function.Supplier<LedgerValidator.HardForkBase> base =
        () -> {
          try {
            // One volatile read each. Whatever happened between the two, a pair is answered only
            // when the served version is the chain's own (standsAt). A chain still as built holds
            // the boot root: beside a version served since, it refuses only a proposal naming a
            // root that is no longer the root, which upstream refuses as InvalidPrevGovActionId.
            RatifyMonitor.EnactedChain chain = enactedChain.get();
            byte[] served = servedPParams.get();
            if (chain == null || served == null || untrusted.test(chain)) {
              return null;
            }
            Governance.ProtocolVersion version = Enact.protocolVersionOf(served);
            if (chain.standsAt(version)) {
              return new LedgerValidator.HardForkBase(version, chain.relation().hardFork());
            }
            // G1: between the chain's advance and the sink serving its version, the chain's own
            // (version, root) pair; never the new root beside the old served version. F2: only
            // while the chain is one legal step ahead of what is served (see above).
            return chain
                .version()
                .filter(own -> oneHardForkAhead(version, own))
                .map(own -> new LedgerValidator.HardForkBase(own, chain.relation().hardFork()))
                .orElse(null);
          } catch (RuntimeException unreadable) {
            return null; // unknown rather than a guess (G1: admission refuses an unjudged HFI)
          }
        };
    if (blockValidator != null) {
      blockValidator.setHardForkBaseSource(base);
    }
    if (mempool != null) {
      mempool.setHardForkBaseSource(base);
    }
  }

  /**
   * F2: whether {@code ahead} is the version one hard fork after {@code served} — upstream's {@code
   * pvCanFollow} (cardano-ledger {@code a8202cd7f3}, {@code Shelley/PParams.hs:301-309}): the next
   * major with minor 0, or the same major with the next minor.
   */
  static boolean oneHardForkAhead(
      Governance.ProtocolVersion served, Governance.ProtocolVersion ahead) {
    if (ahead.major() == served.major() + 1 && ahead.exactMinor().signum() == 0) {
      return true;
    }
    return ahead.major() == served.major()
        && ahead.exactMinor().equals(served.exactMinor().add(java.math.BigInteger.ONE));
  }

  /**
   * NDC-3/NDC-4: the enacted view GOV judges a proposal's parent and its guardrails script against
   * (see {@link LedgerValidator.EnactedGovView}), from the source {@link #wireHardForkBase} reads:
   * the roots of {@code enactedChain}'s relation, and its constitution's guardrails when the chain
   * knows them — including a constitution a TRUST resume restored from the installed freeze's
   * trailing field, which this source threads with no further wiring. Answered, as the hard-fork
   * base is, only when the served pparams are of the chain's own instant ({@link
   * RatifyMonitor.EnactedChain#standsAt}), so the roots are never those of a boundary the served
   * state has not reached. Unknown guardrails leave the roots answered and the guardrails rule
   * unjudged; anything unreadable answers {@code null}.
   *
   * <p>The roots are exactly those {@link #wireHardForkBase} takes the hard-fork root from, so the
   * two cannot disagree about a proposal. Either consumer may be {@code null}.
   */
  static void wireEnactedGovView(
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.Supplier<byte[]> servedPParams,
      java.util.function.Supplier<RatifyMonitor.EnactedChain> enactedChain) {
    wireEnactedGovView(blockValidator, mempool, servedPParams, enactedChain, chain -> false);
  }

  /** As above; {@code untrusted} names a chain whose roots are not known (M1: a stale chain). */
  static void wireEnactedGovView(
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.Supplier<byte[]> servedPParams,
      java.util.function.Supplier<RatifyMonitor.EnactedChain> enactedChain,
      java.util.function.Predicate<RatifyMonitor.EnactedChain> untrusted) {
    wireEnactedGovView(blockValidator, mempool, servedPParams, enactedChain, untrusted, null);
  }

  /**
   * As above; {@code exactRoots} is the relation an exact source gave (R1, see {@link
   * #enactedGovViewSource(java.util.function.Supplier, java.util.function.Supplier,
   * com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation)}).
   */
  static void wireEnactedGovView(
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.Supplier<byte[]> servedPParams,
      java.util.function.Supplier<RatifyMonitor.EnactedChain> enactedChain,
      java.util.function.Predicate<RatifyMonitor.EnactedChain> untrusted,
      com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation exactRoots) {
    java.util.function.Supplier<LedgerValidator.EnactedGovView> source =
        enactedGovViewSource(servedPParams, enactedChain, exactRoots);
    java.util.function.Supplier<LedgerValidator.EnactedGovView> view =
        () -> {
          RatifyMonitor.EnactedChain chain = enactedChain.get();
          return chain != null && untrusted.test(chain) ? null : source.get();
        };
    if (blockValidator != null) {
      blockValidator.setEnactedGovViewSource(view);
    }
    if (mempool != null) {
      mempool.setEnactedGovViewSource(view);
    }
  }

  /** R1: the purposes whose root in {@code relation} differs from {@code exact}'s. */
  static java.util.Set<com.zw3rk.bean.ledger.conway.RatifyRules.Purpose> ownTallyRoots(
      com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation relation,
      com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation exact) {
    if (exact == null) {
      return java.util.Set.of();
    }
    java.util.Set<com.zw3rk.bean.ledger.conway.RatifyRules.Purpose> own =
        java.util.EnumSet.noneOf(com.zw3rk.bean.ledger.conway.RatifyRules.Purpose.class);
    if (!relation.pparams().equals(exact.pparams())) {
      own.add(com.zw3rk.bean.ledger.conway.RatifyRules.Purpose.PPARAMS);
    }
    if (!relation.hardFork().equals(exact.hardFork())) {
      own.add(com.zw3rk.bean.ledger.conway.RatifyRules.Purpose.HARD_FORK);
    }
    if (!relation.committee().equals(exact.committee())) {
      own.add(com.zw3rk.bean.ledger.conway.RatifyRules.Purpose.COMMITTEE);
    }
    if (!relation.constitution().equals(exact.constitution())) {
      own.add(com.zw3rk.bean.ledger.conway.RatifyRules.Purpose.CONSTITUTION);
    }
    return own;
  }

  /** The source {@link #wireEnactedGovView} hands both consumers. */
  static java.util.function.Supplier<LedgerValidator.EnactedGovView> enactedGovViewSource(
      java.util.function.Supplier<byte[]> servedPParams,
      java.util.function.Supplier<RatifyMonitor.EnactedChain> enactedChain) {
    return enactedGovViewSource(servedPParams, enactedChain, null);
  }

  /**
   * As above, marking each root's provenance (GOV_PREV_ACTION R1): a root that differs from {@code
   * exactRoots} (the boot seed's relation: a snapshot's {@code pRoots}, or genesis on a
   * from-genesis boot) was enacted by this node's own RATIFY tally, and goes into {@link
   * LedgerValidator.EnactedGovView#ownTallyRoots}. A rollback across that enactment makes it exact
   * again. {@code null} marks every root exact.
   */
  static java.util.function.Supplier<LedgerValidator.EnactedGovView> enactedGovViewSource(
      java.util.function.Supplier<byte[]> servedPParams,
      java.util.function.Supplier<RatifyMonitor.EnactedChain> enactedChain,
      com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation exactRoots) {
    return () -> {
      try {
        RatifyMonitor.EnactedChain chain = enactedChain.get();
        byte[] served = servedPParams.get();
        if (chain == null || served == null) {
          return null;
        }
        return chain.standsAt(Enact.protocolVersionOf(served))
            ? new LedgerValidator.EnactedGovView(
                com.zw3rk.bean.ledger.conway.GovStateChecks.PrevRoots.of(chain.relation()),
                chain.guardrails() == null ? null : chain.guardrails().script(),
                ownTallyRoots(chain.relation(), exactRoots))
            : null;
      } catch (RuntimeException unreadable) {
        return null; // unknown rather than a guess: those two rules judge less
      }
    };
  }

  /**
   * BEAN-AR-20260818-41: cost phase-2 scripts and gate the version-dependent block rules under the
   * ENACTED protocol version rather than the compiled-in PV11 constant. The served pparams array
   * carries it at index 12 and {@code Enact.applyHardFork} maintains it through enactment, so this
   * reads what the chain has actually enacted — not the block header's protocolMajor, which is the
   * SIGNALLED version (bean's CONS-10 note records that trusting it already produced a false
   * positive on Preview signalling PV12 over enacted PV11). WS74: called unconditionally on a
   * snapshot boot (see {@link #buildRatifyMonitor}); a no-op without a validator or served pparams.
   */
  static void wireServedProtocolMajor(
      BlockValidator blockValidator, SnapshotNodeQueryState snapshotQueryState) {
    if (blockValidator == null || snapshotQueryState == null) {
      return;
    }
    final SnapshotNodeQueryState pvSource = snapshotQueryState;
    blockValidator.setEnactedProtocolMajor(
        () -> {
          try {
            byte[] served = pvSource.protocolParametersCbor();
            return served == null ? null : Math.toIntExact(Enact.protocolVersionOf(served).major());
          } catch (RuntimeException unreadable) {
            return null; // fall back to the compiled-in default rather than guess
          }
        });
  }

  /**
   * K-ENACTSEED — everything {@link RatifyMonitor} needs that does <b>not</b> come from the live
   * trackers, in the one shape both boots can supply.
   *
   * <p>The recurring monitor used to be gated on {@code govSeed != null && snapshotQueryState !=
   * null}, i.e. on a <b>snapshot</b>. That guard also gated the single line that installs {@code
   * LedgerStateTracker.setEnactedIdsForEpoch}, so a from-genesis producer kept the tracker's
   * default {@code e -> List.of()} and never returned the deposit of an ENACTED governance action —
   * measured on magic-164 as 2 × 100 000 ADA missing from an owner's reward account, deflating
   * total active stake ~0.055 % and under-paying every pool every epoch through the
   * apparent-performance denominator.
   *
   * <p>What the monitor actually needs is this record. A snapshot builds it from the decoded {@code
   * ConwayGovState}/{@code VState}; a from-genesis boot builds it from {@code conway-genesis.json}
   * plus the live folded state. Neither is a "fake seed" for the other: each is the authoritative
   * source of these values on its own boot path.
   *
   * @param epochs the network's epoch schedule
   * @param bootstrapEpoch the last epoch NOT monitored ({@code +1} is the first boundary)
   * @param initialRelation the per-purpose enacted-action chain entering the first boundary
   * @param currentPParams the pparams RATIFY reads (the served ones, or the monitor's own chain)
   * @param bestEffortInputs epoch → committee / DRep-expiry / per-action expiry / treasury; the
   *     distributions in it are placeholders that {@code LiveRatifyInputs} replaces
   * @param adoptCandidatePParams where each boundary's candidate pparams go so {@link
   *     #currentPParams} stays self-consistent across boundaries. The snapshot arm discards them
   *     (the SERVED pparams are authoritative, and writing them into consensus-visible state stays
   *     behind {@code -Dcardano.bean.ratify.enact}); the from-genesis arm threads them into its own
   *     holder, because the alternative — ratifying epoch 40 against the epoch-0 genesis protocol
   *     version — would ignore every hard fork and parameter change the chain has enacted. Nothing
   *     consensus-visible reads that holder: a snapshot-less boot has no BlockValidator, no served
   *     pparams and a relaxed mempool.
   * @param origin a short word for the boot banner, so a log says which seed armed the monitor
   * @param committee the committee {@code adoptOutcome} evolves, or {@code null} when the caller
   *     keeps none; the boundary prunes the committee hot keys to its members (WS48)
   * @param committeeMinSize {@code committee_min_size}; meaningless without {@code committee}
   *     (WS49: lets {@code RatifyMonitor.postEnact} rebuild the committee's seats from a fresh
   *     membership and a separately-captured hot-keys map, matching {@link #committeeStateFrom})
   * @param bootGuardrails NDC-3/NDC-4: the guardrails script of the constitution the seed was read
   *     from, or {@code null} when this seed does not know it (a snapshot whose constitution does
   *     not decode, or a genesis document without one)
   * @param bootConstitutionAnchor TRUST-constitution: the constitution's verbatim anchor bytes
   *     travelling with {@code bootGuardrails} (a snapshot that decoded both halves, or the
   *     conway-genesis constitution on a from-genesis boot), or {@code null} when the seed knows no
   *     anchor. The monitor exports the pair only when both halves are known.
   * @param conwayVersionAssumed L1: the seed's protocol version at the Conway translation is
   *     assumed, not known. A from-genesis fold learns no pre-Conway update, so a genesis that
   *     states a major below 9 is lifted to 9.0 there ({@link #atConwayTranslationMajor}), which is
   *     the version a PPUP-triggered translation has (mainnet, preview, preprod) but not what
   *     upstream keeps on a configuration-triggered one ({@code cppProtocolVersion =
   *     bppProtocolVersion}, cardano-ledger {@code a8202cd7f3} {@code Conway/PParams.hs:1118}). The
   *     version becomes known with the first hard fork the monitor enacts.
   */
  record RatifySeed(
      EpochSchedule epochs,
      long bootstrapEpoch,
      com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation initialRelation,
      java.util.function.Supplier<byte[]> currentPParams,
      java.util.function.LongFunction<com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs>
          bestEffortInputs,
      java.util.function.Consumer<byte[]> adoptCandidatePParams,
      String origin,
      java.util.function.BiConsumer<GovState, com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome>
          adoptOutcome,
      LiveCommittee committee,
      long committeeMinSize,
      RatifyMonitor.Guardrails bootGuardrails,
      byte[] bootConstitutionAnchor,
      boolean conwayVersionAssumed) {

    /**
     * Without the L1 mark: the seed's protocol version is the chain's own (a snapshot's served
     * version, or a genesis that states a major of at least 9).
     */
    RatifySeed(
        EpochSchedule epochs,
        long bootstrapEpoch,
        com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation initialRelation,
        java.util.function.Supplier<byte[]> currentPParams,
        java.util.function.LongFunction<com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs>
            bestEffortInputs,
        java.util.function.Consumer<byte[]> adoptCandidatePParams,
        String origin,
        java.util.function.BiConsumer<GovState, com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome>
            adoptOutcome,
        LiveCommittee committee,
        long committeeMinSize,
        RatifyMonitor.Guardrails bootGuardrails) {
      this(
          epochs,
          bootstrapEpoch,
          initialRelation,
          currentPParams,
          bestEffortInputs,
          adoptCandidatePParams,
          origin,
          adoptOutcome,
          committee,
          committeeMinSize,
          bootGuardrails,
          null,
          false);
    }

    /**
     * TRUST-constitution: as above, with the constitution's verbatim anchor travelling with its
     * guardrails (a snapshot that decoded both halves). Existing callers without an anchor keep the
     * 11-argument form, which seeds no anchor.
     */
    RatifySeed(
        EpochSchedule epochs,
        long bootstrapEpoch,
        com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation initialRelation,
        java.util.function.Supplier<byte[]> currentPParams,
        java.util.function.LongFunction<com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs>
            bestEffortInputs,
        java.util.function.Consumer<byte[]> adoptCandidatePParams,
        String origin,
        java.util.function.BiConsumer<GovState, com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome>
            adoptOutcome,
        LiveCommittee committee,
        long committeeMinSize,
        RatifyMonitor.Guardrails bootGuardrails,
        byte[] bootConstitutionAnchor) {
      this(
          epochs,
          bootstrapEpoch,
          initialRelation,
          currentPParams,
          bestEffortInputs,
          adoptCandidatePParams,
          origin,
          adoptOutcome,
          committee,
          committeeMinSize,
          bootGuardrails,
          bootConstitutionAnchor,
          false);
    }

    /**
     * TRUST-constitution: the pre-existing 12-argument shape (a snapshot or genesis seed that names
     * the guardrails but no anchor): the anchor is unknown, exactly as before. Kept so existing
     * callers keep compiling with unchanged meaning; the last-argument types ({@code boolean} vs
     * {@code byte[]}) keep the two 12-argument forms unambiguous.
     */
    RatifySeed(
        EpochSchedule epochs,
        long bootstrapEpoch,
        com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation initialRelation,
        java.util.function.Supplier<byte[]> currentPParams,
        java.util.function.LongFunction<com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs>
            bestEffortInputs,
        java.util.function.Consumer<byte[]> adoptCandidatePParams,
        String origin,
        java.util.function.BiConsumer<GovState, com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome>
            adoptOutcome,
        LiveCommittee committee,
        long committeeMinSize,
        RatifyMonitor.Guardrails bootGuardrails,
        boolean conwayVersionAssumed) {
      this(
          epochs,
          bootstrapEpoch,
          initialRelation,
          currentPParams,
          bestEffortInputs,
          adoptCandidatePParams,
          origin,
          adoptOutcome,
          committee,
          committeeMinSize,
          bootGuardrails,
          null,
          conwayVersionAssumed);
    }

    /** Without the constitution's guardrails: they are not known to the monitor. */
    RatifySeed(
        EpochSchedule epochs,
        long bootstrapEpoch,
        com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation initialRelation,
        java.util.function.Supplier<byte[]> currentPParams,
        java.util.function.LongFunction<com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs>
            bestEffortInputs,
        java.util.function.Consumer<byte[]> adoptCandidatePParams,
        String origin,
        java.util.function.BiConsumer<GovState, com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome>
            adoptOutcome,
        LiveCommittee committee,
        long committeeMinSize) {
      this(
          epochs,
          bootstrapEpoch,
          initialRelation,
          currentPParams,
          bestEffortInputs,
          adoptCandidatePParams,
          origin,
          adoptOutcome,
          committee,
          committeeMinSize,
          null);
    }

    /** Without a committee: the boundary does not prune the committee hot keys. */
    RatifySeed(
        EpochSchedule epochs,
        long bootstrapEpoch,
        com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation initialRelation,
        java.util.function.Supplier<byte[]> currentPParams,
        java.util.function.LongFunction<com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs>
            bestEffortInputs,
        java.util.function.Consumer<byte[]> adoptCandidatePParams,
        String origin,
        java.util.function.BiConsumer<GovState, com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome>
            adoptOutcome) {
      this(
          epochs,
          bootstrapEpoch,
          initialRelation,
          currentPParams,
          bestEffortInputs,
          adoptCandidatePParams,
          origin,
          adoptOutcome,
          null,
          0L,
          null);
    }
  }

  /**
   * Assemble the governance wiring: decode the snapshot's governance seed, build the epoch schedule
   * + live govActionLifetime supplier, seed the vote-delegation state, construct the
   * GovernanceTracker (TRUST-resume / snapshot-seeded / bare), the ProtocolVersionEnactor, and the
   * one-shot GovernanceEnactor whose enact consumer fans into the served state + BlockValidator +
   * Mempool. Extracted verbatim from the boot sequence (GOD-2); behaviour-identical (the enact
   * consumer captures the effectively-final params directly — run() keeps its own final copies for
   * the RatifyMonitor block).
   */
  static GovernanceWiring buildGovernance(
      byte[] snapshotStateBytes,
      SnapshotNodeQueryState snapshotQueryState,
      String network,
      LedgerPoint basePoint,
      boolean sigmaResume,
      LiveUtxo snapshotUtxo,
      Optional<LedgerCheckpointResume.Validated> ledgerResume,
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.LongSupplier treasury,
      Optional<ConwayGenesis> conwayGenesis,
      Optional<ShelleyGenesis> shelleyGenesis) {
    return buildGovernance(
        snapshotStateBytes,
        snapshotQueryState,
        network,
        basePoint,
        sigmaResume,
        snapshotUtxo,
        ledgerResume,
        blockValidator,
        mempool,
        treasury,
        conwayGenesis,
        shelleyGenesis,
        (effectiveEpoch, pp) -> {
          /* no reward-parameter consumer (callers without a ledger-state tracker) */
        });
  }

  /**
   * As above, additionally handing each pparams array the one-shot enactor applies to {@code
   * rewardParamsSink} (L-RWPP), keyed by the epoch it is in force for.
   */
  static GovernanceWiring buildGovernance(
      byte[] snapshotStateBytes,
      SnapshotNodeQueryState snapshotQueryState,
      String network,
      LedgerPoint basePoint,
      boolean sigmaResume,
      LiveUtxo snapshotUtxo,
      Optional<LedgerCheckpointResume.Validated> ledgerResume,
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.LongSupplier treasury,
      Optional<ConwayGenesis> conwayGenesis,
      Optional<ShelleyGenesis> shelleyGenesis,
      java.util.function.BiConsumer<Long, byte[]> rewardParamsSink) {
    return buildGovernance(
        snapshotStateBytes,
        snapshotQueryState,
        network,
        basePoint,
        sigmaResume,
        snapshotUtxo,
        ledgerResume,
        blockValidator,
        mempool,
        treasury,
        conwayGenesis,
        shelleyGenesis,
        rewardParamsSink,
        Optional.empty(),
        Optional.empty());
  }

  /**
   * As above, without a known birth era (a schedule-less boot): the legacy translation lift
   * applies. Keeps the pre-WB-11 14-argument call shape compiling.
   */
  static GovernanceWiring buildGovernance(
      byte[] snapshotStateBytes,
      SnapshotNodeQueryState snapshotQueryState,
      String network,
      LedgerPoint basePoint,
      boolean sigmaResume,
      LiveUtxo snapshotUtxo,
      Optional<LedgerCheckpointResume.Validated> ledgerResume,
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.LongSupplier treasury,
      Optional<ConwayGenesis> conwayGenesis,
      Optional<ShelleyGenesis> shelleyGenesis,
      java.util.function.BiConsumer<Long, byte[]> rewardParamsSink,
      Optional<Map<Credential, Optional<Credential>>> resumedCommitteeHotKeys) {
    return buildGovernance(
        snapshotStateBytes,
        snapshotQueryState,
        network,
        basePoint,
        sigmaResume,
        snapshotUtxo,
        ledgerResume,
        blockValidator,
        mempool,
        treasury,
        conwayGenesis,
        shelleyGenesis,
        rewardParamsSink,
        resumedCommitteeHotKeys,
        Optional.empty());
  }

  /**
   * As above. {@code resumedCommitteeHotKeys} is present on a TRUST resume: the committee hot keys
   * at the checkpoint's settled point ({@link #resumedCommitteeHotKeys}), which seed the live
   * governance tracker instead of the snapshot's (WS46 (b)).
   */
  static GovernanceWiring buildGovernance(
      byte[] snapshotStateBytes,
      SnapshotNodeQueryState snapshotQueryState,
      String network,
      LedgerPoint basePoint,
      boolean sigmaResume,
      LiveUtxo snapshotUtxo,
      Optional<LedgerCheckpointResume.Validated> ledgerResume,
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.LongSupplier treasury,
      Optional<ConwayGenesis> conwayGenesis,
      Optional<ShelleyGenesis> shelleyGenesis,
      java.util.function.BiConsumer<Long, byte[]> rewardParamsSink,
      Optional<Map<Credential, Optional<Credential>>> resumedCommitteeHotKeys,
      // WB-11: the schedule's birth era (empty when unconfigured). A scheduled birth is
      // configuration-triggered: upstream keeps the genesis protocol version across the
      // epoch-0 transitions (no 9.0 lift), and the seed's version is known, not assumed.
      Optional<Era> birthEra) {
    // Decode the snapshot's governance seed (tabled proposals + votes, committee, prev-action
    // roots, and the pulser's pre-computed DRep/SPO stake distributions). Defensive: a decode
    // failure disables governance enactment but never stops the node following.
    SnapshotLedgerStateFactory.GovernanceSeed govSeed =
        snapshotStateBytes != null && snapshotQueryState != null
            ? withSnapshotDRepActivity(
                NodeBootstrap.decodeGovernanceSeed(
                    snapshotStateBytes, snapshotQueryState, network, basePoint),
                snapshotStateBytes)
            : null;

    // Keep the on-chain governance state current with the followed chain — the live inputs for
    // the RATIFY/ENACT engine (increment 6a). Seeded from the snapshot's ConwayGovState so the
    // proposals + votes that predate the bootstrap are present (the DRep-vote-delegation state is
    // not needed here — the DRep stake distribution comes from the pulser snapshot, not from
    // re-deriving delegations). The follow path folds later votes on top. Defensive (never throws
    // out, so it cannot stall the follow loop); no precise rollback undo yet — see its Javadoc.
    // Capture the byte-exact GovActionState meta (gasProposedIn = the block's epoch;
    // gasExpiresAfter = gasProposedIn + govActionLifetime) for proposals tabled by FOLLOWED
    // blocks, so GetProposals (31) can serve a post-snapshot proposal byte-exactly (residual 2).
    // govActionLifetime is itself governance-updatable: a ParameterChange enacted between the
    // snapshot point and a later-tabled proposal makes the snapshot value stale. So read the
    // CURRENTLY-ENACTED lifetime each fold from the SAME authoritative served PParams CBOR the
    // enactment engine writes through — the GovernanceEnactor's `enact` consumer updates
    // snapshotQueryState, and protocolParametersCbor() returns the live effective pparams (not a
    // frozen snapshot value, and not a parallel pparams source). cardano-ledger Gov.addAction:
    // gasExpiresAfter = currentEpoch + (pp ^. ppGovActionLifetimeL), where pp is the CURRENT
    // enacted params at the action.
    // WS90: the same genesis-derived seam the follow path's header validators, the forge seed and
    // the leadership emitter already use (FullNodeMain#followEpochSchedule, fixed for the
    // 2026-08-07 magic-164 respin by 958ec1fd6 / Regression_follow_epoch_schedule_from_shelley_
    // genesis) — this call site was never updated to match. EpochSchedule.forNetwork(network)'s
    // "leios" entry hard-codes epochLength 86400; the respun magic-164 genesis is 21600. Left
    // unconditional, RatifyMonitor's own boundary (seed.epochs(), threaded through
    // GovernanceWiring.govEpochs()) ticks 4x slower than sigma's LedgerStateTracker (which already
    // derives its schedule from this same shelleyGenesis): every LedgerStateTracker.advanceEpochTo
    // boundary calls RatifyMonitor.enactedIdsForEpoch/candidateForEpoch at sigma's real cadence,
    // overwriting the monitor's 2-slot pulser-freeze cache between every one of applyBlock's own
    // (4x rarer) boundary checks, so missingPriorPulser is permanently true from the second
    // monitored boundary on — "RATIFY-monitor epoch N: no pulser frozen for N-1; enacting nothing"
    // never stops (proven offline against the real magic-164 chain, reports/WS90.md).
    final EpochSchedule govEpochs =
        FullNodeMain.followEpochSchedule(
            snapshotStateBytes == null && shelleyGenesis.isPresent(), shelleyGenesis, network);
    // K-ENACTSEED: from genesis there is no served pparams, so the authoritative Conway parameters
    // are the genesis ones threaded forward by the monitor's own ratification chain. The holder is
    // seeded with conway-genesis + the shelley-genesis protocol version and advanced by the
    // monitor's sink below. It is NOT the network's parameters (it starts from the built-in mainnet
    // Conway baseline plus the conway-genesis keys), so nothing consensus-visible reads it: the
    // from-genesis block validator and mempool follow FromGenesisParamFollower, and the validator's
    // look-ahead applies the monitor's decided updates over the follower's array (C5-PP B1,
    // LedgerStage.followNetworkDecidedParameters). It keeps RATIFY self-consistent across
    // boundaries.
    final java.util.concurrent.atomic.AtomicReference<byte[]> genesisPParams =
        new java.util.concurrent.atomic.AtomicReference<>(
            snapshotStateBytes == null
                ? conwayGenesis
                    .filter(ConwayGenesis::ratifyCapable)
                    .map(
                        conway ->
                            conway.conwayPParams(
                                shelleyGenesis.map(ShelleyGenesis::protocolMajor).orElse(0),
                                shelleyGenesis.map(ShelleyGenesis::protocolMinor).orElse(0)))
                    .orElse(null)
                : null);
    final java.util.function.LongSupplier liveGovActionLifetime =
        snapshotQueryState != null
            ? () ->
                SnapshotLoader.loadGovActionLifetime(snapshotQueryState.protocolParametersCbor())
            : () -> {
              byte[] pp = genesisPParams.get();
              return pp == null ? -1L : SnapshotLoader.loadGovActionLifetime(pp);
            };
    // Seed the vote-delegation state from the snapshot DState (staker → DRep) so
    // GetFilteredVoteDelegatees (28) reflects delegations made BEFORE the snapshot point, not
    // just
    // the ones the live fold accumulates — matching what a stock node serves from accountsMap.
    VoteDelegationState seedVoteDelegation = VoteDelegationState.EMPTY;
    if (snapshotStateBytes != null) {
      try {
        // L-RATFRZ: WITH the DRep registrations of the snapshot's VState. ofDelegations left the
        // registered set empty, so DRepStakeDistribution.from dropped every DRep registered before
        // the snapshot from the recurring monitor's live distribution — its tally saw only DReps
        // registered afterwards (and those it then called expired, being absent from the seed).
        seedVoteDelegation =
            VoteDelegationState.restore(
                SnapshotLoader.loadVoteDelegations(snapshotStateBytes),
                SnapshotGovStateLoader.decodeRegisteredDReps(
                    SnapshotLoader.rawVState(snapshotStateBytes)));
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "snapshot vote-delegations unavailable (GetFilteredVoteDelegatees seeds empty): " + e);
      }
    }
    // #157 WP-C: on a TRUST resume seed the live governance tracker from the checkpoint's decoded
    // GovState + VoteDelegationState (at settledPoint) instead of the snapshot seed, so gov
    // resumes
    // in lockstep with σ/UTxO/η and the follow folds only (settledPoint, tip] on top. Same slot→
    // epoch + live-lifetime meta-capture wiring as the snapshot path. Otherwise: the snapshot
    // seed.
    GovernanceTracker governanceTracker;
    if (sigmaResume && snapshotUtxo != null) {
      var gc = LedgerCheckpointResume.restoreGovernance(ledgerResume.get());
      governanceTracker =
          new GovernanceTracker(
              gc.gov(), gc.voteDelegation(), govEpochs::epochOf, liveGovActionLifetime);
      // WS87 (supervisor review 2026-10-02): carry the checkpoint's own format-3 snapshot-pulser
      // fields forward onto the resumed tracker — the single source every consumer (this boot's
      // own query binding below, and any later re-checkpoint of THIS tracker) reads, rather than
      // each re-deriving it from gc independently. seedSnapshotPulser's own "past the epoch"
      // check means a checkpoint written long after the snapshot epoch (nothing left to carry)
      // behaves identically to one with no pulser at all.
      gc.snapshotEpoch()
          .ifPresent(epoch -> governanceTracker.seedSnapshotPulser(epoch, gc.snapshotPulserRaw()));
      // CON11-1: the resumed tracker's first fold attributes its pre-tick EB closure to this
      // seeded parent point's epoch, not the incoming child block's epoch.
      governanceTracker.seedPoint(ledgerResume.get().settledPoint());
      // HC21: the resume point is the ledger journal's anchor too (SnapshotLedgerStateFactory), the
      // oldest point a past-point LocalStateQuery acquire can name.
      governanceTracker.seedPointStateAnchor(ledgerResume.get().settledPoint());
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "↻ #157 TRUST resume: governance state restored from the checkpoint (%d tabled"
                  + " proposals, %d vote-delegations)",
              gc.gov().tabledProposals().size(), gc.voteDelegation().delegations().size()));
      announceResumedDRepActivity(gc.gov().drepActivity(), ledgerResume.get().settledPoint());
      // A TRUST resume has no snapshotStateBytes, so bindLiveLedgerIntoQueries's own `if
      // (snapshotStateBytes != null)` proposals wiring never runs for it — GetProposals (31)
      // would otherwise serve nothing for a proposal tabled purely by the snapshot while the tip
      // is still in the snapshot's own epoch (before any RATIFY boundary;
      // SnapshotNodeQueryState#pulserView's first branch, the one window neither the RATIFY
      // freeze nor the live GovState fallback covers). Bind from the tracker just seeded above
      // instead of re-reading the snapshot: the live GovState fallback (every tabled id, any
      // origin) and — while still in the snapshot's own epoch — its carried-forward pulser.
      if (snapshotQueryState != null) {
        final GovernanceTracker gtForResumedQueries = governanceTracker;
        snapshotQueryState.bindProposals(
            Map.of(),
            () -> gtForResumedQueries.govState().tabledProposals().keySet(),
            gtForResumedQueries::govState);
        gtForResumedQueries
            .snapshotPulserEpoch()
            .ifPresent(
                epoch ->
                    snapshotQueryState.bindSnapshotPulser(
                        epoch, gtForResumedQueries.snapshotPulserRaw()));
      }
    } else {
      governanceTracker =
          snapshotUtxo != null
              ? (govSeed != null
                  ? new GovernanceTracker(
                      withSnapshotProposalMeta(govSeed.seed().govState(), snapshotStateBytes),
                      seedVoteDelegation,
                      govEpochs::epochOf,
                      liveGovActionLifetime)
                  // K-ENACTSEED: from genesis, wire the SAME slot→epoch + live-lifetime meta
                  // capture. Without it a from-genesis tracker records no gasExpiresAfter, so
                  // RATIFY cannot tell an expired action from a live one (and GetProposals served
                  // meta-less proposals). The lifetime supplier reads the genesis pparams above.
                  : new GovernanceTracker(
                      fromGenesisGovState(snapshotStateBytes, shelleyGenesis, birthEra),
                      VoteDelegationState.EMPTY,
                      govEpochs::epochOf,
                      liveGovActionLifetime))
              : null;
      // HC21: the snapshot point is the ledger journal's anchor (SnapshotLedgerStateFactory), the
      // oldest point a past-point LocalStateQuery acquire can name; the seed state is the state
      // there.
      if (governanceTracker != null && snapshotStateBytes != null) {
        try {
          governanceTracker.seedPointStateAnchor(SnapshotLoader.loadChainPoint(snapshotStateBytes));
        } catch (RuntimeException e) {
          LOG.log(
              System.Logger.Level.WARNING,
              "snapshot point unreadable: past-point acquires of the anchor fail closed: " + e);
        }
      }
      // WS87: seed the fresh-boot tracker with the snapshot's own pulser too (mirrors the
      // bindSnapshotPulser computation in bindLiveLedgerIntoQueries below), so a LATER
      // re-checkpoint of this SAME tracker (not just the settled one, see LedgerStage's own
      // seeding of its separate tracker) also carries it. Best-effort: unreadable leaves the
      // tracker with no pulser seeded, same as today.
      if (governanceTracker != null && snapshotStateBytes != null) {
        try {
          governanceTracker.seedSnapshotPulser(
              SnapshotLoader.loadEpoch(snapshotStateBytes),
              SnapshotGovStateLoader.loadPulserGovActionStatesRaw(
                  SnapshotLoader.rawConwayGovState(snapshotStateBytes)));
        } catch (RuntimeException e) {
          LOG.log(
              System.Logger.Level.WARNING,
              "snapshot pulser unavailable (checkpoint format-3 fields stay empty): " + e);
        }
      }
      // X18: a chain with eras before Conway tracks its DRep expiries from the Conway translation,
      // at protocol major 9 (fromGenesisGovState). The RATIFY monitor's parameters, which hand the
      // enacted major forward to this tracker at every boundary, start there at 9 too.
      // WB-11: a scheduled (configuration-triggered) birth keeps the genesis version across the
      // epoch-0 transitions (upstream carries bppProtocolVersion over), so the 9.0 lift must not
      // run there: the holder already states the version the chain enacts.
      if (governanceTracker != null
          && snapshotStateBytes == null
          && !governanceTracker.govState().drepActivity().tracked()) {
        // Legacy (no known birth era) stores the lift in the holder, as before: RATIFY reads
        // genesisPParams::get downstream. A scheduled birth keeps its genesis version, so the
        // holder is only read there.
        governanceTracker.trackDRepActivityFromConwayTranslation(
            () -> readOrLiftStored(genesisPParams, birthEra));
      }
    }
    seedCommitteeHotKeys(governanceTracker, resumedCommitteeHotKeys, govSeed);
    if (governanceTracker != null) {
      // The dRepActivity the fold sets a DRep's expiry from, until buildRatifyMonitor points it at
      // the monitor's own enacted chain (as for govActionLifetime, WS59): the same base pparams.
      governanceTracker.setDRepActivity(
          snapshotQueryState != null
              ? () -> dRepActivityOrUnknown(snapshotQueryState.protocolParametersCbor())
              : () -> dRepActivityOrUnknown(genesisPParams.get()));
    }

    // Keep the served pparams' protocol version current with the followed chain (increment 6
    // step 3): when a followed Conway header's protocol version differs from the served one,
    // enact
    // the bump into the served pparams — exact, no vote tally. Only with a served snapshot state.
    ProtocolVersionEnactor pvEnactor =
        snapshotQueryState != null
            ? new ProtocolVersionEnactor(snapshotQueryState::protocolParametersCbor)
            : null;

    // Drive RATIFY/ENACT at the first epoch boundary (increment 6 step 5/the epoch trigger): run
    // the full vote tally over the live gov-state + the snapshot's distributions and write any
    // enacted pparams (incl. a ratified ParameterChange's cost model) to the served state.
    // Engaged
    // only when the per-network epoch schedule self-checks against the snapshot; composes with
    // the
    // header-driven pvEnactor (both write the served pparams). See GovernanceEnactor.
    // Apply an enacted ParameterChange to ALL pparams consumers, not just the N2C-served copy:
    // the block validator and the mempool would otherwise keep validating against the snapshot's
    // frozen pparams (e.g. a govActionDeposit the network has since changed via governance →
    // ProposalDepositIncorrect false-reject → an enforce-mode follower halts). The params are
    // effectively final here, so the enact consumer captures them directly; either may be null
    // when no snapshot/validation is wired.
    GovernanceEnactor govEnactor =
        govSeed != null && governanceTracker != null
            ? GovernanceEnactor.pointAware(
                govSeed.epochs(),
                govSeed.bootstrapEpoch(),
                govSeed.seed(),
                govSeed.committeeHotAuthorizations(),
                govSeed.committeeMinSize(),
                governanceTracker::govState,
                snapshotQueryState::protocolParametersCbor,
                // L-RAT: the treasury pot RATIFY bounds a TreasuryWithdrawals against. Late-bound:
                // the LedgerStateTracker that owns the pots is built after this wiring, and the
                // supplier reads 0 until it exists — which stalls a withdrawal rather than
                // over-drawing against Long.MAX_VALUE.
                treasury,
                // N21: handed over as the reversible sink, so a rollback to before the boundary
                // puts the parent epoch's array back in the consumers nothing else rewinds.
                oneShotEnactSinkInEpoch(
                    blockValidator,
                    mempool,
                    rewardParamsSink,
                    snapshotQueryState::enactInEpoch, // HC21 F5: keyed by the folded boundary
                    governanceTracker))
            : null;
    // The snapshot serialises the pulser FORCED (DRComplete = snapshot + RatifyState). That record
    // is upstream's answer for the boundary into bootstrapEpoch+1. Re-tallying the live gov state
    // would count votes cast during the snapshot epoch. If RatifyState does not decode, tally
    // psProposals and say so — still not the live set, and not the first followed block.
    if (govEnactor != null && snapshotStateBytes != null && governanceTracker != null) {
      // Each non-voting pool falls back to what its reward account delegates to (upstream
      // defaultStakePoolVote, Conway/Rules/Ratify.hs:216-224), read from the snapshot's pool
      // registrations against the live vote-delegation state. Best-effort: unreadable pool
      // parameters leave the enactor on its NO-for-every-pool default, which can only
      // under-ratify, never wrongly accept.
      try {
        Map<String, PoolParameters> snapshotPools =
            SnapshotLoader.loadCurrentPoolParameters(snapshotStateBytes);
        VoteDelegationState delegationState = governanceTracker.delegationState();
        govEnactor.withPoolDefaultVote(
            pool ->
                LiveRatifyInputs.defaultVote(
                    Optional.ofNullable(snapshotPools.get(HexFormat.of().formatHex(pool.hash())))
                        .map(PoolParameters::rewardAccount)
                        .flatMap(delegationState::delegationOf)));
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "snapshot pool default votes unavailable (pools default to NO): " + e);
      }
      byte[] rawGov = SnapshotLoader.rawConwayGovState(snapshotStateBytes);
      try {
        SnapshotGovStateLoader.DecodedRatifyState ratify =
            SnapshotGovStateLoader.decodeRatifyState(rawGov);
        govEnactor.adoptSnapshotRatifyState(ratify);
        governanceTracker.seedSnapshotRatify(ratify);
      } catch (RuntimeException unreadable) {
        LOG.log(
            System.Logger.Level.WARNING,
            "RATIFY-EARLY: snapshot RatifyState did not decode ("
                + unreadable
                + "); the one-shot will tally psProposals");
        try {
          govEnactor.ratifyPulsingProposals(SnapshotGovStateLoader.decodePulsingProposals(rawGov));
        } catch (RuntimeException proposalsUnreadable) {
          LOG.log(
              System.Logger.Level.WARNING,
              "RATIFY-EARLY: psProposals also unreadable; the one-shot enacts nothing at its"
                  + " boundary: "
                  + proposalsUnreadable);
          govEnactor.ratifyPulsingProposals(GovState.EMPTY);
        }
      }
    }
    // WS46 (a): a TRUST resume past the one-shot's boundary must not hand the snapshot-era major
    // and reward parameters to the governance tracker and σ it just restored from the checkpoint.
    if (govEnactor != null && sigmaResume && ledgerResume.isPresent()) {
      resumeOneShot(
          govEnactor,
          ledgerResume.get().settledPoint(),
          blockValidator,
          mempool,
          snapshotQueryState::enact);
    }
    // L-A4r-AHEAD: what the boundary after the snapshot enacts is already decided in the snapshot,
    // so a candidate fork that crosses it before the live tip does is judged under it. Not on a
    // TRUST resume, whose tip can be epochs past the snapshot's.
    if (govSeed != null && blockValidator != null && !sigmaResume) {
      scheduleSnapshotNextEpoch(blockValidator, snapshotStateBytes, govSeed.bootstrapEpoch());
    }
    if (govSeed != null) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚖️  governance enactment armed for the epoch %d boundary (committee %d members,"
                  + " %d DReps, %d pools in the ratification distributions)",
              govSeed.bootstrapEpoch() + 1,
              govSeed.seed().committeeMembers().size(),
              govSeed.seed().dRepDistribution().perDRep().size(),
              govSeed.seed().poolStakes().size()));
    }
    return new GovernanceWiring(
        govSeed,
        governanceTracker,
        pvEnactor,
        govEnactor,
        govEpochs,
        liveGovActionLifetime,
        seedVoteDelegation,
        buildRatifySeed(
            govSeed,
            snapshotStateBytes,
            snapshotQueryState,
            governanceTracker,
            conwayGenesis,
            genesisPParams,
            govEpochs,
            basePoint,
            treasury,
            birthEra));
  }

  /**
   * The snapshot's governance seed with the DRep expiries and the dormant-epoch counter of its
   * {@code VState} on the seeded governance state ({@link
   * SnapshotGovStateLoader#decodeDRepActivity}): the values at the snapshot point, which the
   * governance fold continues from. On the seed, not on one tracker, because the live tracker and
   * the settled checkpointer's own tracker both start from {@code seed.govState()} and must fold
   * the same expiries.
   *
   * <p>RATIFY leaves an expired DRep out of the ratio (cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Rules/Ratify.hs:267}). Without the expiries the recurring tally keeps its conservative
   * fallback (nobody expired, each Yes proven), which under-ratifies: on mainnet 504 of 887 DReps
   * with stake were expired entering epoch 645, and the node enacted 2 of the network's 6 actions
   * there. So a {@code VState} that does not decode is an ERROR line, not a quiet fallback.
   */
  static SnapshotLedgerStateFactory.GovernanceSeed withSnapshotDRepActivity(
      SnapshotLedgerStateFactory.GovernanceSeed govSeed, byte[] snapshotStateBytes) {
    if (govSeed == null || snapshotStateBytes == null) {
      return govSeed;
    }
    com.zw3rk.bean.ledger.conway.DRepActivity activity;
    try {
      activity =
          SnapshotGovStateLoader.decodeDRepActivity(SnapshotLoader.rawVState(snapshotStateBytes));
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.ERROR,
          "snapshot DRep expiries unavailable: the recurring RATIFY tally cannot tell an expired"
              + " DRep from a live one and falls back to its conservative tally, which"
              + " UNDER-RATIFIES (late deposit returns, uncredited treasury withdrawals): "
              + e);
      return govSeed;
    }
    SnapshotGovStateLoader.SnapshotGovState seed = govSeed.seed();
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "⚖️  DRep expiries seeded from the snapshot: %d registered DReps, %d dormant epoch(s)",
            activity.expiries().size(), activity.numDormantEpochs()));
    return new SnapshotLedgerStateFactory.GovernanceSeed(
        new SnapshotGovStateLoader.SnapshotGovState(
            seed.govState().withDRepActivity(activity),
            seed.committeeMembers(),
            seed.committeeThreshold(),
            seed.expiresAfter(),
            seed.roots(),
            seed.dRepDistribution(),
            seed.dRepExpiry(),
            seed.poolStakes()),
        govSeed.committeeHotAuthorizations(),
        govSeed.committeeResignationAnchors(),
        govSeed.epochs(),
        govSeed.bootstrapEpoch(),
        govSeed.committeeMinSize());
  }

  /**
   * Say what a TRUST resume took from the governance checkpoint for the DRep expiries: their count,
   * or, as a WARNING, that the checkpoint holds none.
   *
   * <p>A governance fold that could not read a transaction stops tracking the expiries ({@code
   * GovernanceTracker.foldDRepActivity}), and its checkpoint stores that. The boot gate refuses
   * such a checkpoint ({@code LedgerCheckpointResume.validate}), so a boot folds afresh from its
   * snapshot and does not reach the WARNING below. The line stays for a checkpoint that comes here
   * by another route: a resumed tracker keeps the state whatever it folds. RATIFY leaves an expired
   * DRep out of the ratio (cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Rules/Ratify.hs:264-267}); without the expiries the recurring tally keeps its
   * conservative pair (nobody expired, each Yes proven), which under-ratifies. That is tolerable
   * only when the operator is told at the boot that leads to it: the line before this one on a
   * production boot reports the expiries of the snapshot seed, which the resumed tracker does not
   * take.
   */
  static void announceResumedDRepActivity(
      com.zw3rk.bean.ledger.conway.DRepActivity resumed, LedgerPoint settledPoint) {
    if (resumed.tracked()) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚖️  DRep expiries resumed from the checkpoint: %d registered DReps, %d dormant"
                  + " epoch(s)",
              resumed.expiries().size(), resumed.numDormantEpochs()));
      return;
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "↻ #157 TRUST resume: the governance checkpoint at slot %d holds NO DRep expiry (the"
                + " fold that wrote it could not read a transaction, or never tracked one). The"
                + " recurring RATIFY tally cannot tell an expired DRep from a live one and falls"
                + " back to its conservative tally, so this node can UNDER-RATIFY (late deposit"
                + " returns, uncredited treasury withdrawals) at every boundary. A resume keeps"
                + " this state; only a fresh fold from a snapshot can track the expiries again",
            settledPoint.slot()));
  }

  /**
   * The governance state a tracker without a snapshot seed starts from. A chain that starts in
   * Conway (its Shelley genesis protocol major is at least 9, or its schedule is born in Conway or
   * later) is folded from its first block under the Conway rules, so nothing is registered and no
   * epoch was dormant: {@link com.zw3rk.bean.ledger.conway.DRepActivity#EMPTY}, tracked from there.
   * Everything else starts untracked. A snapshot boot whose governance seed did not decode does not
   * know the DReps registered before it, and stays so. A fold from genesis of a chain with earlier
   * eras becomes tracked at its Conway translation, where upstream starts the {@code VState} from
   * {@code def} (X18, {@link GovernanceTracker#trackDRepActivityFromConwayTranslation}, armed in
   * {@link #buildGovernance}); starting it here would count every pre-Conway boundary as a dormant
   * epoch.
   *
   * @param birthEra the schedule's birth era, empty when unconfigured (the legacy major-only rule)
   */
  static GovState fromGenesisGovState(
      byte[] snapshotStateBytes, Optional<ShelleyGenesis> shelleyGenesis) {
    return fromGenesisGovState(snapshotStateBytes, shelleyGenesis, Optional.empty());
  }

  static GovState fromGenesisGovState(
      byte[] snapshotStateBytes, Optional<ShelleyGenesis> shelleyGenesis, Optional<Era> birthEra) {
    // WB-11: a scheduled Conway-or-later birth starts in Conway even when its genesis major is
    // below 9. Upstream translates the epoch-0 chain into Conway with a `def` VState (empty,
    // tracked DRep state; Translation.hs translateCertState), and hardforkConwayBootstrapPhase
    // (pvMajor == 9, Conway/Era.hs:257-258) is false at major 8, so DRep expiry and thresholds
    // count from genesis. Without this the tracker would stay untracked forever — the translation
    // hook only fires past epoch 0 — and RATIFY would run its no-expiry fallback for the life of
    // the chain.
    boolean scheduledBirthInConway = birthEra.map(e -> e.compareTo(Era.CONWAY) >= 0).orElse(false);
    boolean startsInConway =
        snapshotStateBytes == null
            && (scheduledBirthInConway
                || (shelleyGenesis.isPresent()
                    && shelleyGenesis.get().protocolMajor()
                        >= VoteDelegationState.CONWAY_GENESIS_MAJOR));
    return startsInConway
        ? GovState.EMPTY.withDRepActivity(com.zw3rk.bean.ledger.conway.DRepActivity.EMPTY)
        : GovState.EMPTY;
  }

  /**
   * X18: the Conway parameters a fold from genesis holds at the Conway translation: {@code pp} at
   * protocol version 9.0 when its major is below 9. A chain enters Conway when its parameters reach
   * major 9 (the first major of the era, whose bootstrap phase is {@code pvMajor == 9}:
   * cardano-ledger {@code a8202cd7f3} {@code Conway/Era.hs:257-258}, the relays' {@code
   * cardano-ledger-conway-1.22.1.0} {@code :175-176}); the fold learns no pre-Conway update, so
   * these parameters still carried the Shelley genesis major there. Unchanged when the major is
   * already 9 or more, and when {@code pp} is null or unreadable.
   */
  static byte[] atConwayTranslationMajor(byte[] pp) {
    if (pp == null) {
      return null;
    }
    try {
      return Enact.protocolVersionOf(pp).major() >= VoteDelegationState.CONWAY_GENESIS_MAJOR
          ? pp
          : Enact.applyHardFork(
              pp, new Governance.ProtocolVersion(VoteDelegationState.CONWAY_GENESIS_MAJOR, 0));
    } catch (RuntimeException unreadable) {
      LOG.log(
          System.Logger.Level.WARNING,
          "governance: the from-genesis parameters are unreadable; their protocol version stays"
              + " as it is at the Conway translation: "
              + unreadable);
      return pp;
    }
  }

  /**
   * WB-11: the translation lift with the scheduled-birth exception. A scheduled
   * (configuration-triggered) boot keeps its genesis version across the epoch-0 transitions
   * (upstream carries {@code bppProtocolVersion} over), so no lift runs there; without a known
   * birth era the legacy lift applies. Pure: the holder is read by the caller.
   */
  static byte[] maybeLiftTranslation(byte[] pp, java.util.Optional<Era> birthEra) {
    if (birthEra.isPresent()) {
      return pp;
    }
    return atConwayTranslationMajor(pp);
  }

  /**
   * The holder read behind {@link #maybeLiftTranslation}: a scheduled birth only reads the holder,
   * while the legacy path stores the lift ({@code updateAndGet}), exactly as before WB-11 — RATIFY
   * reads {@code genesisPParams::get} downstream, so a read-only lift would silently unlift the
   * legacy path.
   */
  static byte[] readOrLiftStored(
      java.util.concurrent.atomic.AtomicReference<byte[]> holder,
      java.util.Optional<Era> birthEra) {
    return birthEra.isPresent()
        ? holder.get()
        : holder.updateAndGet(GovernanceBoot::atConwayTranslationMajor);
  }

  /**
   * WS87: attach each snapshot-tabled proposal's byte-exact {@link GovState.ProposalMeta} to the
   * freshly-{@link GovState#seeded} governance state, so a later checkpoint ({@code
   * GovStateCheckpointCodec}) persists it like any followed-block proposal's meta — closing the gap
   * where a TRUST resume that does not re-read the snapshot's raw bytes could not serve a
   * snapshot-tabled proposal's procedure in {@code GetProposals} (reports/WS82.md (d)).
   * Best-effort, like the sibling {@code bindProposals}/{@code bindSnapshotPulser} wiring this
   * mirrors: a decode hiccup leaves {@code gov} unchanged (the prior, pre-WS87 behaviour for that
   * boot), never stalls the node.
   */
  private static GovState withSnapshotProposalMeta(GovState gov, byte[] snapshotStateBytes) {
    if (snapshotStateBytes == null) {
      return gov;
    }
    try {
      return gov.withProposalMeta(
          SnapshotGovStateLoader.decodeProposalMeta(
              SnapshotLoader.rawConwayGovState(snapshotStateBytes)));
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "snapshot proposal meta unavailable (a TRUST resume without the snapshot state would not"
              + " serve these proposals' procedures): "
              + e);
      return gov;
    }
  }

  /**
   * L-A4r-AHEAD: schedule, in {@code blockValidator}'s per-epoch history, the parameters and
   * protocol major the boundary into {@code bootstrapEpoch + 1} puts in force, read from the
   * snapshot's {@code futurePParams} ({@link SnapshotGovStateLoader#decodeNextEpochPParams}). Only
   * a change is scheduled, and the live validator is not touched. A decode failure schedules
   * nothing, which keeps the previous behaviour (the latest known parameters and major).
   * Package-visible for the regression test.
   *
   * @return whether a change was scheduled
   */
  static boolean scheduleSnapshotNextEpoch(
      BlockValidator blockValidator, byte[] snapshotStateBytes, long bootstrapEpoch) {
    try {
      Optional<byte[]> next =
          SnapshotGovStateLoader.decodeNextEpochPParams(
              SnapshotLoader.rawConwayGovState(snapshotStateBytes));
      if (next.isEmpty()
          || java.util.Arrays.equals(
              next.orElseThrow(), SnapshotLoader.rawProtocolParams(snapshotStateBytes))) {
        return false;
      }
      byte[] pp = next.orElseThrow();
      ProtocolParams params = SnapshotLoader.protocolParamsFromArray(pp);
      int major = Math.toIntExact(Enact.protocolVersionOf(pp).major());
      blockValidator.scheduleProtocolParams(bootstrapEpoch + 1, params, major);
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚖️  epoch %d parameters are decided in the snapshot (protocol major %d); candidate"
                  + " forks crossing that boundary are judged under them (L-A4r-AHEAD)",
              bootstrapEpoch + 1, major));
      return true;
    } catch (RuntimeException unreadable) {
      LOG.log(
          System.Logger.Level.WARNING,
          "snapshot futurePParams unreadable; candidate forks past the snapshot's epoch keep the"
              + " latest known parameters: "
              + unreadable);
      return false;
    }
  }

  /**
   * The one-shot {@link GovernanceEnactor}'s enact consumer: one enacted pparams blob fanned into
   * every consumer. Package-visible for the regression test.
   *
   * <p>L-ENACT2: every write is absolute, so the enactor re-delivers the SAME latched outcome to
   * all of them when any one throws. The order narrows the split a failure leaves behind: the pure
   * decodes run before anything is written, and the N2C-served blob — the one consumer the node
   * advertises — is committed last, so it never announces pparams that validation and admission do
   * not yet use.
   *
   * <p>BEAN-AR2-26: the mempool also takes the enacted protocol MAJOR, so a ratified hard fork
   * reaches phase-2 costing at admission, not only the scalars beside it.
   *
   * <p>N21: the sink also takes the previous array back ({@link
   * GovernanceEnactor.ReversibleSink#restore}), for the enactor to call when a rollback crosses
   * below the boundary. Three of the consumers sit outside the block-sink composite and nothing
   * else puts them back: the block validator's live parameters, the mempool, and the N2C-served
   * blob, which is also where the forge reads the major it stamps and its block-packing limits and
   * where the block validator reads its live major. The other two rewind what they took: the
   * governance tracker journals its major with the boundary block, and σ keys the staged reward
   * parameters by the epoch they are in force for, so they are not read before the boundary and the
   * re-crossed boundary stages the same values again.
   */
  static GovernanceEnactor.ReversibleSink oneShotEnactSink(
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.BiConsumer<Long, byte[]> rewardParamsSink,
      java.util.function.Consumer<byte[]> served) {
    return oneShotEnactSink(blockValidator, mempool, rewardParamsSink, served, null);
  }

  /**
   * WS46 (b): the committee cold → hot keys a TRUST resume starts from, stored beside the freeze at
   * the checkpoint's settled point. The TRUST gate ({@code SnapshotBoot.trustLedger}) already
   * refused a sidecar without them, so their absence here means the file changed during the boot:
   * fail closed rather than tally with the snapshot's keys. The next boot's gate then refuses TRUST
   * and fresh-folds.
   */
  static Map<Credential, Optional<Credential>> resumedCommitteeHotKeys(Path dbDir, Point settled) {
    return com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore.loadCommitteeHotKeys(
            dbDir, settled)
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "TRUST resume: the checkpoint sidecar at slot "
                        + (settled == null ? "?" : settled.slotNo())
                        + " carries no committee hot keys (WS46); restart to fresh-fold"));
  }

  /**
   * NDC-B11: whether the sidecar a TRUST resume reads carries the resigned markers. False for a
   * format 4 file, whose hot keys are exact but which forgot every member that resigned; the caller
   * then marks both governance trackers ({@link GovernanceTracker#markCommitteeMarkersUnknown}) so
   * the committee rules read an unknown committee and the next checkpoint says so too. A sidecar
   * that cannot be read answers false: the committee is then unknown, never complete.
   */
  static boolean resumedCommitteeMarkersKnown(Path dbDir, Point settled) {
    return com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore.loadCommittee(
            dbDir, settled)
        .map(
            com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore.CommitteeKeys
                ::markersKnown)
        .orElse(false);
  }

  /**
   * Seed {@code tracker}'s committee cold → hot keys, the same way for the live and the settled
   * governance tracker. A TRUST resume takes the keys at the checkpoint's settled point; a snapshot
   * boot the snapshot's VState; from genesis there are none and every authorization is folded off
   * the chain ({@code GovernanceTracker.applyCommitteeCerts}).
   *
   * <p>RATIFY counts a committee member only through its hot key (cardano-ledger {@code a8202cd7f3}
   * {@code Conway/Rules/Ratify.hs:143-163}), so a seed that misses an authorization made after the
   * snapshot tallies that member as abstaining.
   */
  static void seedCommitteeHotKeys(
      GovernanceTracker tracker,
      Optional<Map<Credential, Optional<Credential>>> resumed,
      SnapshotLedgerStateFactory.GovernanceSeed govSeed) {
    if (tracker == null) {
      return;
    }
    if (resumed.isPresent()) {
      tracker.seedCommitteeHotAuthorizations(resumed.get());
      // The TRUST sidecar never carried resignation anchors: the tracker's anchor map is
      // incomplete from here, so tag 8 refuses rather than serving a partial committee map.
      tracker.markCommitteeAnchorsUnknown();
    } else if (govSeed != null) {
      tracker.seedCommitteeHotAuthorizations(govSeed.committeeHotAuthorizations());
      tracker.seedCommitteeResignationAnchors(govSeed.committeeResignationAnchors());
    }
  }

  /**
   * WS46 (a): tell the one-shot enactor where a TRUST resume starts. When the checkpoint's settled
   * point is past the one-shot's boundary, the restored governance tracker and σ already hold that
   * boundary's major and reward parameters, so only the consumers a TRUST resume starts from the
   * snapshot take it: the block validator, the mempool and the N2C-served pparams (the same
   * consumers, in the same order, as {@link #oneShotEnactSink}). Package-visible for the regression
   * test.
   *
   * @return whether the checkpoint holds the boundary
   */
  static boolean resumeOneShot(
      GovernanceEnactor enactor,
      LedgerPoint settledPoint,
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.Consumer<byte[]> served) {
    if (enactor == null || settledPoint == null) {
      return false;
    }
    boolean held =
        enactor.resumeAt(
            settledPoint,
            oneShotEnactSink(
                blockValidator,
                mempool,
                (effectiveEpoch, pp) -> {
                  /* σ's reward parameters are restored from the checkpoint */
                },
                served,
                null)); // governance's major is restored from the checkpoint
    if (held) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "↻ TRUST resume at slot %d is past the one-shot governance boundary: the checkpoint"
                  + " holds its major and reward parameters; only the served pparams, the"
                  + " validator and the mempool take it (WS46)",
              settledPoint.slot()));
    }
    return held;
  }

  /**
   * WS49 item 1: with {@code -Dcardano.bean.ratify.enact}, a TRUST resume past the one-shot's
   * boundary must serve, validate and admit under the LATEST enacted pparams — what a
   * never-restarted node would be serving — not the bootstrap boundary's stale {@code E+1} that
   * {@link #resumeOneShot} narrowed the one-shot to. Call after the pulser sidecar installs
   * successfully, with {@code freezePParams} read from the installed freeze ({@link
   * RatifyMonitor#installedPParams}).
   *
   * <p>Hands {@code freezePParams} to the same three snapshot-restored consumers as {@link
   * #resumeOneShot} (the served pparams, the block validator and the mempool — never the
   * checkpointed governance tracker or σ, which already hold the boundary's effects), then narrows
   * the one-shot enactor to a true no-op so its later fire at the first replayed block cannot
   * overwrite them with the stale {@code E+1} values.
   *
   * <p>A no-op unless {@link #resumeOneShot}'s narrowing is already engaged (re-derived here from
   * the same {@code settledPoint}): a checkpoint not yet past its boundary needs the one-shot's
   * ordinary fire to REACH that boundary in the first place, and disarming it here would silently
   * skip it. Package-visible for the regression test.
   */
  static void resumeServedPParamsFromFreeze(
      GovernanceEnactor enactor,
      LedgerPoint settledPoint,
      long effectiveEpoch,
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.Consumer<byte[]> served,
      byte[] freezePParams) {
    if (enactor == null
        || settledPoint == null
        || freezePParams == null
        || freezePParams.length == 0) {
      return;
    }
    boolean held =
        enactor.resumeAt(
            settledPoint,
            (epoch, pp) -> {
              /* the freeze's array is served below; the one-shot must not overwrite it */
            });
    if (!held) {
      return; // still ahead of the boundary: the one-shot's own fire must reach it
    }
    oneShotEnactSink(
            blockValidator,
            mempool,
            (epoch, pp) -> {
              /* σ's reward parameters are restored from the checkpoint */
            },
            served,
            null) // governance's major is restored from the checkpoint
        .accept(effectiveEpoch, freezePParams);
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "↻ TRUST resume at slot %d serves the installed freeze's latest enacted pparams"
                + " (epoch %d); the one-shot boundary no longer overwrites them (WS49)",
            settledPoint.slot(), effectiveEpoch));
  }

  /**
   * A TRUST resume installed the pulser freeze sidecar at {@code settledPoint}: hand the
   * snapshot-restored consumers (served pparams, block validator, mempool) what that freeze says
   * the chain has enacted. With {@code ratifyEnact} that is the whole array ({@link
   * #resumeServedPParamsFromFreeze}, WS49).
   */
  static void resumeFromFreeze(
      boolean ratifyEnact,
      GovernanceEnactor enactor,
      LedgerPoint settledPoint,
      long freezeEpoch,
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.Supplier<byte[]> servedNow,
      java.util.function.Consumer<byte[]> serve,
      byte[] freezePParams) {
    if (ratifyEnact) {
      resumeServedPParamsFromFreeze(
          enactor, settledPoint, freezeEpoch, blockValidator, mempool, serve, freezePParams);
      return;
    }
    // WS76 F2: without the flag only the freeze's protocol version is the monitor's to hand over.
    // The one-shot keeps delivering its deferred E+1 parameters, under that version, so its first
    // replayed block cannot put the snapshot-era major back.
    if (enactor == null || settledPoint == null || freezePParams == null) {
      return;
    }
    Governance.ProtocolVersion version;
    try {
      version = Enact.protocolVersionOf(freezePParams);
    } catch (RuntimeException unreadable) {
      return; // keep the previous major rather than guess, as the forward sink does
    }
    final Governance.ProtocolVersion enacted = version;
    java.util.function.BiConsumer<Long, byte[]> oneShot =
        oneShotEnactSink(
            blockValidator,
            mempool,
            (epoch, pp) -> {
              /* σ's reward parameters are restored from the checkpoint */
            },
            serve,
            null); // governance's major is restored from the checkpoint
    boolean held =
        enactor.resumeAt(
            settledPoint, (epoch, pp) -> oneShot.accept(epoch, Enact.applyHardFork(pp, enacted)));
    if (!held) {
      return; // still ahead of the boundary: the one-shot's own fire must reach it, unchanged
    }
    enactedMajorSink(blockValidator, mempool, servedNow, serve).accept(freezeEpoch, freezePParams);
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "↻ TRUST resume at slot %d keeps the protocol version the RATIFY monitor enacted"
                + " (%d.%d, epoch %d); the other parameters stay deferred (WS76)",
            settledPoint.slot(), enacted.major(), enacted.minor(), freezeEpoch));
  }

  /**
   * C5-PP: a boot with a block validator but no RATIFY monitor (a snapshot boot whose governance
   * seed did not decode, or a from-genesis boot without a ratify-capable conway genesis) follows no
   * enacted parameter change: past the snapshot's epoch, or from genesis, the parameters may not be
   * the chain's. {@code snapshotEpoch} is null from genesis. Package-visible for the test.
   */
  static void markNoRatifyMonitor(BlockValidator validator, Long snapshotEpoch) {
    if (validator == null) {
      return;
    }
    if (snapshotEpoch != null) {
      validator.markProtocolParamsUncertain(
          snapshotEpoch + 1,
          "this snapshot boot has no RATIFY monitor, so no boundary after the snapshot's epoch "
              + snapshotEpoch
              + " is followed");
    } else {
      validator.markProtocolParamsUncertain(
          0L,
          "this from-genesis boot has no RATIFY monitor, so no enacted parameter change is"
              + " followed");
    }
  }

  /**
   * C5-PP B2: an enactment {@code RatifyMonitor} gave up delivering ({@code ABANDONED}) leaves
   * {@code validator} on the previous parameters from {@code epoch} on. Package-visible for the
   * regression test.
   */
  static void markAbandonedEnactment(BlockValidator validator, long epoch) {
    validator.markProtocolParamsUncertain(
        epoch, "the RATIFY monitor abandoned delivering the parameters enacted for epoch " + epoch);
  }

  /**
   * C5-PP B2: a TRUST resume at {@code settledSlot} (in {@code epoch}) installed no pulser sidecar,
   * so nothing hands {@code validator} what the boundaries since the snapshot enacted: from that
   * epoch on its parameters may not be the chain's. Package-visible for the regression test.
   */
  static void markResumeWithoutSidecar(BlockValidator validator, long epoch, long settledSlot) {
    validator.markProtocolParamsUncertain(
        epoch,
        "a TRUST resume at slot "
            + settledSlot
            + " installed no pulser sidecar, so the enacted parameters since the snapshot are not"
            + " known");
  }

  /**
   * C5-PP: {@code validator} keeps parameters the RATIFY monitor does not hand it ({@code
   * -Dcardano.bean.ratify.enact=false}); when the array the monitor enacted on entry to {@code
   * epoch} decodes to other parameters than the validator holds for it (or does not decode), they
   * are unknown from {@code epoch} on ({@link BlockValidator#markProtocolParamsUncertain}).
   * Package-visible for the regression test.
   */
  static void markUnappliedEnactment(BlockValidator validator, long epoch, byte[] enacted) {
    ProtocolParams decided;
    try {
      decided = SnapshotLoader.protocolParamsFromArray(enacted);
    } catch (RuntimeException unreadable) {
      validator.markProtocolParamsUncertain(
          epoch, "the parameters the RATIFY monitor enacted for epoch " + epoch + " do not decode");
      return;
    }
    Optional<ProtocolParams> held = validator.protocolParamsForEpoch(epoch);
    if (held.isEmpty() || !held.orElseThrow().equals(decided)) {
      validator.markProtocolParamsUncertain(
          epoch,
          "the RATIFY monitor enacted protocol parameters for epoch "
              + epoch
              + " that this validator does not apply (-D"
              + Enact.RATIFY_ENACT_PROPERTY
              + "=false)");
    }
  }

  /**
   * WS76 F2 (owner decision 2026-10-01: "follow the RATIFY monitor"): hand ONLY the protocol
   * version of an array the RATIFY monitor enacted (forward at a boundary, or re-delivered on a
   * rollback across one) to the consumers the protocol major governs: the block validator's
   * per-epoch history ({@link BlockValidator#refreshProtocolMajor}), the mempool, and the served
   * pparams — whose major is also what the block validator reads live and what the forge stamps.
   * Every other candidate parameter stays deferred behind {@code -Dcardano.bean.ratify.enact}. It
   * is the same source governance already follows without the flag ({@code
   * adoptDelegatedProtocolMajor}). An unreadable version changes nothing. The served pparams are
   * written last, as the full sinks do (L-ENACT2). Any consumer may be {@code null}.
   */
  static java.util.function.BiConsumer<Long, byte[]> enactedMajorSink(
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.Supplier<byte[]> servedNow,
      java.util.function.Consumer<byte[]> serve) {
    return enactedMajorSinkInEpoch(
        blockValidator, mempool, servedNow, serve == null ? null : (e, pp) -> serve.accept(pp));
  }

  /**
   * As {@link #enactedMajorSink(BlockValidator, Mempool, java.util.function.Supplier,
   * java.util.function.Consumer)}, handing the served array its epoch (HC21 F5: {@code
   * SnapshotNodeQueryState#enactInEpoch}).
   */
  static java.util.function.BiConsumer<Long, byte[]> enactedMajorSinkInEpoch(
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.Supplier<byte[]> servedNow,
      java.util.function.BiConsumer<Long, byte[]> serve) {
    return (effectiveEpoch, pp) -> {
      Governance.ProtocolVersion version;
      try {
        version = Enact.protocolVersionOf(pp);
      } catch (RuntimeException unreadable) {
        return; // keep the previous major rather than guess
      }
      int major = Math.toIntExact(version.major());
      if (blockValidator != null) {
        blockValidator.refreshProtocolMajor(effectiveEpoch, major);
      }
      if (mempool != null) {
        mempool.setProtocolMajor(major);
      }
      byte[] served = servedNow == null ? null : servedNow.get();
      if (serve == null || served == null) {
        return;
      }
      // AD18: a present-but-undecodable served array is guarded like the candidate above: "an
      // unreadable version changes nothing". The validator and mempool majors are already
      // updated; only the serve step is skipped, so a corrupt served blob cannot throw out of the
      // boundary or rollback sink.
      boolean differs;
      try {
        differs = !version.equals(Enact.protocolVersionOf(served));
      } catch (RuntimeException unreadable) {
        return;
      }
      if (differs) {
        serve.accept(effectiveEpoch, Enact.applyHardFork(served, version));
      }
    };
  }

  static GovernanceEnactor.ReversibleSink oneShotEnactSink(
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.BiConsumer<Long, byte[]> rewardParamsSink,
      java.util.function.Consumer<byte[]> served,
      GovernanceTracker governanceTracker) {
    return oneShotEnactSinkInEpoch(
        blockValidator,
        mempool,
        rewardParamsSink,
        (epoch, pp) -> served.accept(pp),
        governanceTracker);
  }

  /**
   * As {@link #oneShotEnactSink(BlockValidator, Mempool, java.util.function.BiConsumer,
   * java.util.function.Consumer, GovernanceTracker)}, handing the served array the epoch it is in
   * force from (HC21 F5: {@code SnapshotNodeQueryState#enactInEpoch}, for the one-shot's folded
   * boundary). A restore names the boundary its {@code accept} was given; one this sink never
   * accepted names {@link Long#MIN_VALUE}, i.e. the whole retained window, which then lies below
   * the boundary.
   */
  static GovernanceEnactor.ReversibleSink oneShotEnactSinkInEpoch(
      BlockValidator blockValidator,
      Mempool mempool,
      java.util.function.BiConsumer<Long, byte[]> rewardParamsSink,
      java.util.function.BiConsumer<Long, byte[]> served,
      GovernanceTracker governanceTracker) {
    return new GovernanceEnactor.ReversibleSink() {
      private volatile long acceptedEpoch = Long.MIN_VALUE;

      @Override
      public void accept(Long effectiveEpoch, byte[] pp) {
        ProtocolParams enacted = SnapshotLoader.protocolParamsFromArray(pp);
        int enactedMajor = Math.toIntExact(Enact.protocolVersionOf(pp).major());
        if (blockValidator != null) {
          blockValidator.refreshProtocolParams(
              effectiveEpoch, enacted, enactedMajorOrNull(pp)); // phase-1 + fork history (L-A4r)
        }
        if (mempool != null) {
          // WS51 L5: one atomic pass (arm once, publish both, one rebuild) — see the recurring
          // enact sink above for why the two separate setters this replaced left a window open.
          mempool.setProtocolParamsAndMajor(enacted, enactedMajor);
        }
        if (governanceTracker != null) {
          governanceTracker.setProtocolMajor(enactedMajor);
        }
        rewardParamsSink.accept(effectiveEpoch, pp); // L-RWPP: rho/tau/a0/nOpt
        acceptedEpoch = effectiveEpoch;
        served.accept(effectiveEpoch, pp); // N2C-served pparams (GetCurrentPParams) — last
      }

      @Override
      public void restore(byte[] parentPParams) {
        // N21: the decodes first, as in accept, then the consumers in the reverse of accept's
        // order. The served blob goes first: the forge stamps and packs from it, and the enactor
        // reads it as the array in force, so if a later consumer throws here the re-crossed
        // boundary still finds the parent's array and enacts for every consumer again.
        ProtocolParams parent = SnapshotLoader.protocolParamsFromArray(parentPParams);
        int parentMajor = Math.toIntExact(Enact.protocolVersionOf(parentPParams).major());
        served.accept(acceptedEpoch, parentPParams);
        if (mempool != null) {
          mempool.setProtocolParamsAndMajor(parent, parentMajor);
        }
        if (blockValidator != null) {
          // The live parameters only. The per-epoch history is left as accept wrote it: below the
          // boundary's entry it already answers the parent epoch's array, and the entry itself is
          // what the first block of the re-crossed boundary is judged under before it is applied.
          blockValidator.refreshProtocolParams(parent);
        }
      }
    };
  }

  /**
   * K-ENACTSEED — assemble the {@link RatifySeed} from whichever source this boot actually has.
   *
   * <p><b>Snapshot arm</b>: the decoded {@code GovernanceSeed} + the served pparams. Since L-RATFRZ
   * the seed supplies only what has no live source — the boot committee membership and quorum, each
   * snapshot proposal's expiry and {@code gasProposedIn} — and the electorate itself is live, as on
   * the from-genesis arm ({@link #recurringRatifyInputs}). The one-shot {@code GovernanceEnactor}
   * still ratifies the first boundary on the snapshot's frozen pulser, whose electorate and
   * distribution come from the same instant.
   *
   * <p><b>From-genesis arm</b>: {@code conway-genesis.json} is the governance seed. The committee
   * membership and its quorum come from the file, each member's HOT credential from the chain fold
   * ({@code GovernanceTracker.committeeHotAuthorizations}), each action's expiry from the live
   * {@code GovState} meta, and the treasury bound from the live pots — so nothing here is invented.
   * It arms only when the file carries the voting thresholds; without them ratification would run
   * against a DEFAULT threshold and could enact a set the network did not, and an enacted action's
   * deposit is stake. Fail-closed there means the deposit is returned late (at expiry) rather than
   * wrongly, which is the recoverable direction.
   *
   * <p><b>DRep expiry.</b> The governance fold tracks every DRep's {@code drepExpiry} and the
   * dormant-epoch counter ({@code DRepActivity}), seeded from the snapshot's {@code VState} ({@link
   * #withSnapshotDRepActivity}) or tracked from the first block of a chain that starts in Conway,
   * or from the Conway translation of one with earlier eras ({@link #fromGenesisGovState}); the
   * monitor freezes them with each pulser and tallies {@code reCurrentEpoch > drepExpiry} ({@code
   * RatifyMonitor.assemble}). What this seed supplies in {@link #recurringRatifyInputs} is only the
   * fallback for a state that tracks none: every DRep NOT expired, each Yes proven live (L-RATFRZ).
   * That pair under-ratifies, which costs a late deposit return and an uncredited treasury
   * withdrawal; it is not a safe resting state.
   */
  static RatifySeed buildRatifySeed(
      SnapshotLedgerStateFactory.GovernanceSeed govSeed,
      byte[] snapshotStateBytes,
      SnapshotNodeQueryState snapshotQueryState,
      GovernanceTracker governanceTracker,
      Optional<ConwayGenesis> conwayGenesis,
      java.util.concurrent.atomic.AtomicReference<byte[]> genesisPParams,
      EpochSchedule govEpochs,
      LedgerPoint basePoint,
      java.util.function.LongSupplier treasury,
      // WB-11: the schedule's birth era (empty when unconfigured). A scheduled birth is
      // configuration-triggered: its version is known, not assumed at the Conway translation.
      Optional<Era> birthEra) {
    if (governanceTracker == null) {
      return null; // RATIFY needs the live governance state on either arm
    }
    final GovernanceTracker gov = governanceTracker;
    if (govSeed != null && snapshotQueryState != null) {
      final SnapshotLedgerStateFactory.GovernanceSeed seed = govSeed;
      Map<com.zw3rk.bean.ledger.conway.Governance.GovActionId, Long> proposedIn = Map.of();
      try {
        proposedIn =
            SnapshotGovStateLoader.decodeProposedIn(
                SnapshotLoader.rawConwayGovState(snapshotStateBytes));
      } catch (RuntimeException e) {
        // Without it no Yes on a snapshot proposal is provable: the tally only gets harder.
        LOG.log(System.Logger.Level.WARNING, "snapshot gasProposedIn unavailable: " + e);
      }
      LiveCommittee committee =
          new LiveCommittee(
              seed.seed().committeeMembers(),
              seed.seed().committeeThreshold(),
              seed.seed().committeeElected());
      committee.enteredEpochSeed(seed.bootstrapEpoch());
      // DEBUG-EPOCHSTATE (tag 8): the enacted membership at the tip's epoch, or empty when the
      // monitor has not entered it yet (boundary work pending) or a skipped tally poisons it —
      // tag 8 refuses there instead of serving the previous epoch's committee.
      final LiveCommittee committeeForQueries = committee;
      if (snapshotQueryState != null) {
        snapshotQueryState.bindCommitteeMembership(
            tipEpoch ->
                tipEpoch <= committeeForQueries.enteredEpoch()
                        && tipEpoch < committeeForQueries.staleFromEpoch()
                    ? java.util.Optional.of(
                        new CommitteeMembership(
                            committeeForQueries.members(),
                            committeeForQueries.quorum(),
                            committeeForQueries.present()))
                    : java.util.Optional.empty());
      }

      final Map<com.zw3rk.bean.ledger.conway.Governance.GovActionId, Long> seedProposedIn =
          proposedIn;
      final long seedActivity = dRepActivityOf(snapshotQueryState.protocolParametersCbor());
      // NDC-3/NDC-4: the constitution's guardrails script, for the GOV guardrails rule. Unknown,
      // never guessed, when the snapshot's constitution does not decode. The anchor travels with
      // it ({@link SnapshotGovStateLoader#decodeConstitution}): the snapshot arm needs only the
      // hash, and the sidecar carries both so a TRUST resume restores the same constitution.
      RatifyMonitor.Guardrails bootGuardrails = null;
      byte[] bootConstitutionAnchor = null;
      try {
        SnapshotGovStateLoader.Constitution constitution =
            SnapshotGovStateLoader.decodeConstitution(
                SnapshotLoader.rawConwayGovState(snapshotStateBytes));
        bootGuardrails = new RatifyMonitor.Guardrails(constitution.guardrails());
        bootConstitutionAnchor = constitution.anchor();
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "snapshot constitution unavailable: the GOV guardrails rule is not judged: " + e);
      }
      return new RatifySeed(
          seed.epochs(),
          seed.bootstrapEpoch(),
          seed.seed().govRelation(),
          snapshotQueryState::protocolParametersCbor,
          epoch ->
              recurringRatifyInputs(
                  committee,
                  gov,
                  seed.committeeMinSize(),
                  epoch,
                  // L-RAT: the real treasury pot, fail-closed to 0 before pots are seeded — a
                  // stalled withdrawal is re-ratified next boundary, an over-draw is not.
                  treasury.getAsLong(),
                  id -> seed.seed().expiresAfter().getOrDefault(id, epoch - 1 + 1_000_000L),
                  seedProposedIn,
                  Math.min(
                      seedActivity, dRepActivityOf(snapshotQueryState.protocolParametersCbor()))),
          candidate -> {
            /* the served pparams are authoritative on a snapshot boot */
          },
          "snapshot",
          committee::adopt,
          committee,
          seed.committeeMinSize(),
          bootGuardrails,
          bootConstitutionAnchor);
    }
    if (genesisPParams.get() == null) {
      return null; // no conway-genesis voting thresholds ⇒ no seed
    }
    // WS38 M2: upstream installs governance — the committee, both voting-threshold groups, an
    // empty completed pulser — at the CONWAY TRANSLATION (cardano-ledger a8202cd7f3,
    // Conway/Translation.hs:71-83), from exactly the Conway genesis fields this arm reads. There is
    // no snapshot "boot instant" to date that from on a from-genesis boot, so basePoint is ALWAYS
    // null here (SnapshotBundleLoader assigns it only inside its snapshot-present branch); a
    // from-genesis fold has no earlier instant than the chain's own origin either, so origin
    // (LedgerPoint.GENESIS, slot 0) dates it.
    //
    // WS56: WS52 H1 turned this arm off (owner decision 2026-09-29, "revert now, fix properly"):
    // a warm restart used to rebuild σ alone and start governance, the committee and the monitor
    // at genesis, so a monitor armed here made σ depend on restart history. The warm rebuild now
    // folds governance, σ and this monitor together (LedgerStage.rebuildFromGenesis), and a warm
    // restart equals the cold fold (Regression_ws56_warm_rebuild_equals_the_cold_fold).
    LedgerPoint origin = basePoint != null ? basePoint : LedgerPoint.GENESIS;
    ConwayGenesis conway = conwayGenesis.orElseThrow(); // implied by a non-null genesisPParams
    LiveCommittee committee =
        new LiveCommittee(
            conway.committeeMembers(),
            conway.committeeThreshold(),
            !conway.committeeMembers().isEmpty());
    committee.enteredEpochSeed(govEpochs.epochOf(origin.slot()));
    return new RatifySeed(
        govEpochs,
        govEpochs.epochOf(origin.slot()),
        com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation.ROOT,
        genesisPParams::get,
        epoch ->
            recurringRatifyInputs(
                committee,
                gov,
                conway.committeeMinSize(),
                epoch,
                treasury.getAsLong(),
                // The same "cannot expire" default as the snapshot arm for an id without meta: a
                // proposal whose expiry we do not know must not be swept as expired.
                id -> epoch - 1 + 1_000_000L,
                Map.of(), // every proposal is folded from genesis, so its meta carries proposedIn
                Math.min(conway.dRepActivity(), dRepActivityOf(genesisPParams.get()))),
        genesisPParams::set,
        "conway-genesis",
        committee::adopt,
        committee,
        conway.committeeMinSize(),
        genesisGuardrails(conway),
        genesisConstitutionAnchor(conway),
        // L1: read before the fold lifts the holder at the Conway translation. WB-11: a
        // scheduled birth is configuration-triggered, so its version is known, not assumed —
        // the flag stays down even for a genesis major below 9.
        protocolMajorBelowConway(genesisPParams.get()) && birthEra.isEmpty());
  }

  /**
   * L1: whether {@code pp} states a protocol major below 9, the first Conway major: a fold from
   * such a genesis assumes the Conway translation's version ({@link
   * RatifySeed#conwayVersionAssumed}). Unreadable counts as assumed.
   */
  static boolean protocolMajorBelowConway(byte[] pp) {
    try {
      return pp == null
          || Enact.protocolVersionOf(pp).major() < VoteDelegationState.CONWAY_GENESIS_MAJOR;
    } catch (RuntimeException unreadable) {
      return true;
    }
  }

  /**
   * DEBUG-EPOCHSTATE gate 10 (R2): the genesis constitution's guardrails half for the from-genesis
   * seed, or null when the document carries none (the narrower sibling boots unknown, as before).
   */
  private static RatifyMonitor.Guardrails genesisGuardrails(ConwayGenesis conway) {
    return conway.constitution() == null
        ? null
        : new RatifyMonitor.Guardrails(conway.constitution().guardrails());
  }

  /**
   * DEBUG-EPOCHSTATE gate 10 (R2): the genesis constitution's verbatim anchor bytes for the
   * from-genesis seed, or null when the document carries none.
   */
  private static byte[] genesisConstitutionAnchor(ConwayGenesis conway) {
    return conway.constitution() == null ? null : conway.constitution().anchor();
  }

  /** {@code dRepActivity} (pparams idx 29) of a served Conway array, or 0 if unreadable. */
  static long dRepActivityOf(byte[] pparams) {
    try {
      return pparams == null
          ? 0L
          : com.zw3rk.bean.ledger.conway.PParamsScalars.decode(pparams)
              .scalars()
              .get("dRepActivity");
    } catch (RuntimeException unreadable) {
      return 0L; // proves no Yes: the tally only gets harder
    }
  }

  /**
   * σ as the DRep pulser reads it beside the stake ({@link
   * com.zw3rk.bean.ledger.conway.LiveRatifyInputs.PulserLedger}). The monitor asks while σ crosses
   * a boundary, after its tick and its deposit returns and before the block's own transactions
   * ({@code LedgerStateTracker.advanceEpochTo}'s {@code afterEpochTick}), which is where upstream
   * takes the pulser ({@code setFreshDRepPulsingState} on the state after EPOCH, cardano-ledger
   * {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs:376}):
   *
   * <ul>
   *   <li>the tracked proposal deposits are then exactly those of the proposals the boundary kept
   *       ({@code dpProposalDeposits}, {@code Conway/Governance.hs:511});
   *   <li>an account's pool is σ's stake delegation ({@code dpAccounts}, {@code :499});
   *   <li>a pool's reward account is that of its CURRENT registration, after the boundary activated
   *       a staged re-registration and reaped the retired ({@code dpStakePools}, {@code :513}), not
   *       the parameters frozen in a stake snapshot.
   * </ul>
   */
  static com.zw3rk.bean.ledger.conway.LiveRatifyInputs.PulserLedger pulserLedger(
      LedgerStateTracker sigma) {
    return new com.zw3rk.bean.ledger.conway.LiveRatifyInputs.PulserLedger() {
      @Override
      public Map<Credential, Long> proposalDeposits() {
        return sigma.ledgerState().proposalDepositsByReturnCredential();
      }

      @Override
      public Optional<Credential> stakePoolOf(Credential account) {
        return sigma
            .ledgerState()
            .delegatedPool(account)
            .map(hex -> Credential.keyHash(java.util.HexFormat.of().parseHex(hex)));
      }

      @Override
      public Optional<Credential> rewardAccountOf(Credential pool) {
        return sigma
            .ledgerState()
            .currentPoolParametersOf(java.util.HexFormat.of().formatHex(pool.hash()))
            .map(com.zw3rk.bean.ledger.conway.PoolParameters::rewardAccount);
      }
    };
  }

  /**
   * {@code dRepActivity} of a Conway pparams array for the governance fold, or {@code -1} when it
   * cannot be read: the fold then stops tracking DRep expiries rather than set one from a guess
   * ({@link #dRepActivityOf}'s 0 would expire every DRep in the epoch it votes).
   */
  static long dRepActivityOrUnknown(byte[] pparams) {
    try {
      if (pparams == null || pparams.length == 0) {
        return -1L;
      }
      Long activity =
          com.zw3rk.bean.ledger.conway.PParamsScalars.decode(pparams).scalars().get("dRepActivity");
      return activity == null || activity < 0 ? -1L : activity;
    } catch (RuntimeException unreadable) {
      return -1L;
    }
  }

  /**
   * WS49: the committee's {@code CommitteeState} (seats + quorum + status) from its cold-credential
   * membership and a separate cold → hot map, extracted out of {@link #recurringRatifyInputs} so
   * {@code RatifyMonitor.postEnact} can combine a FRESH (post-enactment) {@code membership} with a
   * PRE-BLOCK {@code hotKeys} capture, instead of one live call that reads both at the same instant
   * (see {@code RatifyMonitor.postEnact}'s javadoc for why that single read is one boundary early).
   *
   * <p>The seats are in the order of their cold credentials ({@link CommitteeMembership#ORDER}): a
   * seat does not name its member, and the pulser freeze sidecar writes the seats in this order.
   */
  static com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState committeeStateFrom(
      CommitteeMembership membership,
      Map<Credential, Optional<Credential>> hotKeys,
      long committeeMinSize,
      long enteringEpoch) {
    long ratifyEpoch = enteringEpoch - 1;
    Map<Credential, Long> members = membership.members();
    List<com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember> seats =
        new java.util.ArrayList<>(members.size());
    long active = 0;
    for (Map.Entry<Credential, Long> e : members.entrySet()) {
      Optional<Credential> hotKey = hotKeys.getOrDefault(e.getKey(), Optional.empty());
      boolean counts = ratifyEpoch <= e.getValue() && hotKey.isPresent();
      if (counts) {
        active++;
      }
      seats.add(
          new com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember(hotKey, counts));
    }
    boolean elected = membership.present();
    return new com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState(
        seats, membership.quorum(), elected, elected && active >= committeeMinSize);
  }

  /**
   * The recurring monitor's best-effort RATIFY inputs, one shape for both seeds (L-RATFRZ). The
   * three distribution fields are placeholders: {@code RatifyMonitor} replaces them with the live
   * ones via {@code LiveRatifyInputs.assemble}, which reads only {@code dRepExpired}, {@code
   * committee}, {@code expiresAfter}, {@code treasury} and {@code dRepYesProof} back out of this
   * base. {@code enteringEpoch - 1} is upstream's {@code reCurrentEpoch}.
   *
   * <p><b>The electorate is live, like the distribution it is tallied against.</b> The DRep stake
   * distribution is computed from the live delegations and registrations; the electorate used to be
   * the snapshot's frozen {@code psDRepState}, which called every DRep registered after the
   * snapshot expired (dropping its Yes AND its No) and never saw a DRep renew. The committee used
   * the snapshot's frozen hot keys and the boot membership. Now:
   *
   * <ul>
   *   <li><b>committee</b> — the membership as the monitor's enacted chain has evolved it ({@link
   *       LiveCommittee}), each member's hot key from the live fold ({@code
   *       GovernanceTracker.committeeHotAuthorizations}, seeded from the snapshot VState), term
   *       checked against {@code reCurrentEpoch};
   *   <li><b>DRep expiry</b> — the FALLBACK for a governance state that tracks no {@code
   *       drepExpiry} ({@code DRepActivity.UNTRACKED}; a tracked state's expiries replace this pair
   *       in {@code RatifyMonitor.assemble}). No registered DRep is called expired, and instead
   *       each <em>Yes</em> must be PROVEN to come from an unexpired DRep: upstream's RATIFY reads
   *       the stored {@code drepExpiry}, which a DRep's vote sets to {@code voteEpoch +
   *       dRepActivity} (the dormant counter is 0 while any proposal is active, because submitting
   *       one resets it and an active one stops it growing). A vote is cast no earlier than the
   *       action's {@code gasProposedIn}, and the expiry only grows afterwards, so a Yes is
   *       provably live when {@code reCurrentEpoch <= proposedIn + dRepActivity}. A Yes that is not
   *       provable is ignored; a No or a non-vote from a DRep that is really expired stays in the
   *       total. Both errors only LOWER the ratio: this tally may under-ratify, it cannot
   *       over-ratify. {@code dRepActivity} is the smaller of the seed's and the current value, so
   *       a later increase cannot widen the proof.
   * </ul>
   */
  static com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs recurringRatifyInputs(
      LiveCommittee committee,
      GovernanceTracker governanceTracker,
      long committeeMinSize,
      long enteringEpoch,
      long treasury,
      java.util.function.ToLongFunction<com.zw3rk.bean.ledger.conway.Governance.GovActionId>
          seedExpiry,
      Map<com.zw3rk.bean.ledger.conway.Governance.GovActionId, Long> seedProposedIn,
      long dRepActivity) {
    long ratifyEpoch = enteringEpoch - 1;
    com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState committeeState =
        committeeStateFrom(
            new CommitteeMembership(committee.members(), committee.quorum(), committee.present()),
            governanceTracker.committeeHotAuthorizations(),
            committeeMinSize,
            enteringEpoch);
    GovState live = governanceTracker.govState();
    return new com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs(
        new com.zw3rk.bean.ledger.conway.DRepStakeDistribution(Map.of()),
        cred -> false, // see the javadoc: expiry is handled by the Yes proof, conservatively
        List.of(),
        0L,
        committeeState,
        id ->
            live.proposalMeta(id)
                .map(GovState.ProposalMeta::expiresAfter)
                .orElseGet(() -> seedExpiry.applyAsLong(id)),
        treasury,
        (dRep, action) -> {
          Long proposedIn =
              live.proposalMeta(action)
                  .map(GovState.ProposalMeta::proposedIn)
                  .orElse(seedProposedIn.get(action));
          return proposedIn != null && dRepActivity > 0 && ratifyEpoch <= proposedIn + dRepActivity;
        });
  }

  /**
   * Bind the live ledger + governance state into the N2C query states: the serialized
   * LedgerReadGate over the staking tracker (network id, and on the snapshot path
   * MAX_LOVELACE_SUPPLY, set BEFORE the bind), then the vote-delegation (tag 28) and
   * snapshot-proposals (tag 31) binds from the GovernanceTracker. {@code chainMaxLovelaceSupply} is
   * the shelley-genesis supply for the from-genesis GetStakeDistribution2 denominator.
   */
  static void bindLiveLedgerIntoQueries(
      SnapshotNodeQueryState snapshotQueryState,
      ChainNodeQueryState chainQueryState,
      LedgerStateTracker ledgerStateTracker,
      GovernanceTracker governanceTracker,
      int networkId,
      byte[] snapshotStateBytes,
      long chainMaxLovelaceSupply,
      // S4c (fold-l0): the LiveLedger once FollowSinkStage builds it (null-safe supplier — the
      // N2C staking projections then read through atTip().readCore, same lock, no ordering
      // lock). Null on tool paths (PastPointOracleMain) keeps today's tracker gate.
      java.util.function.Supplier<com.zw3rk.bean.consensus.ledger.LiveLedger> liveLedger) {
    // Wire the live staking ledger into the N2C query state so GetStakePools /
    // Delegations+Rewards
    // / StakeDelegDeposits (`query stake-pools`, `query stake-address-info`, the `transaction
    // build` deposit-sizing path) read the real pool/delegation/reward state.
    //
    // Bind the SERIALIZED gate, not a bare supplier. `ledgerState()` synchronizes only the
    // reference fetch, so a bare supplier left the whole projection running unlocked against a
    // LedgerState and StakeSnapshots that both document themselves as not thread-safe: a query
    // straddling a fold could return a torn mark/set/go triple as authoritative stake, throw
    // ConcurrentModificationException mid-scan, or report a registered credential as
    // unregistered during a map resize. LedgerReadGate.over runs each projection inside one hold
    // of the monitor the fold holds (every LedgerStateTracker mutator is a synchronized instance
    // method, so the tracker instance IS that monitor, and the hold is re-entrant with
    // ledgerState()). Until the tracker exists (or on a node without one) the queries answer
    // empty.
    //
    // Set the network id and supply BEFORE the bind: both are read by staking projections, and
    // publishing the gate first left a boot-race window in which `query pool-params` could emit a
    // testnet-flagged 0xE0 reward-account header on mainnet.
    if (snapshotQueryState != null && ledgerStateTracker != null) {
      final LedgerStateTracker lstForQueries = ledgerStateTracker;
      // The network id fixes the reward-account header in the GetStakePoolParams/GetPoolState
      // staking replies (0 testnet / 1 mainnet) — same value used for the UTxO bootstrap above.
      snapshotQueryState.setNetworkId(networkId);
      // maxLovelaceSupply is the basis of the GetStakeDistribution2 circulation denominator
      // (maxLovelaceSupply − reserves); 45e15 across Cardano networks.
      snapshotQueryState.setMaxLovelaceSupply(MAX_LOVELACE_SUPPLY);
      // S4c (fold-l0 §1.1: GovernanceBoot:2668 → readCore): the staking projections read the
      // adopted tip through the LiveLedger — the same tracker state underneath, same monitor,
      // no ordering lock (M1). Until the ledger binds, the tracker gate below, as today.
      snapshotQueryState.bindLedgerState(
          LedgerReadGate.overLive(
              liveLedger == null ? () -> null : liveLedger,
              LedgerReadGate.over(lstForQueries, lstForQueries::ledgerState)));
    } else if (chainQueryState != null && ledgerStateTracker != null) {
      // P1-a: the snapshot-less (from-genesis / magic-164) path. The SAME tracker folds
      // the reward / delegation / pool state here too (FullNodeMain.buildLedgerStateTracker seeds
      // it from shelley-genesis and ticks each boundary), but ChainNodeQueryState was never wired
      // to read it — so `query stake-address-info` (tag 10) read unregistered/0 on magic-164 even
      // though the tracker held the true balance. Bind the same synchronized read handle the
      // snapshot path uses, enabling tags 10/16/17 and GetStakeDistribution2 (37). The supply is
      // the shelley-genesis value the pots were seeded with, so circulation = supply − reserves
      // matches the ledger. Deposit and pool-state queries stay empty on this path.
      final LedgerStateTracker lstForQueries = ledgerStateTracker;
      chainQueryState.setNetworkId(networkId);
      chainQueryState.setMaxLovelaceSupply(chainMaxLovelaceSupply);
      // S4c (fold-l0 §1.1: GovernanceBoot:2682 → readCore): as the snapshot path above.
      chainQueryState.bindLedgerState(
          LedgerReadGate.overLive(
              liveLedger == null ? () -> null : liveLedger,
              LedgerReadGate.over(lstForQueries, lstForQueries::ledgerState)));
    }
    // Wire the live vote-delegation state (the GovernanceTracker's VoteDelegationState) into
    // GetFilteredVoteDelegatees (28) — the 3rd query `cardano-cli query stake-address-info`
    // fires.
    // The tracker already folds every Conway vote-delegation cert (staker → DRep); this exposes
    // that map on the query path. Until now tag 28 always answered empty.
    if (snapshotQueryState != null && governanceTracker != null) {
      final GovernanceTracker gtForQueries = governanceTracker;
      snapshotQueryState.bindVoteDelegation(gtForQueries::delegationState);
      // DEBUG-EPOCHSTATE (tag 8): the live committee authorizations, resignation anchors and
      // their completeness flag for the VState committee map.
      snapshotQueryState.bindCommitteeHotAuthorizations(gtForQueries::committeeHotAuthorizations);
      snapshotQueryState.bindCommitteeResignationAnchors(gtForQueries::committeeResignationAnchors);
      snapshotQueryState.bindCommitteeAnchorsKnown(gtForQueries::committeeAnchorsKnown);
      // Wire GetProposals (31), the 4th query `query stake-address-info` fires (gov-deposit
      // column). WS80: it serves the DRep pulser's proposals for the tip's epoch, as a stock node
      // does — the snapshot's own pulser in the snapshot's epoch (bound here), the RATIFY monitor's
      // freeze after a boundary (bound in buildRatifyMonitor). The snapshot's live GovActionStates
      // give a snapshot-tabled proposal's procedure and epochs, and the live GovState is the
      // fallback when no freeze exists. Best-effort: a decode hiccup leaves tag 31 answering
      // empty, never stalls the node.
      if (snapshotStateBytes != null) {
        try {
          java.util.Map<com.zw3rk.bean.ledger.conway.Governance.GovActionId, byte[]>
              snapshotProposals =
                  SnapshotGovStateLoader.loadProposalGovActionStatesRaw(
                      SnapshotLoader.rawConwayGovState(snapshotStateBytes));
          snapshotQueryState.bindProposals(
              snapshotProposals,
              () -> gtForQueries.govState().tabledProposals().keySet(),
              gtForQueries::govState); // also serve post-snapshot proposals byte-exact (residual 2)
          // WS80: in the snapshot's epoch GetProposals serves the snapshot's own DRep pulser.
          snapshotQueryState.bindSnapshotPulser(
              SnapshotLoader.loadEpoch(snapshotStateBytes),
              SnapshotGovStateLoader.loadPulserGovActionStatesRaw(
                  SnapshotLoader.rawConwayGovState(snapshotStateBytes)));
        } catch (RuntimeException e) {
          LOG.log(
              System.Logger.Level.WARNING,
              "snapshot proposals unavailable (GetProposals serves empty): " + e);
        }
      }
    }
  }

  /**
   * sigma-8b / K-ENACTSEED: resolve the CONWAY genesis (conway-genesis.json beside the shelley
   * genesis, the musashi/upstream-testnet convention) and parse it. sigma-8b needed only {@code
   * govActionLifetime} from it (proposal-deposit TRACKING); K-ENACTSEED needs the rest — committee,
   * voting thresholds, governance scalars — because on a snapshot-less boot this file is the entire
   * governance seed, and without it RATIFY cannot run and an enacted action's deposit is never
   * returned.
   *
   * <p>Absent, unreadable, unparsable, or a null shelley genesis path all yield {@link
   * Optional#empty()}: the lifetime stays unseeded and no monitor is armed, which is the prior
   * behaviour. Unparsable is logged, never thrown — a corrupt sibling must not stop the node
   * following.
   */
  static Optional<ConwayGenesis> loadConwayGenesis(Path shelleyGenesisFile) {
    return loadConwayGenesis(shelleyGenesisFile, null);
  }

  /**
   * As {@link #loadConwayGenesis(Path)}, resolving through the located node config first (Item
   * 4) and failing closed on a declared {@code ConwayGenesisHash} mismatch (Item 5). A null
   * config keeps the legacy sibling-only read. Only the hash mismatch throws — every other
   * failure still degrades to unseeded tracking, as before.
   */
  static Optional<ConwayGenesis> loadConwayGenesis(
      Path shelleyGenesisFile, NodeConfigFile nodeConfig) {
    try {
      Optional<ConwayGenesis> parsed = ConwayGenesis.readSibling(shelleyGenesisFile, nodeConfig);
      parsed.ifPresent(
          conway -> {
            Path seededFrom =
                nodeConfig == null
                    ? (shelleyGenesisFile == null
                        ? null
                        : shelleyGenesisFile.resolveSibling(ConwayGenesis.FILE_NAME))
                    : nodeConfig.resolveGenesisFile(
                        NodeConfigFile.CONWAY_GENESIS_FILE,
                        ConwayGenesis.FILE_NAME,
                        shelleyGenesisFile);
            LOG.log(
                System.Logger.Level.WARNING,
                String.format(
                    "🏛️  conway-genesis: govActionLifetime=%s seeded from %s (proposal-deposit"
                        + " tracking armed from genesis); %d committee member(s), voting"
                        + " thresholds %s",
                    conway.govActionLifetimeIfPresent().stream()
                        .mapToObj(Long::toString)
                        .findFirst()
                        .orElse("absent"),
                    seededFrom,
                    conway.committeeMembers().size(),
                    conway.ratifyCapable() ? "present" : "ABSENT (no RATIFY seed)"));
          });
      return parsed;
    } catch (NodeConfigFile.GenesisHashMismatchException mismatch) {
      throw mismatch;
    } catch (IOException | RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🏛️  conway-genesis unparsable (" + e + ") — proposal-deposit tracking stays off");
      return Optional.empty();
    }
  }

  /**
   * The ENACTED protocol major of the served pparams, for the accept-side {@code ObsoleteNode}
   * check (K-OBSOLETE). Governance keeps the served pparams current ({@code GovernanceEnactor}); a
   * header's own major is only a signal and is never read here.
   */
  static java.util.function.LongSupplier enactedProtocolMajor(SnapshotNodeQueryState served) {
    return () -> Enact.protocolVersionOf(served.protocolParametersCbor()).major();
  }

  /**
   * HDR27-1: the served {@code maxBlockHeaderSize} (positional pparams index 4), for the
   * accept-side {@code HeaderSizeTooLarge} envelope check. Governance keeps the served pparams
   * current ({@code GovernanceEnactor}), so this follows enactments that change the bound.
   */
  static java.util.function.LongSupplier maxBlockHeaderSize(SnapshotNodeQueryState served) {
    return () ->
        SnapshotLoader.protocolParamsFromArray(served.protocolParametersCbor())
            .maxBlockHeaderSize();
  }

  /**
   * The protocol major an enacted pparams array carries, or {@code null} when it cannot be read —
   * the fork history then records no major for that epoch rather than a guess (L-A4r).
   */
  static Integer enactedMajorOrNull(byte[] pparamsArray) {
    try {
      return Math.toIntExact(Enact.protocolVersionOf(pparamsArray).major());
    } catch (RuntimeException unreadable) {
      return null;
    }
  }
}
