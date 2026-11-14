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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * The epoch-boundary enactment driver — increment 6 step 5 of the live-pparams milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}). Given the accumulated {@link GovState} (tabled
 * proposals + votes) and the epoch's stake/committee/threshold inputs, it assembles a {@link
 * RatifyLoop.Proposal} for each tabled action — projecting its votes per body ({@link GovVotes})
 * and computing the three accepted-ratios ({@link VoteTally}) — runs the {@link RatifyLoop} fold,
 * and returns the enacted pparams + the advanced enacted-action chain. This composes the whole
 * engine into a single "run RATIFY/ENACT for one epoch given its inputs" function.
 *
 * <p>Pure: every per-epoch input is supplied by the caller — the DRep stake distribution + expiry,
 * the SPO stake + each pool's default vote, the committee membership/quorum/status, and each
 * proposal's expiry epoch. Sourcing these from the chain + snapshot ({@code ConwayGovState} + stake
 * snapshots) and detecting the epoch boundary in the follow path is the remaining live wiring (step
 * 4 + the trigger). Proposals are processed in {@link GovState} insertion order (submission order),
 * which the {@code RatifyLoop} delaying-action gate consumes; the ledger's exact ratification
 * ordering is a refinement noted there.
 */
public final class GovernanceEnactment {

  private GovernanceEnactment() {}

  /** One active stake pool's input to the SPO tally: its id, active stake, and default vote. */
  public record SpoStake(Credential poolId, long stake, VoteTally.DefaultVote defaultVote) {}

  /**
   * One constitutional-committee member: its hot credential (absent if it has not authorized one)
   * and whether it currently counts (term not expired, not resigned).
   */
  public record CommitteeMember(Optional<Credential> hotCredential, boolean active) {}

  /**
   * The committee's membership + quorum + status for the epoch. {@code healthy} is the builder's
   * verdict against the {@code committeeMinSize} entering the boundary; RATIFY re-derives it from
   * {@code members} once an enacted {@code ParameterChange} moves that minimum (T18, {@link
   * RatifyLoop#committeeHealthy}).
   */
  public record CommitteeState(
      List<CommitteeMember> members, Ratio quorum, boolean elected, boolean healthy) {}

  /** The per-epoch tally inputs the engine needs, sourced from the snapshot + chain (step 4). */
  public record Inputs(
      DRepStakeDistribution dRepDistribution,
      Predicate<Credential> dRepExpired,
      List<SpoStake> spoStakes,
      long totalActiveStake,
      CommitteeState committee,
      ToLongFunction<GovActionId> expiresAfter,
      long treasury,
      DRepYesProof dRepYesProof) {

    /**
     * Without a {@link DRepYesProof}: every Yes counts, and {@code dRepExpired} alone decides who
     * is tallied — the shape every caller with an exact DRep electorate uses.
     */
    public Inputs(
        DRepStakeDistribution dRepDistribution,
        Predicate<Credential> dRepExpired,
        List<SpoStake> spoStakes,
        long totalActiveStake,
        CommitteeState committee,
        ToLongFunction<GovActionId> expiresAfter,
        long treasury) {
      this(
          dRepDistribution,
          dRepExpired,
          spoStakes,
          totalActiveStake,
          committee,
          expiresAfter,
          treasury,
          DRepYesProof.ALWAYS);
    }

    /**
     * L-RAT: there is deliberately <b>no</b> treasury-defaulting overload. One used to exist and
     * defaulted to {@code Long.MAX_VALUE}, which every production builder then picked up — making
     * {@code RatifyLoop.withdrawalCanWithdraw}'s {@code total <= treasury} vacuously true, so any
     * treasury withdrawal that cleared its voting thresholds was enacted regardless of the pot.
     * Callers that genuinely have no pot pass {@link #UNBOUNDED_TREASURY} and say why; callers that
     * cannot resolve one must pass {@code 0} and stall the withdrawal, which is the recoverable
     * direction.
     */
    public Inputs {}
  }

  /**
   * L-RATFRZ: whether a DRep's Yes on an action can be proven to come from a DRep that is not
   * expired at ratification ({@link VoteTally#dRepAcceptedRatio(DRepStakeDistribution, Map,
   * boolean, Predicate, Predicate)}). A caller whose electorate is exact uses {@link #ALWAYS}.
   */
  @FunctionalInterface
  public interface DRepYesProof {
    DRepYesProof ALWAYS = (dRep, action) -> true;

