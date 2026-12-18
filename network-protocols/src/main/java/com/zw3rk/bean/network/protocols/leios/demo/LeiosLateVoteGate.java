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
package com.zw3rk.bean.network.protocols.leios.demo;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * BF-4: what happens to a peer's vote that arrives after its receive deadline, decided on the
 * receiving connection's thread before the vote reaches the relay filter, the store log or the
 * tally (W51 adversarial review, finding N1 and §7 item 3; node-gym LEIOS-W51 N1/Q2).
 *
 * <p><b>Late.</b> A vote is late when it arrives after upstream's {@code voteUntil}: the onset of
 * its announcing slot plus {@code 3·L_hdr + L_vote + L_diff} ({@code leiosVoteWindow}; {@code
 * LeiosParams.voteUntilOffsetMs}). {@link Deadlines} supplies that instant; an RB it does not know
 * yields {@link #UNKNOWN_DEADLINE} and the vote passes unchanged, as every on-time vote does, so
 * the honest path costs one deadline lookup and nothing else.
 *
 * <p><b>The bands, cheapest check first.</b>
 *
 * <ol>
 *   <li><b>Past the grace</b> ({@code now > voteUntil +} {@link #VOTE_LATE_GRACE_MILLIS}): the
 *       session ends, with no signature work — upstream's {@code ExnLeiosVoteTooLate} ({@code
 *       MiniProtocol/LeiosNotify/Client/State.hs:502-503} at ouroboros-consensus {@code
 *       9400d3034}).
 *   <li><b>In the grace band</b> ({@code voteUntil < now <= voteUntil + grace}): never counted and
 *       never relayed (upstream's {@code ArrivedTooLate}). Upstream answers it with {@code pure ()}
 *       after a hard-fork query and a forecast, and never checks the signature, so a peer can fill
 *       the band with garbage for free. Here the shared {@link LeiosInvalidVoteCache} is asked
 *       first; on a miss the signature is checked ONCE, under the claimed seat's key only (one
 *       pairing, no recovery scan, no tally, no committee lock): a bad signature ends the session
 *       and is cached for every connection; a good one (or one this node cannot check) is dropped
 *       and cached, and the peer is kept — an honest relay's vote that queued past the deadline
 *       costs it nothing. A replay of a cached bad signature ends the session again without a
 *       pairing; a replay of a cached late vote is dropped without one.
 * </ol>
 *
 * <p>The session ends at the first penalized vote, as upstream stops at the vote it disconnects on:
 * the votes before it in the message are screened as above, it and the rest are not taken.
 *
 * <p>Default ON (owner directive 2026-12-18); {@code -D}{@value #PROPERTY}{@code =off} leaves it
 * uninstalled, and the store then behaves exactly as before BF-4.
 */
public final class LeiosLateVoteGate {

  /** The opt-out property: {@code off} (or {@code false}) disables the gate; default on. */
  public static final String PROPERTY = "cardano.bean.leios.vote.lateGate";

  /** {@link Deadlines#voteUntilMillis}: this node cannot place the vote's RB in time. */
  public static final long UNKNOWN_DEADLINE = Long.MIN_VALUE;

  /**
   * How long after {@code voteUntil} a vote may arrive without ending the session: upstream's
   * {@code voteLateGrace} = 60 s ({@code Client/State.hs:524-525} at {@code 9400d3034}, "enough for
   * transmission, clock skew, and votes queued behind other traffic").
   */
  public static final long VOTE_LATE_GRACE_MILLIS = 60_000L;

  /** No vote of the batch ends the session: {@link Screen#penaltyAt()}. */
  static final int NONE = -1;

  /** Supplies upstream's receive deadline for an announcing RB. Must be cheap and non-blocking. */
  @FunctionalInterface
  public interface Deadlines {
    /** The {@code voteUntil} instant in epoch milliseconds, or {@link #UNKNOWN_DEADLINE}. */
    long voteUntilMillis(byte[] rbHash);
  }

  /** What a signature check under the claimed seat's key says about a late vote. */
  public enum Verdict {
    /** The claimed seat's key verifies the signature. */
    VALID,
    /** The claimed seat holds a key and it does not verify the signature. */
    INVALID,
    /** No check was possible here (no committee, keyless or unknown seat): no pairing was run. */
    UNVERIFIABLE
  }

  /** Checks a late vote's signature under its claimed seat's key. Never throws for bad input. */
  @FunctionalInterface
  public interface Signatures {
    Verdict verify(DemoLeiosNotify.Vote vote);

    /** For a node without a committee (a relay): nothing can be checked. */
    Signatures NONE = vote -> Verdict.UNVERIFIABLE;
  }

  /** Why a late vote ended the session. */
  public enum Reason {
    /** Past {@code voteUntil} plus the grace: upstream's {@code ExnLeiosVoteTooLate}. */
    PAST_GRACE("past-grace"),
    /** In the grace band, and its signature does not verify under its seat's key. */
    LATE_INVALID_SIGNATURE("late-invalid-signature"),
    /** A replay of a late vote already proven invalid, possibly on another connection. */
    REPLAYED_INVALID("replayed-invalid");

    private final String label;

    Reason(String label) {
      this.label = label;
    }

    /** The log/metric label. */
    public String label() {
      return label;
    }
  }

  /**
   * The screened batch: the votes that go on (the caller's own list when nothing was screened out),
   * the index in the ORIGINAL batch of the vote that ends the session ({@link #NONE} when none
   * does), and why.
   */
  record Screen(List<DemoLeiosNotify.Vote> kept, int penaltyAt, Reason reason) {}

  private final Deadlines deadlines;
  private final Signatures signatures;
  private final LeiosInvalidVoteCache cache;
  private final LongSupplier clock;
  private final long graceMillis;

  private final AtomicLong lateDroppedValid = new AtomicLong();
  private final AtomicLong lateDroppedUnverifiable = new AtomicLong();
  private final AtomicLong replayedLate = new AtomicLong();
  private final AtomicLong penalizedPastGrace = new AtomicLong();
  private final AtomicLong penalizedInvalid = new AtomicLong();
  private final AtomicLong penalizedReplayedInvalid = new AtomicLong();
  private final AtomicLong signatureChecks = new AtomicLong();

  /**
   * @param deadlines each RB's {@code voteUntil}
   * @param signatures the claimed-seat signature check ({@link Signatures#NONE} on a relay)
   * @param cache the node's shared verdict cache: one instance for every connection
   * @param clock now, in epoch milliseconds (the clock the deadlines are on)
   */
  public LeiosLateVoteGate(
      Deadlines deadlines, Signatures signatures, LeiosInvalidVoteCache cache, LongSupplier clock) {
    this(deadlines, signatures, cache, clock, VOTE_LATE_GRACE_MILLIS);
  }

  /** As above with an explicit grace (tests). */
  LeiosLateVoteGate(
      Deadlines deadlines,
      Signatures signatures,
      LeiosInvalidVoteCache cache,
      LongSupplier clock,
      long graceMillis) {
    this.deadlines = Objects.requireNonNull(deadlines, "deadlines");
    this.signatures = Objects.requireNonNull(signatures, "signatures");
    this.cache = Objects.requireNonNull(cache, "cache");
    this.clock = Objects.requireNonNull(clock, "clock");
    if (graceMillis < 0) {
      throw new IllegalArgumentException(
          "the late-vote grace must not be negative: " + graceMillis);
    }
    this.graceMillis = graceMillis;
  }

  /** Whether {@code mode} (the {@link #PROPERTY} value) leaves the gate on: all but off/false. */
  public static boolean enabled(String mode) {
    String m = mode == null ? "" : mode.trim();
    return !("off".equalsIgnoreCase(m) || "false".equalsIgnoreCase(m));
  }

  /** What to do with one vote. */
  private enum Outcome {
    KEEP,
    DROP,
    PENALTY
  }

  /** Screen a peer batch in order, stopping at the first penalized vote. */
  Screen screen(List<DemoLeiosNotify.Vote> batch) {
    if (batch == null || batch.isEmpty()) {
      return new Screen(batch, NONE, null);
    }
    long now = clock.getAsLong();
    List<DemoLeiosNotify.Vote> kept = null; // stays null while every vote so far is kept
    Reason[] reason = new Reason[1];
    for (int i = 0; i < batch.size(); i++) {
      DemoLeiosNotify.Vote vote = batch.get(i);
      Outcome outcome = classify(vote, now, reason);
      if (outcome == Outcome.KEEP) {
        if (kept != null) {
          kept.add(vote);
        }
        continue;
      }
      if (kept == null) {
        kept = new ArrayList<>(batch.subList(0, i));
      }
      if (outcome == Outcome.PENALTY) {
        return new Screen(List.copyOf(kept), i, reason[0]);
      }
    }
    return kept == null ? new Screen(batch, NONE, null) : new Screen(List.copyOf(kept), NONE, null);
  }

  private Outcome classify(DemoLeiosNotify.Vote vote, long now, Reason[] reason) {
    if (vote == null || vote.rbHash() == null || vote.signature() == null) {
      return Outcome.KEEP; // the decoder and the relay filter own malformed shapes
    }
    long voteUntil;
    try {
      voteUntil = deadlines.voteUntilMillis(vote.rbHash());
    } catch (RuntimeException unknown) {
      voteUntil = UNKNOWN_DEADLINE;
    }
    if (voteUntil == UNKNOWN_DEADLINE || now <= voteUntil) {
      return Outcome.KEEP; // on time, or not placeable: exactly the pre-BF-4 path
    }
    if (now - voteUntil > graceMillis) {
      penalizedPastGrace.incrementAndGet();
      reason[0] = Reason.PAST_GRACE;
      return Outcome.PENALTY;
    }
    LeiosInvalidVoteCache.Kind cached = cache.lookup(vote, now);
    if (cached == LeiosInvalidVoteCache.Kind.INVALID_SIGNATURE) {
      penalizedReplayedInvalid.incrementAndGet();
      reason[0] = Reason.REPLAYED_INVALID;
      return Outcome.PENALTY;
    }
    if (cached == LeiosInvalidVoteCache.Kind.LATE) {
      replayedLate.incrementAndGet();
      return Outcome.DROP;
    }
    Verdict verdict;
    try {
      verdict = signatures.verify(vote);
    } catch (RuntimeException unverifiable) {
      verdict = Verdict.UNVERIFIABLE;
    }
    switch (verdict) {
      case INVALID -> {
        signatureChecks.incrementAndGet();
        cache.record(vote, LeiosInvalidVoteCache.Kind.INVALID_SIGNATURE, now);
        penalizedInvalid.incrementAndGet();
        reason[0] = Reason.LATE_INVALID_SIGNATURE;
        return Outcome.PENALTY;
      }
      case VALID -> {
        signatureChecks.incrementAndGet();
        cache.record(vote, LeiosInvalidVoteCache.Kind.LATE, now);
        lateDroppedValid.incrementAndGet();
        return Outcome.DROP;
      }
      default -> {
        // Not cached: no pairing was spent, so a cache entry saves nothing, and free entries
        // would let a peer roll the bounded cache and evict INVALID verdicts. The clock alone
        // drops the replay again.
        lateDroppedUnverifiable.incrementAndGet();
        return Outcome.DROP;
      }
    }
  }

  /** Grace-band votes whose signature verified: dropped as too late, peer kept. */
  public long lateDroppedValid() {
    return lateDroppedValid.get();
  }

  /** Grace-band votes this node could not check (no committee/key): dropped, peer kept. */
  public long lateDroppedUnverifiable() {
    return lateDroppedUnverifiable.get();
  }

  /** Replays of a cached late (not invalid) vote: dropped without a pairing. */
  public long replayedLate() {
    return replayedLate.get();
  }

  /** Votes past {@code voteUntil} plus the grace: each ended its session. */
  public long penalizedPastGrace() {
    return penalizedPastGrace.get();
  }

  /** Grace-band votes with a bad signature: each ended its session and was cached. */
  public long penalizedInvalid() {
    return penalizedInvalid.get();
  }

  /** Replays of a cached bad signature: each ended its session without a pairing. */
  public long penalizedReplayedInvalid() {
    return penalizedReplayedInvalid.get();
  }

  /** Signature checks (pairings) this gate ran. */
  public long signatureChecks() {
    return signatureChecks.get();
  }

  /** The shared verdict cache (tests/ops). */
  public LeiosInvalidVoteCache cache() {
    return cache;
  }

  /** Status-line fragment. */
  public String status() {
    return "late-votes: dropped-valid="
        + lateDroppedValid.get()
        + " dropped-unverifiable="
        + lateDroppedUnverifiable.get()
        + " replayed-late="
        + replayedLate.get()
        + " penalized past-grace="
        + penalizedPastGrace.get()
        + " invalid="
        + penalizedInvalid.get()
        + " replayed-invalid="
        + penalizedReplayedInvalid.get()
        + " sig-checks="
        + signatureChecks.get()
        + " cache="
        + cache.size();
  }

  /** The Prometheus lines: one counter family per outcome, labelled by reason. */
  public String prometheus() {
    return "# HELP bean_leios_late_votes_dropped_total Late peer votes dropped without a penalty"
        + " (BF-4), by reason.\n"
        + "# TYPE bean_leios_late_votes_dropped_total counter\n"
        + "bean_leios_late_votes_dropped_total{reason=\"valid\"} "
        + lateDroppedValid.get()
        + "\n"
        + "bean_leios_late_votes_dropped_total{reason=\"unverifiable\"} "
        + lateDroppedUnverifiable.get()
        + "\n"
        + "bean_leios_late_votes_dropped_total{reason=\"replayed-late\"} "
        + replayedLate.get()
        + "\n"
        + "# HELP bean_leios_late_votes_penalized_total Late peer votes that ended the session"
        + " (BF-4), by reason.\n"
        + "# TYPE bean_leios_late_votes_penalized_total counter\n"
        + "bean_leios_late_votes_penalized_total{reason=\""
        + Reason.PAST_GRACE.label()
        + "\"} "
        + penalizedPastGrace.get()
        + "\n"
        + "bean_leios_late_votes_penalized_total{reason=\""
        + Reason.LATE_INVALID_SIGNATURE.label()
        + "\"} "
        + penalizedInvalid.get()
        + "\n"
        + "bean_leios_late_votes_penalized_total{reason=\""
        + Reason.REPLAYED_INVALID.label()
        + "\"} "
        + penalizedReplayedInvalid.get()
        + "\n"
        + "# HELP bean_leios_late_vote_signature_checks_total Signature checks run on late votes"
        + " (BF-4).\n"
        + "# TYPE bean_leios_late_vote_signature_checks_total counter\n"
        + "bean_leios_late_vote_signature_checks_total "
        + signatureChecks.get()
        + "\n"
        + "# HELP bean_leios_invalid_vote_cache_entries Verdicts held by the cross-connection"
        + " late/invalid vote cache (BF-4).\n"
        + "# TYPE bean_leios_invalid_vote_cache_entries gauge\n"
        + "bean_leios_invalid_vote_cache_entries "
        + cache.size()
        + "\n";
  }
}
