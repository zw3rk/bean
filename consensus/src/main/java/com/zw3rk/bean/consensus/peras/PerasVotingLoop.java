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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.consensus.peras.PerasMetrics.SkipReason;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The producer-side Peras voter (Wave P5): for one round, decide deterministically whether this
 * pool votes, sign exactly one vote, make it durable in {@link PerasOwnVoteWal} <em>before</em>
 * it becomes visible, and only then insert it into {@link PerasVoteStore} (which is where the
 * ObjectDiffusion outbound ticket announcement picks it up).
 *
 * <p>Strict durability order (the crash-safety contract): WAL lookup for {@code (roundNo,
 * poolId)} -> signing ({@link PerasBls} vote signature under {@code "VOTE:PERAS/LEDGER:V0"},
 * plus the 48-byte BLS VRF under {@code "VRF:PERAS/LEDGER:V0"} for a non-persistent seat) ->
 * WAL append ({@code force(true)} + parent-dir fsync inside the WAL) -> vote-store insert.
 * A crash between the WAL append and the store insert loses nothing: on restart
 * {@link #restoreActiveVotes(PerasRoundNo)} re-inserts the WAL's active-round votes, and the
 * next {@link #evaluate(Input)} for that round finds the identical WAL vote and re-ensures it
 * in the store instead of signing a second one. A conflicting WAL vote for the same round is
 * refused outright ({@link VotingOutcome.EquivocationRefused}) — this pool never signs or
 * diffuses two different votes in one round, ever.
 *
 * <p>Lock discipline (CON4-3): the epoch context is resolved through {@link
 * PerasEpochContextResolver} without holding any store lock, and no store monitor is held while
 * user/caller code runs. The one-round trigger is synchronous and single-threaded by caller
 * contract (the forge/round ticker drives it); concurrent {@code evaluate} calls for the same
 * round are additionally fenced by the WAL's own synchronized record path.
 *
 * <p>Zero key leakage: the secret key is only ever handed to {@link PerasBls} signing calls;
 * outcomes and metrics never carry it (see {@link PerasVoterCredentials#toString()}).
 */
public final class PerasVotingLoop {

  /** Why a round ended without a (new) vote from this pool. */
  public sealed interface VotingOutcome {
    boolean voted();

    /** The vote cast/restored this round, when {@link #voted()}. */
    default Optional<PerasVote> castVote() {
      return Optional.empty();
    }

    /** A vote was signed (or restored from the WAL) and is now in the vote store. */
    record Voted(PerasVote vote, boolean restoredFromWal, PerasVoteStore.Admission admission)
        implements VotingOutcome {
      public Voted {
        Objects.requireNonNull(vote, "vote");
        Objects.requireNonNull(admission, "admission");
      }

      @Override
      public boolean voted() {
        return true;
      }

      @Override
      public Optional<PerasVote> castVote() {
        return Optional.of(vote);
      }
    }

    /** This pool did not vote this round; {@code reason} is the machine-stable skip reason. */
    record Skipped(SkipReason reason, String detail) implements VotingOutcome {
      public Skipped {
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(detail, "detail");
      }

      @Override
      public boolean voted() {
        return false;
      }
    }

    /**
     * The WAL already holds a different own vote for this round: signing/diffusing the
     * attempted candidate would equivocate, so nothing was signed and nothing was diffused.
     */
    record EquivocationRefused(PerasVote existingVote, PerasBoostedBlock attemptedBlock)
        implements VotingOutcome {
      public EquivocationRefused {
        Objects.requireNonNull(existingVote, "existingVote");
        Objects.requireNonNull(attemptedBlock, "attemptedBlock");
      }

      @Override
      public boolean voted() {
        return false;
      }
    }
  }

  /**
   * One round's trigger inputs, derived by the caller from its chain tip/store state: the
   * candidate block (the preferred-chain block at the {@link PerasVotingRules} horizon), the
   * latest on-chain cert round, and the VR-1A/VR-1B provenance of the latest cert seen
   * (arrival slot, its round-start slot, and whether the candidate extends its boosted block).
   * With no cert seen yet the provenance fields are ignored (Origin-seen path).
   */
  public record Input(
      PerasRoundNo currRoundNo,
      PerasBoostedBlock candidateBlock,
      Optional<PerasRoundNo> latestCertOnChainRound,
      long latestCertArrivalSlot,
      long latestCertRoundStartSlot,
      boolean candidateBlockExtendsLatestCert) {

    public Input {
      Objects.requireNonNull(currRoundNo, "currRoundNo");
      Objects.requireNonNull(candidateBlock, "candidateBlock");
      Objects.requireNonNull(latestCertOnChainRound, "latestCertOnChainRound");
    }

    /** The simple trigger: Origin provenance assumed, candidate extends vacuously. */
    public static Input of(
        PerasRoundNo currRoundNo,
        PerasBoostedBlock candidateBlock,
        Optional<PerasRoundNo> latestCertOnChainRound) {
      return new Input(currRoundNo, candidateBlock, latestCertOnChainRound, 0L, 0L, true);
    }
  }

  private final PerasVoterCredentials credentials;
  private final PerasParams params;
  private final PerasBootstrapPolicy bootstrapPolicy;
  private final PerasEpochContextResolver resolver;
  private final PerasCertStore certStore;
  private final PerasVoteStore voteStore;
  private final PerasOwnVoteWal ownVoteWal;
  private final PerasMetrics metrics;

  public PerasVotingLoop(
      PerasVoterCredentials credentials,
      PerasParams params,
      PerasBootstrapPolicy bootstrapPolicy,
      PerasEpochContextResolver resolver,
      PerasCertStore certStore,
      PerasVoteStore voteStore,
      PerasOwnVoteWal ownVoteWal,
      PerasMetrics metrics) {
    this.credentials = Objects.requireNonNull(credentials, "credentials");
    this.params = Objects.requireNonNull(params, "params");
    this.bootstrapPolicy = Objects.requireNonNull(bootstrapPolicy, "bootstrapPolicy");
    this.resolver = Objects.requireNonNull(resolver, "resolver");
    this.certStore = Objects.requireNonNull(certStore, "certStore");
    this.voteStore = Objects.requireNonNull(voteStore, "voteStore");
    this.ownVoteWal = Objects.requireNonNull(ownVoteWal, "ownVoteWal");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
  }

  /** The credentials this loop votes with (secret key stays redacted in its rendering). */
  public PerasVoterCredentials credentials() {
    return credentials;
  }

  /**
   * Evaluate one round and, when every gate passes, cast this pool's vote durably.
   *
   * @throws IOException when the WAL append/fsync fails (the vote is then NOT in the store and
   *     must not be assumed cast; the caller retries the round after reopening the WAL)
   */
  public VotingOutcome evaluate(Input input) throws IOException {
    Objects.requireNonNull(input, "input");
    PerasRoundNo roundNo = input.currRoundNo();
    metrics.setCurrentRound(roundNo);

    // 1. Epoch context (lock-safe: resolver resolved with no store lock held; CON4-3).
    PerasEpochContextResolver.BoundedContext context;
    var resolved = resolver.resolve(roundNo);
    if (resolved instanceof PerasEpochContextResolver.ResolveResult.Found found
        && found.context().contains(roundNo)) {
      context = found.context();
    } else {
      return skipped(SkipReason.NO_EPOCH_CONTEXT, "no epoch context for round " + roundNo.unsignedValue());
    }
    PerasCommittee committee = context.committee();

    // 2. Committee seat by pool id (persistent membership or a non-persistent candidate seat).
    Optional<PerasCommittee.Seat> seatOpt = committee.seatByPoolId(credentials.poolId());
    if (seatOpt.isEmpty()) {
      return skipped(
          SkipReason.NOT_COMMITTEE_MEMBER,
          "pool " + credentials.poolIdHex() + " holds no committee seat this epoch");
    }
    PerasCommittee.Seat seat = seatOpt.get();

    // 3. Anti-equivocation WAL check BEFORE any signing.
    Optional<PerasOwnVoteWal.StoredOwnVote> existing;
    try {
      existing = ownVoteWal.ownVote(roundNo, credentials.poolId());
    } catch (IllegalStateException walClosed) {
      return skipped(SkipReason.WAL_CLOSED, walClosed.getMessage());
    }
    if (existing.isPresent()) {
      PerasVote existingVote = existing.get().vote();
      if (existingVote.boostedBlock().equals(input.candidateBlock())) {
        // Identical own vote already durable: idempotently re-ensure it is in the store
        // (crash-between-fsync-and-diffuse recovery) without signing anything new.
        voteStore.advanceCurrentRound(roundNo);
        PerasVoteStore.AdmitOutcome outcome = voteStore.admitOutcome(existingVote);
        if (outcome.admission() == PerasVoteStore.Admission.ADMITTED) {
          metrics.voteAdmitted();
        }
        metrics.voteCast();
        return new VotingOutcome.Voted(existingVote, true, outcome.admission());
      }
      metrics.equivocationGuardTriggered();
      return new VotingOutcome.EquivocationRefused(existingVote, input.candidateBlock());
    }

    // 4. Voting rules VR-1A/1B/2A/2B against tip, cert store and on-chain round.
    Optional<PerasVotingRules.LatestCertSeen> latestSeen =
        certStore.latestCertSeen().map(
            stored ->
                new PerasVotingRules.LatestCertSeen(
                    stored.cert(),
                    input.latestCertArrivalSlot(),
                    input.latestCertRoundStartSlot(),
                    input.candidateBlockExtendsLatestCert()));
    var view =
        new PerasVotingRules.View(
            params, roundNo, latestSeen, input.latestCertOnChainRound(), input.candidateBlock());
    var decision = PerasVotingRules.isPerasVotingAllowed(view, bootstrapPolicy);
    if (decision instanceof PerasVotingRules.VotingDecision.DoNotVote doNot) {
      return skipped(SkipReason.VOTING_RULES_DENIED, doNot.reason());
    }

    // 5. Eligibility + signing. forgeVoteIfEligible signs the vote (and, for a non-persistent
    // seat, evaluates the BLS VRF and applies local sortition); a key that does not match the
    // seat is a wiring/configuration error surfaced as a skip, never a crash, never a leak.
    Optional<PerasVote> forged;
    try {
      forged =
          PerasVoteVerifier.forgeVoteIfEligible(
              committee,
              seat.index(),
              credentials.blsSecretKey(),
              roundNo,
              input.candidateBlock());
    } catch (IllegalArgumentException keyMismatch) {
      return skipped(SkipReason.KEY_MISMATCH, keyMismatch.getMessage());
    }
    if (forged.isEmpty()) {
      return skipped(
          SkipReason.NOT_ELIGIBLE_VRF,
          "non-persistent seat " + seat.index() + " won no local-sortition seat this round");
    }
    PerasVote vote = forged.get();

    // 6. Durable BEFORE visible: WAL append (force(true) + dir fsync inside), then store insert
    // (the ObjectDiffusion outbound ticket announcement originates from the store insert).
    try {
      ownVoteWal.recordOwnVote(credentials.poolId(), vote);
    } catch (PerasOwnVoteWal.EquivocationPreventedException equivocation) {
      // Lost a same-round race against an already-recorded WAL vote (defensive: step 3 saw
      // none, so this can only be a concurrent caller). Refuse exactly like step 3.
      metrics.equivocationGuardTriggered();
      Optional<PerasOwnVoteWal.StoredOwnVote> raced =
          ownVoteWal.ownVote(roundNo, credentials.poolId());
      PerasVote existingVote = raced.map(PerasOwnVoteWal.StoredOwnVote::vote).orElse(vote);
      return new VotingOutcome.EquivocationRefused(existingVote, input.candidateBlock());
    }
    voteStore.advanceCurrentRound(roundNo);
    PerasVoteStore.AdmitOutcome outcome = voteStore.admitOutcome(vote);
    if (outcome.admission() == PerasVoteStore.Admission.ADMITTED) {
      metrics.voteAdmitted();
    }
    metrics.voteCast();
    return new VotingOutcome.Voted(vote, false, outcome.admission());
  }

  /**
   * Re-insert every WAL-retained own vote at rounds {@code >= minRound} into the vote store
   * (boot restoration after a crash between WAL fsync and diffusion). Idempotent: votes the
   * store already holds are duplicates and stay counted once. Votes the store refuses (round
   * aged out of its admission window, or a peer vote for this seat arrived first and the store
   * keeps that first vote) are skipped, never double-counted.
   *
   * @return how many WAL votes are now present in the store (newly admitted + already present)
   */
  public int restoreActiveVotes(PerasRoundNo minRound) {
    Objects.requireNonNull(minRound, "minRound");
    List<PerasOwnVoteWal.StoredOwnVote> active;
    try {
      active = ownVoteWal.activeOwnVotes(minRound);
    } catch (IllegalStateException walClosed) {
      return 0;
    }
    int present = 0;
    for (PerasOwnVoteWal.StoredOwnVote stored : active) {
      voteStore.advanceCurrentRound(stored.roundNo());
      PerasVoteStore.Admission admission = voteStore.admit(stored.vote());
      if (admission == PerasVoteStore.Admission.ADMITTED) {
        metrics.voteAdmitted();
        present++;
      } else if (admission == PerasVoteStore.Admission.DUPLICATE_IDENTICAL) {
        present++;
      }
    }
    return present;
  }

  private VotingOutcome.Skipped skipped(SkipReason reason, String detail) {
    metrics.votingSkipped(reason);
    return new VotingOutcome.Skipped(reason, detail);
  }
}