    boolean provablyActive(Credential dRep, GovActionId action);
  }

  /**
   * An explicit "no treasury bound" for the few callers that ratify nothing withdrawal-shaped (unit
   * fixtures and the parameter-change-only probes). Never use it on a path that can see a {@code
   * TreasuryWithdrawals} — see the {@link Inputs} note.
   */
  public static final long UNBOUNDED_TREASURY = Long.MAX_VALUE;

  /**
   * Ratify + enact the tabled proposals for one epoch boundary.
   *
   * @param govState the accumulated tabled proposals + votes
   * @param pparams the served Conway PParams positional array entering the boundary
   * @param enacted the per-purpose enacted-action chain entering the boundary
   * @param currentEpoch the epoch being entered
   * @param inputs the stake/committee/expiry inputs for this epoch
   * @return the {@link RatifyLoop.Outcome}: new pparams, advanced chain, enacted + expired ids
   */
  public static RatifyLoop.Outcome enactForEpoch(
      GovState govState, byte[] pparams, GovRelation enacted, long currentEpoch, Inputs inputs) {
    // CIP-1694 bootstrap phase (Conway protocol major 9): the DRep gate is waived, non-voting SPOs
    // abstain (rather than default-No), and the committee min-size gate is bypassed. Derived from
    // the served pparams' protocol version, it ends automatically once an enacted
    // HardForkInitiation
    // bumps the major to 10 (upstream hardforkConwayBootstrapPhase).
    boolean bootstrap = isBootstrap(pparams);
    // The committee is constant across every tabled action: resolve its active hot credentials
    // once per epoch instead of re-scanning the members inside every action's tally.
    List<Credential> activeCommittee = new ArrayList<>();
    for (CommitteeMember m : inputs.committee().members()) {
      if (m.active() && m.hotCredential().isPresent()) {
        activeCommittee.add(m.hotCredential().get());
      }
    }
    // The DRep/SPO electorates are constant across every tabled action: with more than one
    // action, pre-index them once per epoch instead of re-testing expiry and re-walking the pool
    // list inside every action's tally. (A lone action keeps the direct walk — no electorate to
    // amortise.)
    boolean useElectorates = govState.tabledProposals().size() > 1;
    boolean useDRepElectorate = useElectorates && inputs.dRepYesProof() == DRepYesProof.ALWAYS;
    VoteTally.DRepElectorate dRepElectorate =
        useDRepElectorate
            ? VoteTally.DRepElectorate.of(inputs.dRepDistribution(), inputs.dRepExpired())
            : null;
    VoteTally.SpoElectorate spoElectorate =
        useElectorates
            ? VoteTally.SpoElectorate.of(inputs.spoStakes(), inputs.totalActiveStake(), bootstrap)
            : null;
    List<RatifyLoop.Proposal> proposals = new ArrayList<>();
    for (Map.Entry<GovActionId, ProposalProcedure> e : govState.tabledProposals().entrySet()) {
      GovActionId id = e.getKey();
      GovAction action = e.getValue().action();
      GovVotes votes = GovVotes.project(govState.votesFor(id));
      boolean noConfidence = action instanceof GovAction.NoConfidence;
      boolean hardFork = action instanceof GovAction.HardForkInitiation;

      Ratio dRepRatio =
          dRepElectorate != null
              ? dRepElectorate.tally(votes.dRepVotes(), noConfidence).ratio()
              : VoteTally.dRepAcceptedRatio(
                  inputs.dRepDistribution(),
                  votes.dRepVotes(),
                  noConfidence,
                  inputs.dRepExpired(),
                  dRep -> inputs.dRepYesProof().provablyActive(dRep, id));
      Ratio spoRatio =
          useElectorates
              ? spoElectorate.tally(votes.poolVotes(), noConfidence, hardFork).ratio()
              : VoteTally.spoAcceptedRatio(
                  inputs.spoStakes(),
                  votes.poolVotes(),
                  inputs.totalActiveStake(),
                  hardFork,
                  noConfidence,
                  bootstrap); // non-voting SPOs abstain during the Conway bootstrap phase
      Ratio committeeRatio =
          VoteTally.committeeAcceptedRatio(activeCommittee, votes.committeeVotes());

      proposals.add(
          new RatifyLoop.Proposal(
              id,
              inputs.expiresAfter().applyAsLong(id),
              action,
              dRepRatio,
              spoRatio,
              committeeRatio));
    }

    // BEAN-AR2-22 — upstream reorders the RATIFY signal by action priority before running the
    // rule, in exactly this seam (cardano-ledger 9edd1c66,
    // Conway/Governance/DRepPulser.hs:370-374):
    //   runConwayRatify globals ratifyEnv ratifyState (RatifySignal ratifySig) =
    //     … applySTS @(RATIFY era) $ TRC (ratifyEnv, ratifyState, RatifySignal $ reorderActions
    // ratifySig)
    // with (Conway/Governance/Internal.hs:534-544)
    //   actionPriority NoConfidence{} = 0; UpdateCommittee{} = 1; NewConstitution{} = 2;
    //   HardForkInitiation{} = 3; ParameterChange{} = 4; TreasuryWithdrawals{} = 5; InfoAction{} =
    // 6
    //   reorderActions = SS.fromList . sortOn (actionPriority . gasAction) . toList
    // `sortOn` is STABLE, so ties keep tabling order — which is what the -24 remediation pinned.
    // This matters for the enacted SET, not just its order: a higher-priority DELAYING action
    // (NoConfidence/UpdateCommittee/NewConstitution/HardForkInitiation) enacted first sets
    // rsDelayed and defers everything after it to the next epoch. Ratifying in tabling order let
    // bean enact both a lower-priority action and a delaying one in the same boundary, serving
    // pparams the network never enacted.
    proposals.sort(Comparator.comparingInt(p -> actionPriority(p.action())));

    RatifyLoop.CommitteeStatus status =
        new RatifyLoop.CommitteeStatus(
            inputs.committee().quorum(),
            inputs.committee().elected(),
            inputs.committee().healthy(),
            activeCommitteeSize(inputs.committee()));
    // PERF-ALLOC-R4-03: decode the thresholds once per pparams array. RatifyLoop passes the exact
    // same byte[] reference to the dRep and pool callbacks back-to-back, and swaps in a new
    // reference only when a ParameterChange is enacted — so a reference-identity memoizer shares
    // one decode across each pair. Identical result: the decode is a pure function of the bytes.
    final byte[][] cachedPp = {null};
    final RatifyThresholds.VotingThresholdsView[] cachedThresholds = {null};
    java.util.function.Function<byte[], RatifyThresholds.VotingThresholdsView> thresholdsFor =
        pp -> {
          if (pp != cachedPp[0]) {
            cachedThresholds[0] = RatifyThresholds.decode(pp);
            cachedPp[0] = pp;
          }
          return cachedThresholds[0];
        };
    // Same reference-identity memoizer for the bootstrap flag: the decode is a pure function of
    // the bytes, and RatifyLoop passes the same array reference back-to-back, swapping it only
    // when a ParameterChange is enacted.
    final byte[][] cachedBootstrapPp = {null};
    final boolean[] cachedBootstrap = {false};
    java.util.function.Predicate<byte[]> bootstrapOf =
        pp -> {
          if (pp != cachedBootstrapPp[0]) {
            cachedBootstrap[0] = isBootstrap(pp);
            cachedBootstrapPp[0] = pp;
          }
          return cachedBootstrap[0];
        };
    return RatifyLoop.ratify(
        proposals,
        pparams,
        enacted,
        // BEAN-AR2-20260818-10: RATIFY runs against `reCurrentEpoch`, which is the epoch that just
        // COMPLETED — one behind the boundary being entered. The RatifyEnv comes from a pulser that
        // `setFreshDRepPulsingState eNo` creates at the boundary INTO eNo with `dpCurrentEpoch =
        // epochNo` (Conway/Rules/Epoch.hs:372, Governance.hs), and which is consumed one boundary
        // later, supplying `reCurrentEpoch = dpCurrentEpoch` (DRepPulser.hs:404).
        //
        // Feeding the entering epoch expired every tabled action one boundary early. Upstream's own
        // end-to-end test pins both directions: with govActionLifetime = 4, a proposal is STILL
        // present after `passNEpochs 5` and gone only after one more — its comment reads
        // `-- + 2 epochs to pass to get the desired effect` (Imp/EpochSpec.hs, "Proposals survive
        // multiple epochs without any activity"). Removal is at P + lifetime + 2.
        currentEpoch - 1,
        status,
        pp -> thresholdsFor.apply(pp).dRep(),
        pp -> thresholdsFor.apply(pp).pool(),
        bootstrapOf,
        inputs.treasury());
  }

