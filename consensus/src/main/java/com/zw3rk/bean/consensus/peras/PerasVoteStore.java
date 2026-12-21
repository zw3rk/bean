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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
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
 *       than {@code currentRound - retainedRounds} regardless of immTip progress, plus whole
 *       rounds whose maximum targeted slot is strictly below the (monotonic) {@code immTipSlot}
 *       — upstream {@code PerasVoteDB/Impl.hs} parity; never individual votes inside a live
 *       round, which would erase that round's equivocation memory.</li>
 *   <li><b>Hard caps.</b> Per-round and total vote caps refuse excess admissions instead of
 *       growing without bound under a peer flood.</li>
 * </ol>
 *
 * <p>Cryptographic validation is the caller's job before admission (Wave P4 pipeline); this store
 * owns the pre-crypto admission bounds, dedup, and equivocation bookkeeping. An equivocating peer
 * (same {@code (round, seat)}, different vote) is recorded in {@link #equivocations()} (deduplicated
 * by {@code (round, seat)}, detail list bounded to {@value #MAX_RETAINED_EQUIVOCATIONS} entries,
 * exact total in {@link #equivocationCount()}) and the later vote is refused from quorum — never
 * an exception, never a crash. {@link #preCheck(PerasVote)} exposes the same admission decision
 * read-only, for Wave P4 pre-crypto filtering.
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

  /**
   * Outcome of {@link #admitOutcome(PerasVote)}: the {@link Admission} plus, for {@code
   * EQUIVOCATION_RECORDED}, whether THIS call newly recorded the equivocation (NEW LOW-2) —
   * a deduped replay returns {@code newlyRecorded=false} so callers count metrics exactly
   * once per store-recorded equivocation, with no cross-thread count comparison.
   */
  public record AdmitOutcome(Admission admission, boolean newlyRecorded) {
    public AdmitOutcome {
      Objects.requireNonNull(admission, "admission");
    }
  }

  private record SeatKey(PerasRoundNo roundNo, int seatIndex) {}

  private final ContextResolver contextResolver;
  private final long retainedRounds;
  private final int maxVotesPerRound;
  private final int maxTotalVotes;
  /** Maximum retained equivocation details (exact total is counted separately). */
  static final int MAX_RETAINED_EQUIVOCATIONS = 256;

  private final NavigableMap<PerasRoundNo, Map<Integer, PerasVote>> byRound = new TreeMap<>();
  private final Map<SeatKey, PerasVote> bySeat = new LinkedHashMap<>();
  private final Deque<Equivocation> equivocations = new ArrayDeque<>();
  private final Set<SeatKey> equivocatedSeats = new HashSet<>();
  private final AtomicLong equivocationCount = new AtomicLong();
  private PerasRoundNo currentRound;
  private long lastImmTipSlot = 0L;
  private int totalVotes;
  /**
   * ObjectDiffusion ticket index (Wave P4): monotonic arrival ticket per admitted vote,
   * dropped when its round is GC'd. All access is under this store's monitor (the synchronized
   * methods below), which is also the wait/notify monitor for {@link #awaitVotesAfter}.
   */
  private final NavigableMap<Long, SeatKey> ticketIndex = new TreeMap<>();
  private long lastTicketNo;
  /** Set by {@link #close()}; guarded by this store's monitor (all methods synchronized). */
  private boolean closed;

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
    return evaluateLocked(vote, true).admission();
  }

  /** As {@link #admit(PerasVote)} but also reporting whether an equivocation was newly recorded. */
  public synchronized AdmitOutcome admitOutcome(PerasVote vote) {
    Objects.requireNonNull(vote, "vote");
    return evaluateLocked(vote, true);
  }

  /**
   * Read-only admission preview (window + context + future-slot + dedup/equivocation + caps)
   * without mutating any state — the Wave P4 pre-crypto filter: spam is refused before BLS
   * pairings without risking unauthenticated cap exhaustion or equivocation-record growth.
   */
  public synchronized Admission preCheck(PerasVote vote) {
    Objects.requireNonNull(vote, "vote");
    // M-3: a replay of an already-recorded equivocation is a known duplicate — refuse it
    // pre-crypto (DUPLICATE_IDENTICAL) instead of re-verifying and re-counting. The mutating
    // admit() path keeps EQUIVOCATION_RECORDED semantics for the first recording.
    SeatKey seatKey = new SeatKey(vote.roundNo(), vote.seatIndex());
    if (equivocatedSeats.contains(seatKey)) {
      PerasVote existing = bySeat.get(seatKey);
      if (existing != null && !existing.equals(vote)) {
        return Admission.DUPLICATE_IDENTICAL;
      }
    }
    return evaluateLocked(vote, false).admission();
  }

  /** Close the store: wake every {@link #awaitVotesAfter} waiter (they return empty). Idempotent. */
  public synchronized void close() {
    closed = true;
    notifyAll();
  }

  /** Whether {@link #close()} has run (outbound drivers exit cleanly on it). */
  public synchronized boolean isClosed() {
    return closed;
  }

  private AdmitOutcome evaluateLocked(PerasVote vote, boolean mutate) {
    PerasRoundNo round = vote.roundNo();
    // Round window first (cheap, pre-crypto order): [minAdmissible, current + 1], unsigned.
    // At currentRound == 2^64-1 (-1L) no next round exists; otherwise current+1 wraps in
    // signed terms at Long.MAX_VALUE (2^63-1 -> Long.MIN_VALUE == 2^63), which is the correct
    // unsigned successor — no clamping.
    boolean afterNext =
        currentRound.value() != -1L
            && round.compareTo(new PerasRoundNo(currentRound.value() + 1L)) > 0;
    if (round.compareTo(minAdmissibleRound()) < 0 || afterNext) {
      return new AdmitOutcome(Admission.REJECTED_ROUND_OUT_OF_WINDOW, false);
    }
    Optional<PerasEpochContextResolver.BoundedContext> contextOpt = contextResolver.resolve(round);
    if (contextOpt.isEmpty()) {
      return new AdmitOutcome(Admission.REJECTED_NO_CONTEXT, false);
    }
    PerasEpochContextResolver.BoundedContext context = contextOpt.get();
    if (!context.contains(round)) {
      return new AdmitOutcome(Admission.REJECTED_NO_CONTEXT, false);
    }
    if (vote.boostedBlock().point().isPresent()) {
      long boostedSlot = vote.boostedBlock().point().get().slot();
      long roundStart;
      try {
        roundStart = context.roundStartSlot(round);
      } catch (RuntimeException uncomputable) {
        // L-3 alignment: an uncomputable round-start (unsigned overflow or out-of-context) is
        // fail-closed future-slot in the vote store, admission and cert verifier alike.
        return new AdmitOutcome(Admission.REJECTED_FUTURE_SLOT, false);
      }
      if (Long.compareUnsigned(boostedSlot, roundStart) > 0) {
        return new AdmitOutcome(Admission.REJECTED_FUTURE_SLOT, false);
      }
    }
    SeatKey seatKey = new SeatKey(round, vote.seatIndex());
    PerasVote existing = bySeat.get(seatKey);
    if (existing != null) {
      if (existing.equals(vote)) {
        return new AdmitOutcome(Admission.DUPLICATE_IDENTICAL, false);
      }
      boolean newly = false;
      if (mutate) {
        newly = recordEquivocationLocked(new Equivocation(round, vote.seatIndex(), existing, vote));
      }
      return new AdmitOutcome(Admission.EQUIVOCATION_RECORDED, newly);
    }
    Map<Integer, PerasVote> roundVotes = byRound.get(round);
    int inRound = roundVotes == null ? 0 : roundVotes.size();
    if (inRound >= maxVotesPerRound) {
      return new AdmitOutcome(Admission.REJECTED_PER_ROUND_CAP, false);
    }
    if (totalVotes >= maxTotalVotes) {
      return new AdmitOutcome(Admission.REJECTED_TOTAL_CAP, false);
    }
    if (!mutate) {
      return new AdmitOutcome(Admission.ADMITTED, false); // preview only
    }
    if (roundVotes == null) {
      roundVotes = new LinkedHashMap<>();
      byRound.put(round, roundVotes);
    }
    roundVotes.put(vote.seatIndex(), vote);
    bySeat.put(seatKey, vote);
    totalVotes++;
    ticketIndex.put(++lastTicketNo, seatKey);
    notifyAll(); // release awaitVotesAfter waiters
    return new AdmitOutcome(Admission.ADMITTED, false);
  }

  /** @return {@code true} iff newly recorded (NEW LOW-2). */
  private boolean recordEquivocationLocked(Equivocation equivocation) {
    SeatKey seatKey = new SeatKey(equivocation.roundNo(), equivocation.seatIndex());
    if (!equivocatedSeats.add(seatKey)) {
      return false; // dedup by (round, seat): replays do not grow the list or the counter
    }
    equivocationCount.incrementAndGet();
    equivocations.addLast(equivocation);
    while (equivocations.size() > MAX_RETAINED_EQUIVOCATIONS) {
      equivocations.pollFirst();
    }
    return true;
  }

  private void gcLocked(long immTipSlot) {
    // Monotonic immTip: stale/regressing calls never move the settled tip backwards.
    if (Long.compareUnsigned(immTipSlot, lastImmTipSlot) > 0) {
      lastImmTipSlot = immTipSlot;
    }
    long effectiveImmTip = lastImmTipSlot;
    PerasRoundNo minRound = minAdmissibleRound();
    List<PerasRoundNo> dropRounds = new ArrayList<>();
    for (Map.Entry<PerasRoundNo, Map<Integer, PerasVote>> entry : byRound.entrySet()) {
      PerasRoundNo round = entry.getKey();
      boolean byAge = round.compareTo(minRound) < 0;
      if (byAge) {
        dropRounds.add(round);
        continue;
      }
      // immTip arm (upstream PerasVoteDB/Impl.hs): evict the WHOLE round only when every
      // targeted point in it is settled (max targeted slot < immTip). Partial eviction inside
      // a live round would erase equivocation memory for seats settling at different slots.
      boolean hasPoint = false;
      long maxTargetedSlot = 0L;
      for (PerasVote vote : entry.getValue().values()) {
        if (vote.boostedBlock().point().isPresent()) {
          long slot = vote.boostedBlock().point().get().slot();
          if (!hasPoint || Long.compareUnsigned(slot, maxTargetedSlot) > 0) {
            maxTargetedSlot = slot;
          }
          hasPoint = true;
        }
      }
      if (hasPoint && Long.compareUnsigned(maxTargetedSlot, effectiveImmTip) < 0) {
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
      // Expired round: its equivocation detail/dedup state goes with it.
      equivocations.removeIf(e -> e.roundNo().equals(round));
      equivocatedSeats.removeIf(k -> k.roundNo().equals(round));
    }
    if (!dropRounds.isEmpty()) {
      java.util.Set<PerasRoundNo> dropped = new java.util.HashSet<>(dropRounds);
      ticketIndex.values().removeIf(k -> dropped.contains(k.roundNo()));
    }
  }

  /**
   * GC by BOTH round age ({@code round < currentRound - retainedRounds}) and immTip (whole
   * rounds whose max targeted slot is {@code < immTipSlot}). Round-age eviction fires even
   * when immTip does not advance.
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

  /**
   * Atomic per-round snapshot (C-1): the round's stored votes AND its exact equivocated-seat set
   * read under ONE monitor acquisition, so a concurrent equivocation recording can never tear
   * the pair (vote counted while its seat's equivocation is missed). The equivocated seats are
   * the EXACT live {@code equivocatedSeats} set for the round — never the bounded diagnostic
   * ring {@link #equivocations()}, which evicts old detail entries while the seat stays excluded.
   */
  public record RoundSnapshot(List<PerasVote> votes, Set<Integer> equivocatedSeats) {
    public RoundSnapshot {
      votes = List.copyOf(Objects.requireNonNull(votes, "votes"));
      equivocatedSeats = Set.copyOf(Objects.requireNonNull(equivocatedSeats, "equivocatedSeats"));
    }
  }

  /** The atomic {@link RoundSnapshot} for {@code roundNo} under one lock (C-1). */
  public synchronized RoundSnapshot roundSnapshot(PerasRoundNo roundNo) {
    Objects.requireNonNull(roundNo, "roundNo");
    Map<Integer, PerasVote> roundVotes = byRound.get(roundNo);
    List<PerasVote> votes = roundVotes == null ? List.of() : List.copyOf(roundVotes.values());
    Set<Integer> eq = new HashSet<>();
    for (SeatKey k : equivocatedSeats) {
      if (k.roundNo().equals(roundNo)) {
        eq.add(k.seatIndex());
      }
    }
    return new RoundSnapshot(votes, eq);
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
  public PerasRational accumulatedWeight(
      PerasRoundNo roundNo, PerasBoostedBlock boostedBlock, Function<PerasVote, PerasRational> weightOf) {
    Objects.requireNonNull(weightOf, "weightOf");
    // Snapshot under lock (votesFor is synchronized), then apply the caller's weightOf
    // strictly OUTSIDE the lock — never run foreign code holding the store lock.
    List<PerasVote> votes = votesFor(roundNo, boostedBlock);
    java.math.BigInteger num = java.math.BigInteger.ZERO;
    java.math.BigInteger den = java.math.BigInteger.ONE;
    for (PerasVote vote : votes) {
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

  /** Recorded peer equivocations (bounded detail ring; first vote kept in quorum). */
  public synchronized List<Equivocation> equivocations() {
    return List.copyOf(equivocations);
  }

  /** Exact total distinct {@code (round, seat)} equivocations observed (metric surface). */
  public long equivocationCount() {
    return equivocationCount.get();
  }

  public synchronized int size() {
    return totalVotes;
  }

  /** Whether a vote for {@code (roundNo, seatIndex)} is stored (ObjectDiffusion pool check). */
  public synchronized boolean containsVote(PerasRoundNo roundNo, int seatIndex) {
    Objects.requireNonNull(roundNo, "roundNo");
    return bySeat.containsKey(new SeatKey(roundNo, seatIndex));
  }

  // ---- ObjectDiffusion ticket cursor (Wave P4) -----------------------------------------------------

  /** The highest ticket assigned so far (0 = none yet, upstream's zero ticket). */
  public synchronized long nextTicket() {
    return lastTicketNo;
  }

  /**
   * Non-blocking ticket read (upstream {@code getVotesAfter} / {@code oprObjectsAfter}): up to
   * {@code max} stored votes with ticket strictly greater than {@code ticket}, keyed by ticket
   * in ascending (arrival) order. GC'd rounds are absent.
   */
  public synchronized NavigableMap<Long, PerasVote> getVotesAfter(long ticket, int max) {
    NavigableMap<Long, PerasVote> out = new TreeMap<>();
    if (max <= 0) {
      return out;
    }
    for (Map.Entry<Long, SeatKey> entry : ticketIndex.tailMap(ticket, false).entrySet()) {
      PerasVote vote = bySeat.get(entry.getValue());
      if (vote != null) {
        out.put(entry.getKey(), vote);
        if (out.size() >= max) {
          break;
        }
      }
    }
    return out;
  }

  /**
   * Blocking ticket read (upstream outbound STM {@code retry}): wait until at least one vote
   * after {@code ticket} exists. Interruptible; a {@code gc} never wakes it with phantom
   * content (the loop re-checks under the monitor).
   */
  public synchronized NavigableMap<Long, PerasVote> awaitVotesAfter(long ticket, int max)
      throws InterruptedException {
    if (max <= 0) {
      return new TreeMap<>(); // L-3: never park for a zero-size read
    }
    while (true) {
      NavigableMap<Long, PerasVote> ready = getVotesAfter(ticket, max);
      if (!ready.isEmpty() || closed) {
        return ready; // empty only on close: the outbound driver exits cleanly, never throws
      }
      wait();
    }
  }

  public synchronized int sizeForRound(PerasRoundNo roundNo) {
    Objects.requireNonNull(roundNo, "roundNo");
    Map<Integer, PerasVote> roundVotes = byRound.get(roundNo);
    return roundVotes == null ? 0 : roundVotes.size();
  }
}
