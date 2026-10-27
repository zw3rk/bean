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

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * The state-dependent GOV rules of NDC-3 and NDC-4 as pure functions of the transaction and the
 * state they judge against: vote expiry, prev-action chaining and pool-voter existence. {@link
 * LedgerValidator} owns the wiring (where each binds, how a refusal is counted); this class owns
 * the verdicts, so each is testable without a validator.
 *
 * <p>Every function is <b>fail-open on input it does not have</b>: a missing governance state,
 * epoch, root, expiry or certificate state is {@link Verdict#UNJUDGED}, never a refusal and never a
 * guess. The only fail-closed posture is the caller's own ({@code certStateRequired}).
 */
final class GovTxRules {

  private GovTxRules() {}

  /**
   * What a rule decided. {@code judged}: a comparison was made, so the rule has an observation to
   * count. {@code refusal}: the transaction fails the rule; null when it passes or was not judged.
   */
  record Verdict(boolean judged, ValidationException refusal) {

    /** The rule had no input to compare: it neither passes nor refuses. */
    static final Verdict UNJUDGED = new Verdict(false, null);

    /** A comparison was made and the transaction passes. */
    static final Verdict PASSED = new Verdict(true, null);

    static Verdict refused(ValidationException refusal) {
      return new Verdict(true, refusal);
    }
  }

  // ---- VotingOnExpiredGovAction ------------------------------------------------------------

  /**
   * {@code VotingOnExpiredGovAction} (GOV Sum 9): a vote cast in an epoch after the action's {@code
   * gasExpiresAfter}. See {@link GovStateChecks#votesOnExpiredActions}. An action the transaction
   * itself tables is never expired (its expiry is the current epoch plus the lifetime); an action
   * without recorded {@link GovState.ProposalMeta} is not judged.
   */
  static Verdict votesNotExpired(Transaction tx, GovState gov, OptionalLong epoch) {
    if (tx.governance().votes().isEmpty() || gov == null || epoch.isEmpty()) {
      return Verdict.UNJUDGED;
    }
    Map<GovActionId, ProposalProcedure> tabled = gov.tabledProposals();
    long currentEpoch = epoch.getAsLong();
    byte[] txId = tx.txId();
    List<GovStateChecks.ExpiredVote> expired = new ArrayList<>();
    boolean judged = false;
    for (Map.Entry<Voter, Map<GovActionId, Governance.Vote>> e :
        tx.governance().votes().entrySet()) {
      for (GovActionId id : e.getValue().keySet()) {
        if (Arrays.equals(id.txId(), txId) || !tabled.containsKey(id)) {
          continue;
        }
        Optional<GovState.ProposalMeta> meta = gov.proposalMeta(id);
        if (meta.isEmpty()) {
          continue;
        }
        judged = true;
        if (currentEpoch > meta.get().expiresAfter()) {
          expired.add(new GovStateChecks.ExpiredVote(e.getKey(), id));
        }
      }
    }
    if (!judged) {
      return Verdict.UNJUDGED;
    }
    if (expired.isEmpty()) {
      return Verdict.PASSED;
    }
    // Upstream lists the votes in the order of its Map Voter (Map GovActionId ..): ascending.
    expired.sort(
        (a, b) -> {
          int voters = compareVoters(a.voter(), b.voter());
          return voters != 0 ? voters : compareActionIds(a.action(), b.action());
        });
    List<ConwayApplyTxErr.VoterVote> votes = new ArrayList<>();
    for (GovStateChecks.ExpiredVote vote : expired) {
      votes.add(
          new ConwayApplyTxErr.VoterVote(
              wireVoter(vote.voter()),
              new Transaction.Input(vote.action().txId(), vote.action().index())));
    }
    return Verdict.refused(
        new ValidationException(
            expired.size()
                + " vote(s) on an expired governance action (VotingOnExpiredGovAction) in tx "
                + LedgerValidator.id(tx),
            new ConwayApplyTxErr.VotingOnExpiredActions(votes)));
  }

  // ---- InvalidPrevGovActionId --------------------------------------------------------------

  /**
   * {@code InvalidPrevGovActionId} (GOV Sum 8) for the proposal at {@code index} of {@code tx}: its
   * parent is neither its lineage's enacted root nor an action of that lineage already tabled (or
   * proposed earlier in the transaction). See {@link GovStateChecks#invalidPrevActions}. Not judged
   * without a governance state, for a proposal that does not chain, or when neither the roots nor
   * the parent are known.
   *
   * <p>Two halves are not judged either. A parent that is neither the root nor tabled nor proposed
   * earlier in the transaction is a verdict on the completeness of the tabled set, so it is judged
   * only when {@code govStateRequired} says that set is authoritative (as {@code
   * LedgerValidator#requireDisallowedVoters} does for an action it cannot resolve); a parent tabled
   * under another lineage, and a missing parent where a root exists, hold whatever is tabled. And a
   * proposal behind an earlier proposal of the same transaction that already fails was never
   * reached: upstream's fold stops at the first failure, so nothing is said of it.
   *
   * <p>The refusal carries the proposal's anchor when the decoder kept it; a hand-built proposal
   * has none, and is refused with the text reason only (never with invented anchor bytes).
   */
  /**
   * PERF-DS-R5-01: the cursor a caller threads through one transaction's {@link #prevActionChains}
   * calls so proposals {@code 0..index} are judged at most once. Judging each prefix from scratch
   * is quadratic in the proposal count; the cursor advances through the proposals once and caches
   * the first {@code InvalidPrev} failure across the transaction (a later proposal is then
   * unreached, exactly as the fold stopping early judges it).
   *
   * <p>NDC-11: in {@code continuePastFailure} mode the cursor instead judges every proposal against
   * the prospective graph without the proposals that already failed (an invalid proposal is not
   * added, per Gov.hs:564 {@code proposals <$ failBecause}), so a proposal behind an earlier
   * failure is still judged rather than short-circuiting to {@code UNJUDGED}. The caller marks each
   * failed proposal with {@link #markFailed}.
   */
  static final class PrevActionCursor {
    private int judgedThrough = -1;
    private GovStateChecks.InvalidPrev firstFailure;
    private final boolean continuePastFailure;
    private final Set<Integer> failedProposals = new HashSet<>();

    PrevActionCursor() {
      this(false);
    }

    PrevActionCursor(boolean continuePastFailure) {
      this.continuePastFailure = continuePastFailure;
    }

    /** Record that the proposal at {@code index} failed an enforced check. */
    void markFailed(int index) {
      failedProposals.add(index);
    }

    /** Whether the proposal at {@code index} already failed (excluded from the graph). */
    boolean failed(int index) {
      return failedProposals.contains(index);
    }

    /** The failed proposal indexes, for failed-aware graph resolution. */
    Set<Integer> failedIndexes() {
      return Set.copyOf(failedProposals);
    }
  }

  static Verdict prevActionChains(
      Transaction tx,
      int index,
      GovState gov,
      LedgerValidator.EnactedGovView enacted,
      boolean govStateRequired) {
    return prevActionChains(tx, index, gov, enacted, govStateRequired, new PrevActionCursor());
  }

  static Verdict prevActionChains(
      Transaction tx,
      int index,
      GovState gov,
      LedgerValidator.EnactedGovView enacted,
      boolean govStateRequired,
      PrevActionCursor prevCursor) {
    if (gov == null) {
      return Verdict.UNJUDGED;
    }
    List<ProposalProcedure> proposals = tx.governanceProposals();
    ProposalProcedure proposal = proposals.get(index);
    Optional<RatifyRules.Purpose> purpose = RatifyRules.purposeOf(proposal.action());
    if (purpose.isEmpty()) {
      return Verdict.UNJUDGED; // TreasuryWithdrawals and InfoAction have no parent
    }
    Optional<GovStateChecks.PrevRoots> roots =
        enacted == null ? Optional.empty() : Optional.of(enacted.roots());
    java.util.function.Function<GovActionId, GovAction> tabled =
        id -> gov.proposal(id).map(ProposalProcedure::action).orElse(null);
    Optional<GovActionId> prev = proposal.action().prevActionId();
    GovStateChecks.InvalidPrev bad;
    boolean parentKnown;
    if (prevCursor.continuePastFailure) {
      // NDC-11: every proposal is judged against the prospective graph without the proposals
      // that already failed — an invalid proposal is not added (Gov.hs:564) — instead of
      // short-circuiting to UNJUDGED behind the first failure.
      parentKnown =
          prev.isPresent()
              && (tabled.apply(prev.get()) != null
                  || earlierOwnProposal(tx, index, prev.get(), prevCursor) != null);
      if (roots.isEmpty() && !parentKnown) {
        return Verdict.UNJUDGED; // a parent not tabled could be the root, which is not known
      }
      bad =
          GovStateChecks.checkOnePrevAction(
              proposals, index, roots, tabled, tx.txId(), prevCursor.failedIndexes());
    } else {
      parentKnown =
          prev.isPresent()
              && (tabled.apply(prev.get()) != null
                  || earlierOwnProposal(tx, index, prev.get()) != null);
      if (roots.isEmpty() && !parentKnown) {
        return Verdict.UNJUDGED; // a parent not tabled could be the root, which is not known
      }
      // Advance the cursor through 0..index at most once per transaction (instead of refolding
      // every 0..index prefix): identical verdicts, since the fold stops at the first failure. A
      // cached earlier failure is kept — later proposals were never reached, so they must not
      // overwrite it (nor be judged against it: an earlier proposal that failed is not a valid
      // parent).
      if (prevCursor.firstFailure == null) {
        for (int j = prevCursor.judgedThrough + 1; j <= index; j++) {
          GovStateChecks.InvalidPrev innerBad =
              GovStateChecks.checkOnePrevAction(proposals, j, roots, tabled, tx.txId());
          prevCursor.judgedThrough = j;
          if (innerBad != null) {
            prevCursor.firstFailure = innerBad;
            break;
          }
        }
      }
      if (prevCursor.firstFailure == null) {
        return Verdict.PASSED;
      }
      if (prevCursor.firstFailure.index() != index) {
        return Verdict
            .UNJUDGED; // the fold stopped at an earlier proposal; this one was not reached
      }
      bad = prevCursor.firstFailure;
    }
    if (bad == null) {
      return Verdict.PASSED;
    }
    if (prev.isPresent() && !parentKnown && !govStateRequired) {
      return Verdict.UNJUDGED; // "not tabled" is only a verdict on an authoritative tabled set
    }
    String text = bad.detail() + " (InvalidPrevGovActionId) in tx " + LedgerValidator.id(tx);
    return Verdict.refused(
        proposal.anchor().isEmpty()
            ? new ValidationException(text)
            : new ValidationException(
                text,
                new ConwayApplyTxErr.InvalidPrevGovActionId(
                    wireActionTag(proposal.action()),
                    proposal.anchor().get().url(),
                    proposal.anchor().get().hash())));
  }

  private static GovAction earlierOwnProposal(Transaction tx, int index, GovActionId id) {
    return earlierOwnProposal(tx, index, id, null);
  }

  /**
   * NDC-11: the same-transaction parent of {@code id}, or null. A proposal the cursor already
   * marked failed is not in the prospective graph (Gov.hs:564 {@code proposals <$ failBecause}).
   */
  private static GovAction earlierOwnProposal(
      Transaction tx, int index, GovActionId id, PrevActionCursor cursor) {
    if (!Arrays.equals(id.txId(), tx.txId()) || id.index() < 0 || id.index() >= index) {
      return null;
    }
    if (cursor != null && cursor.failed(id.index())) {
      return null;
    }
    return tx.governanceProposals().get(id.index()).action();
  }

  // ---- VotersDoNotExist (stake pools) ------------------------------------------------------

  /**
   * The pool voters of {@code tx} that are not registered, in upstream's order: {@code
   * knownStakePools = psStakePools certPState} (cardano-ledger {@code a8202cd7f3} {@code
   * Rules/Gov.hs:473}, {@code internVoter} {@code :593-600}, {@code failOnNonEmpty unknownVoters}
   * {@code :604}; {@code cardano-ledger-conway-1.22.1.0}: {@code :484}, {@code :605-612}, {@code
   * :616}).
   *
   * <p>GOV reads the certificate state CERTS left, so a pool the transaction registers votes in it;
   * a retirement removes nothing (it takes effect at the epoch boundary), so a pool the transaction
   * retires still votes. {@code certState} is the state <em>before</em> the transaction: CERTS only
   * adds pools, and the transaction's own registrations are read from its certificates. A voter
   * hash that is no 28-byte key hash names no pool.
   */
  static List<ConwayApplyTxErr.Voter> unknownPoolVoters(Transaction tx, CertState certState) {
    List<Voter> unknown = new ArrayList<>();
    Set<String> registeredHere = null;
    for (Voter voter : tx.governance().votes().keySet()) {
      if (voter.role() != Governance.Role.POOL_KEY) {
        continue;
      }
      String pool = HexFormat.of().formatHex(voter.hash());
      if (voter.hash().length == 28 && certState.isPoolRegistered(pool)) {
        continue;
      }
      if (registeredHere == null) {
        registeredHere = new java.util.HashSet<>();
        for (Cert cert : tx.certificates().certs()) {
          if (cert instanceof Cert.PoolRegister registration) {
            registeredHere.add(HexFormat.of().formatHex(registration.poolId()));
          }
        }
      }
      if (!registeredHere.contains(pool)) {
        unknown.add(voter);
      }
    }
    unknown.sort(GovTxRules::compareVoters);
    List<ConwayApplyTxErr.Voter> out = new ArrayList<>();
    for (Voter voter : unknown) {
      out.add(wireVoter(voter));
    }
    return out;
  }

  // ---- shared encodings and orders ----------------------------------------------------------

  static ConwayApplyTxErr.Voter wireVoter(Voter voter) {
    // The Governance.Role ordinal is exactly the wire Voter tag (0 CC key .. 4 pool).
    return new ConwayApplyTxErr.Voter(voter.role().ordinal(), voter.hash());
  }

  /**
   * The wire tag of a governance action's kind: 0 ParameterChange, 1 HardForkInitiation, 2
   * TreasuryWithdrawals, 3 NoConfidence, 4 UpdateCommittee, 5 NewConstitution, 6 InfoAction.
   */
  static int wireActionTag(GovAction action) {
    return switch (action) {
      case GovAction.ParameterChange ignored -> 0;
      case GovAction.HardForkInitiation ignored -> 1;
      case GovAction.TreasuryWithdrawals ignored -> 2;
      case GovAction.NoConfidence ignored -> 3;
      case GovAction.UpdateCommittee ignored -> 4;
      case GovAction.NewConstitution ignored -> 5;
      case GovAction.InfoAction ignored -> 6;
    };
  }

  /**
   * Upstream's derived {@code Ord Voter}: committee voters, then DReps, then stake pools; within a
   * role a script credential before a key hash, then the hash bytes.
   */
  static int compareVoters(Voter a, Voter b) {
    int group = Integer.compare(group(a.role()), group(b.role()));
    if (group != 0) {
      return group;
    }
    boolean scriptA = isScript(a.role());
    boolean scriptB = isScript(b.role());
    if (scriptA != scriptB) {
      return scriptA ? -1 : 1;
    }
    return Arrays.compareUnsigned(a.hash(), b.hash());
  }

  private static int group(Governance.Role role) {
    return switch (role) {
      case CC_HOT_KEY, CC_HOT_SCRIPT -> 0;
      case DREP_KEY, DREP_SCRIPT -> 1;
      case POOL_KEY -> 2;
    };
  }

  private static boolean isScript(Governance.Role role) {
    return role == Governance.Role.CC_HOT_SCRIPT || role == Governance.Role.DREP_SCRIPT;
  }

  /** Upstream's {@code Ord GovActionId}: the transaction id bytes, then the index. */
  private static int compareActionIds(GovActionId a, GovActionId b) {
    int tx = Arrays.compareUnsigned(a.txId(), b.txId());
    return tx != 0 ? tx : Integer.compare(a.index(), b.index());
  }
}