  /**
   * T18: upstream {@code activeCommitteeSize} (cardano-ledger {@code a8202cd7f3}, {@code
   * Conway/Governance/Internal.hs:472-479}) — the members with a hot key that has not resigned and
   * a term that has not expired. The same predicate {@link #committeeVotes} tallies by; RATIFY
   * measures it against the {@code committeeMinSize} an enacted {@code ParameterChange} leaves.
   */
  private static long activeCommitteeSize(CommitteeState committee) {
    long active = 0;
    for (CommitteeMember m : committee.members()) {
      if (m.active() && m.hotCredential().isPresent()) {
        active++;
      }
    }
    return active;
  }

  /** Whether the served pparams is in the Conway bootstrap phase (protocol major 9). */
  private static boolean isBootstrap(byte[] pparams) {
    return Enact.protocolVersionOf(pparams).major() == 9;
  }

  /**
   * Upstream {@code actionPriority} (cardano-ledger 9edd1c66, {@code
   * Conway/Governance/Internal.hs:534-541}) — the RATIFY sort key. Public so a test can pin the
   * exact table.
   */
  public static int actionPriority(GovAction action) {
    return switch (action) {
      case GovAction.NoConfidence a -> 0;
      case GovAction.UpdateCommittee a -> 1;
      case GovAction.NewConstitution a -> 2;
      case GovAction.HardForkInitiation a -> 3;
      case GovAction.ParameterChange a -> 4;
      case GovAction.TreasuryWithdrawals a -> 5;
      case GovAction.InfoAction a -> 6;
    };
  }

