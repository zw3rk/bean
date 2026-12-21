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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * In-memory store of validated peer Peras votes, indexed by round and by {@code (round, seat)},
 * hardened against the upstream {@code tweag#218} future-slot GC-pinning OOM:
 *
 * <ol>
 *   <li><b>Admission rejects the future.</b> A non-Origin vote whose boosted slot is after its
 *       round start ({@code boostedBlock.slot > BoundedContext.roundStartSlot(roundNo)}, the same
 *       check {@link PerasVoteVerifier} applies) is refused, as is any round outside {@code
 *       [minAdmissibleRound, currentRound + 1]} — a peer can therefore never pin a vote at a slot
 *       ({@code Long.MAX_VALUE} included) that immTip-based GC would wait forever to reach.</li>
 *   <li><b>GC is by round age AND immTip.</b> {@link #gc(PerasRoundNo, long)} drops rounds older
 *       than {@code currentRound - retainedRounds} regardless of immTip progress, plus points
 *       strictly below {@code immTipSlot}.</li>
 *   <li><b>Hard caps.</b> Per-round and total vote caps refuse excess admissions instead of
 *       growing without bound under a peer flood.</li>
 * </ol>
 *
 * <p>Cryptographic validation is the caller's job before admission (Wave P4 pipeline); this store
 * owns the pre-crypto admission bounds, dedup, and equivocation bookkeeping. An equivocating peer
 * (same {@code (round, seat)}, different vote) is recorded in {@link #equivocations()} and the
 * later vote is refused from quorum — never an exception, never a crash.
 */
public final class PerasVoteStore {

  /** Resolves the bounded epoch context for a round (empty = unknown/out-of-window, drop/defer). */
  @FunctionalInterface
  public interface ContextResolver {
    Optional<PerasEpochContextResolver.BoundedContext> resolve(PerasRoundNo roundNo);
  }

  /** Recorded peer equivocation: two different votes from one {@code (round, seat)}. */
  public record Equivocation(PerasRoundNo roundNo, int seatIndex, PerasVote first, PerasVote conflicting) {}

  /** Typed admission outcome; peer floods are values, not exceptions. */
  public enum Admission {
    ADMITTED,
    DUPLICATE_IDENTICAL,
    /** Same (round, seat), different vote: recorded, refused from quorum, no crash. */
    EQUIVOCATION_RECORDED,
    REJECTED_FUTURE_SLOT,
    REJECTED_ROUND_OUT_OF_WINDOW,
    REJECTED_NO_CONTEXT,
    REJECTED_PER_ROUND_CAP,
    REJECTED_TOTAL_CAP
  }

  private record SeatKey(PerasRoundNo roundNo, int seatIndex) {}

  private final ContextResolver contextResolver;
  private final long retainedRounds;
  private final int maxVotesPerRound;
  private final int maxTotalVotes;
  private final NavigableMap<PerasRoundNo, Map<Integer, PerasVote>> byRound = new TreeMap<>();
  private final Map<SeatKey, PerasVote> bySeat = new LinkedHashMap<>();
  private final List<Equivocation> equivocations = new ArrayList<>();
  private PerasRoundNo currentRound;
  private long lastImmTipSlot = 0L;
  private int totalVotes;

  /**
   * @param retainedRounds rounds kept behind the current round ({@code > 0})
   * @param maxVotesPerRound hard per-round cap ({@code > 0})
   * @param maxTotalVotes hard total cap ({@code > 0})
   * @param initialCurrentRound round used for the admission window until {@link #advanceCurrentRound}
   */
  public PerasVoteStore(
      ContextResolver contextResolver,
      long retainedRounds,
      int maxVotesPerRound,
      int maxTotalVotes,
      PerasRoundNo initialCurrentRound) {
    this.contextResolver = Objects.requireNonNull(contextResolver, "contextResolver");
    if (retainedRounds <= 0) {
      throw new IllegalArgumentException("retainedRounds must be positive");
    }
    if (maxVotesPerRound <= 0 || maxTotalVotes <= 0) {
      throw new IllegalArgumentException("vote caps must be positive");
    }
    this.retainedRounds = retainedRounds;
    this.maxVotesPerRound = maxVotesPerRound;
    this.maxTotalVotes = maxTotalVotes;
    this.currentRound = Objects.requireNonNull(initialCurrentRound, "initialCurrentRound");
  }

  /** Oldest admissible round: {@code currentRound - retainedRounds}, saturating at 0. */
  public synchronized PerasRoundNo minAdmissibleRound() {
    long curr = currentRound.value();
    long retained = retainedRounds;
    if (Long.compareUnsigned(curr, retained) <= 0) {
      return PerasRoundNo.ZERO;
    }
    return new PerasRoundNo(curr - retained);
  }

  public synchronized PerasRoundNo currentRound() {
    return currentRound;
  }

  /**
   * Advance the current round (never backwards in unsigned terms is the caller's contract; a
   * stale smaller value is ignored) and round-age-GC everything that falls out of the window,
   * even if immTip has not moved.
   */
  public synchronized void advanceCurrentRound(PerasRoundNo newCurrentRound) {
    Objects.requireNonNull(newCurrentRound, "newCurrentRound");
    if (newCurrentRound.compareTo(currentRound) < 0) {
      return;
    }
    currentRound = newCurrentRound;
    gcLocked(lastImmTipSlot);
  }

  /**
   * Admit a validated vote subject to the future-slot bound, round window, dedup/equivocation
   * rules and caps. Origin-boosted votes carry no slot and skip only the slot bound.
   */
  public synchronized Admission admit(PerasVote vote) {
    Objects.requireNonNull(vote, "vote");
    PerasRoundNo round = vote.roundNo();
    // Round window first (cheap, pre-crypto order): [minAdmissible, current + 1].
    long nextRound = currentRound.value() == Long.MAX_VALUE ? Long.MAX_VALUE : currentRound.value() + 1;
    // Unsigned +1: values >= 2^63 wrap in signed terms; compare via PerasRoundNo ordering.
    boolean afterNext =
        currentRound.value() == -1L // 2^64-1: no admissible next round exists
            ? true
            : round.compareTo(new PerasRoundNo(nextRound)) > 0;
    if (round.compareTo(minAdmissibleRound()) < 0 || afterNext) {
      return Admission.REJECTED_ROUND_OUT_OF_WINDOW;
    }
    Optional<PerasEpochContextResolver.BoundedContext> contextOpt = contextResolver.resolve(round);
    if (contextOpt.isEmpty()) {
      return Admission.REJECTED_NO_CONTEXT;
    }
    PerasEpochContextResolver.BoundedContext context = contextOpt.get();
    if (vote.boostedBlock().point().isPresent()) {
      long boostedSlot = vote.boostedBlock().point().get().slot();
      long roundStart;
      try {
        roundStart = context.roundStartSlot(round);
      } catch (RuntimeException outOfContext) {
        return Admission.REJECTED_NO_CONTEXT;
      }
      if (Long.compareUnsigned(boostedSlot, roundStart) > 0) {
        return Admission.REJECTED_FUTURE_SLOT;
      }
    }
    SeatKey seatKey = new SeatKey(round, vote.seatIndex());
    PerasVote existing = bySeat.get(seatKey);
    if (existing != null) {
      if (existing.equals(vote)) {
        return Admission.DUPLICATE_IDENTICAL;
      }
      equivocations.add(new Equivocation(round, vote.seatIndex(), existing, vote));
      return Admission.EQUIVOCATION_RECORDED;
    }
    Map<Integer, PerasVote> roundVotes = byRound.get(round);
    int inRound = roundVotes == null ? 0 : roundVotes.size();
    if (inRound >= maxVotesPerRound) {
      return Admission.REJECTED_PER_ROUND_CAP;
    }
    if (totalVotes >= maxTotalVotes) {
      return Admission.REJECTED_TOTAL_CAP;
    }
    if (roundVotes == null) {
      roundVotes = new LinkedHashMap<>();
      byRound.put(round, roundVotes);
    }
    roundVotes.put(vote.seatIndex(), vote);
    bySeat.put(seatKey, vote);
    totalVotes++;
    return Admission.ADMITTED;
  }

  private void gcLocked(long immTipSlot) {
    lastImmTipSlot = immTipSlot;
    PerasRoundNo minRound = minAdmissibleRound();
    List<PerasRoundNo> dropRounds = new ArrayList<>();
    for (Map.Entry<PerasRoundNo, Map<Integer, PerasVote>> entry : byRound.entrySet()) {
      PerasRoundNo round = entry.getKey();
      boolean byAge = round.compareTo(minRound) < 0;
      if (byAge) {
        dropRounds.add(round);
        continue;
      }
      // immTip arm: drop points strictly below the settled tip within retained rounds.
      List<Integer> dropSeats = new ArrayList<>();
      for (Map.Entry<Integer, PerasVote> voteEntry : entry.getValue().entrySet()) {
        PerasBoostedBlock boosted = voteEntry.getValue().boostedBlock();
        if (boosted.point().isPresent()
            && Long.compareUnsigned(boosted.point().get().slot(), immTipSlot) < 0) {
          dropSeats.add(voteEntry.getKey());
        }
      }
      for (int seat : dropSeats) {
        entry.getValue().remove(seat);
        bySeat.remove(new SeatKey(round, seat));
        totalVotes--;
      }
      if (entry.getValue().isEmpty()) {
        dropRounds.add(round);
      }
    }
    for (PerasRoundNo round : dropRounds) {
      Map<Integer, PerasVote> removed = byRound.remove(round);
      if (removed != null) {
        totalVotes -= removed.size();
        for (int seat : removed.keySet()) {
          bySeat.remove(new SeatKey(round, seat));
        }
      }
    }
  }

  /**
   * GC by BOTH round age ({@code round < currentRound - retainedRounds}) and immTip ({@code
   * boosted slot < immTipSlot}). Round-age eviction fires even when immTip does not advance.
   */
  public synchronized void gc(PerasRoundNo currentRoundArg, long immTipSlot) {
    Objects.requireNonNull(currentRoundArg, "currentRoundArg");
    if (currentRoundArg.compareTo(currentRound) >= 0) {
      currentRound = currentRoundArg;
    }
    gcLocked(immTipSlot);
  }

  /** immTip-only prune (round age still uses the last advanced current round). */
  public synchronized void pruneStrictlyBefore(long immTipSlot) {
    gcLocked(immTipSlot);
  }

  /** All stored votes for {@code roundNo} (unmodifiable snapshot, seat order). */
  public synchronized List<PerasVote> votesForRound(PerasRoundNo roundNo) {
    Objects.requireNonNull(roundNo, "roundNo");
    Map<Integer, PerasVote> roundVotes = byRound.get(roundNo);
    return roundVotes == null ? List.of() : List.copyOf(roundVotes.values());
  }

  /** Stored votes for one {@code (round, boostedBlock)} — the quorum-aggregation query. */
  public synchronized List<PerasVote> votesFor(PerasRoundNo roundNo, PerasBoostedBlock boostedBlock) {
    Objects.requireNonNull(roundNo, "roundNo");
    Objects.requireNonNull(boostedBlock, "boostedBlock");
    List<PerasVote> out = new ArrayList<>();
    for (PerasVote vote : votesForRound(roundNo)) {
      if (vote.boostedBlock().equals(boostedBlock)) {
        out.add(vote);
      }
    }
    return List.copyOf(out);
  }

  /**
   * Accumulated vote weight for {@code (round, boostedBlock)} under a caller-supplied weighting
   * (e.g. {@code vote -> committeeWeight} from the verified vote results — the Wave P4/P5 seam).
   */
  public synchronized PerasRational accumulatedWeight(
      PerasRoundNo roundNo, PerasBoostedBlock boostedBlock, Function<PerasVote, PerasRational> weightOf) {
    Objects.requireNonNull(weightOf, "weightOf");
    java.math.BigInteger num = java.math.BigInteger.ZERO;
    java.math.BigInteger den = java.math.BigInteger.ONE;
    for (PerasVote vote : votesFor(roundNo, boostedBlock)) {
      PerasRational w = weightOf.apply(vote);
      if (w != null) {
        num = num.multiply(w.denominator()).add(w.numerator().multiply(den));
        den = den.multiply(w.denominator());
        java.math.BigInteger g = num.gcd(den);
        if (!g.equals(java.math.BigInteger.ZERO)) {
          num = num.divide(g);
          den = den.divide(g);
        }
      }
    }
    return new PerasRational(num, den);
  }

  /** Recorded peer equivocations (first vote kept in quorum, conflicting vote refused). */
  public synchronized List<Equivocation> equivocations() {
    return List.copyOf(equivocations);
  }

  public synchronized int size() {
    return totalVotes;
  }

  public synchronized int sizeForRound(PerasRoundNo roundNo) {
    Objects.requireNonNull(roundNo, "roundNo");
    Map<Integer, PerasVote> roundVotes = byRound.get(roundNo);
    return roundVotes == null ? 0 : roundVotes.size();
  }
}