  /**
   * Per-tabled-proposal RATIFY diagnostic — the accepted ratio each body computed, whether it
   * clears that body's threshold, and the prev-action-chain check, plus the overall accept.
   * Read-only (it does not enact); used to pin down <em>why</em> a proposal the chain ratified is
   * not ratified by bean (which gate — DRep / SPO / committee / prev-action — fails).
   *
   * <p>Every gate is judged against the state that <em>entered</em> the pass — the entering
   * pparams' thresholds, bootstrap phase and committee health ({@code CommitteeStatus#healthy}),
   * the entering prev-action chain — and each proposal on its own, in tabling order. The enforcing
   * {@link RatifyLoop} instead folds in priority order and re-derives all of these after each
   * enactment (upstream reads the evolving {@code ensCurPParams}, cardano-ledger {@code a8202cd7f3}
   * {@code Conway/Governance/Internal.hs:461-479}; T18 for the committee gate), and stops after a
   * delaying action. So under a same-pass enactment {@code accept} here can differ from the loop's
   * verdict (HC47); the loop's {@link RatifyLoop.Outcome} is authoritative.
   */
  public record ProposalDiagnostic(
      GovActionId id,
      String action,
      Ratio dRepRatio,
      Ratio spoRatio,
      Ratio committeeRatio,
      boolean dRepOk,
      boolean spoOk,
      boolean committeeOk,
      boolean prevExpected,
      boolean accept,
      int dRepVoteCount,
      long dRepYesCount,
      String paramKeys) {}

  /** The integer keys of a ParameterChange's protocol_param_update map (for the diagnostic). */
  private static String paramKeysOf(GovAction action) {
    if (!(action instanceof GovAction.ParameterChange pc)) {
      return "";
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(pc.protocolParamUpdate()));
      int n = (int) r.readMapHeader();
      List<Long> keys = new ArrayList<>(n);
      for (int i = 0; i < n; i++) {
        keys.add(r.readUInt());
        r.skipValue();
      }
      return keys.toString();
    } catch (RuntimeException e) {
      return "?";
    }
  }

  /** Compute a {@link ProposalDiagnostic} for every tabled proposal (see the record doc). */
  public static List<ProposalDiagnostic> explain(
      GovState govState, byte[] pparams, GovRelation enacted, Inputs inputs) {
    boolean bootstrap = isBootstrap(pparams);
    RatifyThresholds.VotingThresholdsView thresholds = RatifyThresholds.decode(pparams);
    RatifyThresholds.DRepVotingThresholds dvt = thresholds.dRep();
    RatifyThresholds.PoolVotingThresholds pvt = thresholds.pool();
    boolean elected = inputs.committee().elected();
    boolean healthy = inputs.committee().healthy();
    Ratio quorum = inputs.committee().quorum();
    // Mirror the enforcing path's branch: with more than one proposal the tallies run over the
    // once-per-epoch electorates; a lone proposal keeps the direct walk.
    boolean useElectorates = govState.tabledProposals().size() > 1;
    boolean useDRepElectorate = useElectorates && inputs.dRepYesProof() == DRepYesProof.ALWAYS;
    VoteTally.DRepElectorate dRepElectorate =
        useDRepElectorate
            ? VoteTally.DRepElectorate.of(inputs.dRepDistribution(), inputs.dRepExpired())
            : null;
    VoteTally.SpoElectorate spoElectorate =
        useElectorates
            ? VoteTally.SpoElectorate.of(inputs.spoStakes(), inputs.totalActiveStake(), bootstrap)
            : null;
    List<ProposalDiagnostic> out = new ArrayList<>();
    for (Map.Entry<GovActionId, ProposalProcedure> e : govState.tabledProposals().entrySet()) {
      GovActionId id = e.getKey();
      GovAction action = e.getValue().action();
      GovVotes votes = GovVotes.project(govState.votesFor(id));
      boolean noConfidence = action instanceof GovAction.NoConfidence;
      boolean hardFork = action instanceof GovAction.HardForkInitiation;
      Ratio dRepRatio =
          dRepElectorate != null
              ? dRepElectorate.tally(votes.dRepVotes(), noConfidence).ratio()
              : VoteTally.dRepAcceptedRatio(
                  inputs.dRepDistribution(),
                  votes.dRepVotes(),
                  noConfidence,
                  inputs.dRepExpired(),
                  dRep -> inputs.dRepYesProof().provablyActive(dRep, id));
      Ratio spoRatio =
          useElectorates
              ? spoElectorate.tally(votes.poolVotes(), noConfidence, hardFork).ratio()
              : VoteTally.spoAcceptedRatio(
                  inputs.spoStakes(),
                  votes.poolVotes(),
                  inputs.totalActiveStake(),
                  hardFork,
                  noConfidence,
                  bootstrap);
      Ratio committeeRatio =
          VoteTally.committeeAcceptedRatio(
              committeeVotes(inputs.committee(), votes.committeeVotes()));
      boolean dRepOk =
          RatifyThresholds.accepts(
              RatifyThresholds.dRepThreshold(action, dvt, elected, bootstrap), dRepRatio);
      boolean spoOk =
          RatifyThresholds.accepts(RatifyThresholds.spoThreshold(action, pvt, elected), spoRatio);
      boolean committeeOk =
          RatifyThresholds.accepts(
              RatifyThresholds.committeeThreshold(action, quorum, elected, healthy, bootstrap),
              committeeRatio);
      boolean prevExpected = RatifyRules.prevActionAsExpected(action, enacted);
      long dRepYes = votes.dRepVotes().values().stream().filter(v -> v == Vote.YES).count();
      out.add(
          new ProposalDiagnostic(
              id,
              action.getClass().getSimpleName(),
              dRepRatio,
              spoRatio,
              committeeRatio,
              dRepOk,
              spoOk,
              committeeOk,
              prevExpected,
              prevExpected && dRepOk && spoOk && committeeOk,
              votes.dRepVotes().size(),
              dRepYes,
              paramKeysOf(action)));
    }
    return out;
  }

  /**
   * Build the committee tally entries: a counting member's vote is by its hot credential. Public so
   * a downstream governance query surface can reuse the exact same committee-vote join for the
   * served accepted ratio (task #77) rather than re-deriving it — the input to {@link
   * VoteTally#committeeAcceptedRatio}.
   */
  public static List<VoteTally.CommitteeVote> committeeVotes(
      CommitteeState committee, Map<Credential, Vote> committeeVotes) {
    List<VoteTally.CommitteeVote> out = new ArrayList<>(committee.members().size());
    for (CommitteeMember m : committee.members()) {
      boolean counts = m.active() && m.hotCredential().isPresent();
      Vote vote = counts ? committeeVotes.get(m.hotCredential().get()) : null;
      out.add(new VoteTally.CommitteeVote(counts, vote));
    }
    return out;
  }
}
