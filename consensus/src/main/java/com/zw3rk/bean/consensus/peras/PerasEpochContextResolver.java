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

import com.zw3rk.bean.ledger.conway.HardForkBound;
import java.math.BigInteger;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The two-epoch Peras epoch-context window, verified against upstream {@code Peras/Context.hs}
 * ({@code PerasEpochContextResolver}: a current and a previous bounded context, or an error
 * state). Each bounded context covers a half-open round range {@code [start, end)} and carries
 * the {@link PerasCommittee} built from that epoch's {@code praosStateEpochNonce} and its active
 * BLS {@code PoolDistr}.
 *
 * <p><b>CON4-3 lock ordering.</b> This resolver holds <b>no lock at all</b>: the {@code
 * (curr, prev)} window is an immutable snapshot in an {@link AtomicReference}, swapped with
 * compare-and-set. {@link #refresh} invokes any caller-supplied snapshot callback (for example a
 * ledger-state read) <em>before</em> the CAS loop and therefore never while holding internal
 * state — there is no resolver lock for the callback to deadlock against, and no lock ordering
 * between this resolver and the ledger tracker can form. Readers ({@link #resolve}) are a single
 * atomic load plus immutable field reads.
 *
 * <p>Resolution of an out-of-window, unknown-epoch, or error-state round never throws: it returns
 * {@link ResolveResult.Missing} with a reason callers can drop/defer on, so a peer advertising a
 * future-epoch round cannot crash the node.
 */
public final class PerasEpochContextResolver {

  /**
   * One epoch's bounded context.
   *
   * @param epoch the epoch this context serves (non-negative; an unsigned {@code Word64} word)
   * @param startRoundNo inclusive first round of the epoch
   * @param endRoundNo exclusive first round of the next epoch
   * @param committee the epoch's voting committee (built from its Praos epoch nonce)
   * @param startRoundSlot the slot at which {@code startRoundNo} begins (unsigned slot word)
   * @param roundLength slots per Peras round in this epoch (positive)
   */
  public record BoundedContext(
      long epoch,
      PerasRoundNo startRoundNo,
      PerasRoundNo endRoundNo,
      PerasCommittee committee,
      long startRoundSlot,
      long roundLength) {

    public BoundedContext {
      Objects.requireNonNull(startRoundNo, "startRoundNo");
      Objects.requireNonNull(endRoundNo, "endRoundNo");
      Objects.requireNonNull(committee, "committee");
      if (epoch < 0) {
        throw new IllegalArgumentException("bounded Peras context epoch must be non-negative");
      }
      if (roundLength <= 0) {
        throw new IllegalArgumentException("Peras round length must be positive");
      }
      if (startRoundNo.compareTo(endRoundNo) >= 0) {
        throw new IllegalArgumentException(
            "bounded Peras context must cover a non-empty round range: ["
                + startRoundNo.unsignedValue()
                + ", "
                + endRoundNo.unsignedValue()
                + ")");
      }
      if (committee.epoch() != epoch) {
        throw new IllegalArgumentException(
            "committee epoch "
                + committee.epoch()
                + " does not match bounded context epoch "
                + epoch);
      }
    }

    /**
     * Legacy 4-component construction: no explicit round-slot anchor. The start round is taken
     * to begin at slot {@code 0} with the Dijkstra round length, so {@link #roundStartSlot}
     * results are only meaningful relative to that anchor; prefer the canonical constructor or
     * {@link PerasEpochContextResolver#boundedContext}.
     */
    public BoundedContext(
        long epoch, PerasRoundNo startRoundNo, PerasRoundNo endRoundNo, PerasCommittee committee) {
      this(epoch, startRoundNo, endRoundNo, committee, 0L, PerasParams.DIJKSTRA_ROUND_LENGTH);
    }

    /** Whether {@code roundNo} lies in {@code [startRoundNo, endRoundNo)}. */
    public boolean contains(PerasRoundNo roundNo) {
      Objects.requireNonNull(roundNo, "roundNo");
      return roundNo.compareTo(startRoundNo) >= 0 && roundNo.compareTo(endRoundNo) < 0;
    }

    /**
     * The first slot of {@code roundNo}: {@code startRoundSlot + (roundNo - startRoundNo) *
     * roundLength} in unsigned arithmetic (H-2). A boosted block claiming a slot after this
     * point is from the future relative to its round and must be refused by vote/certificate
     * verification.
     *
     * @throws IllegalArgumentException when {@code roundNo} precedes {@code startRoundNo}
     * @throws ArithmeticException when the computed slot overflows an unsigned 64-bit word
     */
    public long roundStartSlot(PerasRoundNo roundNo) {
      Objects.requireNonNull(roundNo, "roundNo");
      if (roundNo.compareTo(startRoundNo) < 0) {
        throw new IllegalArgumentException(
            "round " + roundNo.unsignedValue() + " precedes this context's start round "
                + startRoundNo.unsignedValue());
      }
      java.math.BigInteger deltaRounds =
          new java.math.BigInteger(1, java.nio.ByteBuffer.allocate(8).putLong(
              (roundNo.value() - startRoundNo.value())).array());
      java.math.BigInteger slot =
          new java.math.BigInteger(1, java.nio.ByteBuffer.allocate(8).putLong(startRoundSlot).array())
              .add(deltaRounds.multiply(java.math.BigInteger.valueOf(roundLength)));
      if (slot.compareTo(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)) > 0) {
        throw new ArithmeticException("round start slot overflows an unsigned 64-bit slot word");
      }
      return slot.longValue();
    }
  }

  /**
   * The immutable {@code (curr, prev)} window snapshot. Invariant: when {@code error} is present
   * both contexts are empty (upstream's error state resolves nothing).
   *
   * @param curr the current epoch's bounded context, when Peras is enabled there
   * @param prev the previous epoch's bounded context, when it could be retained faithfully
   * @param error the resolver error reason, when in the error state
   */
  public record Snapshot(
      Optional<BoundedContext> curr, Optional<BoundedContext> prev, Optional<String> error) {

    public Snapshot {
      Objects.requireNonNull(curr, "curr");
      Objects.requireNonNull(prev, "prev");
      Objects.requireNonNull(error, "error");
      if (error.isPresent() && (curr.isPresent() || prev.isPresent())) {
        throw new IllegalArgumentException(
            "an errored Peras resolver snapshot must not carry epoch contexts");
      }
    }

    static Snapshot empty() {
      return new Snapshot(Optional.empty(), Optional.empty(), Optional.empty());
    }

    static Snapshot errored(String reason) {
      return new Snapshot(Optional.empty(), Optional.empty(), Optional.of(reason));
    }

    /** The next snapshot after advancing to {@code newCurr} (upstream window slide). */
    Snapshot advancedTo(BoundedContext newCurr) {
      Objects.requireNonNull(newCurr, "newCurr");
      if (error.isPresent()) {
        // Recovering from an error state: no faithful previous context (upstream note).
        return new Snapshot(Optional.of(newCurr), Optional.empty(), Optional.empty());
      }
      if (curr.isEmpty()) {
        return new Snapshot(Optional.of(newCurr), Optional.empty(), Optional.empty());
      }
      BoundedContext current = curr.get();
      // Unsigned epoch arithmetic (epochs are Word64 words; negative epochs are refused at
      // BoundedContext construction, and comparisons stay unsigned-consistent).
      long forward = Long.compareUnsigned(newCurr.epoch(), current.epoch());
      if (forward > 0) {
        long unsignedStep = (newCurr.epoch() - current.epoch());
        if (unsignedStep == 1L) {
          return new Snapshot(Optional.of(newCurr), Optional.of(current), Optional.empty());
        }
        // A gap: the skipped epoch's context was never built, so prev stays empty rather than
        // silently mislabelling the current epoch as the previous one. A later out-of-order
        // arrival of the skipped epoch backfills prev (below).
        return new Snapshot(Optional.of(newCurr), Optional.empty(), Optional.empty());
      }
      if (forward < 0
          && prev.isEmpty()
          && (current.epoch() - newCurr.epoch()) == 1L) {
        // Out-of-order concurrent refresh lost the race (M-4): curr already jumped past this
        // epoch (e.g. curr=E+2 after a gap from E) and prev is empty. Backfill prev with this
        // epoch instead of discarding it, so its votes/certs still resolve this epoch.
        return new Snapshot(Optional.of(current), Optional.of(newCurr), Optional.empty());
      }
      // Same or older epoch (or a backfill that is no longer needed): not an advance. Callers
      // compare by identity against the input.
      return this;
    }
  }

  /** The typed outcome of {@link #resolve}: a context, or a handled miss — never an exception. */
  public sealed interface ResolveResult permits ResolveResult.Found, ResolveResult.Missing {

    /** The round resolved to its epoch context. */
    record Found(BoundedContext context) implements ResolveResult {
      public Found {
        Objects.requireNonNull(context, "context");
      }
    }

    /**
     * The round is outside the two-epoch window (unknown/future/past epoch, Peras disabled, or
     * the resolver is in its error state).
     *
     * @param roundNo the unresolved round
     * @param reason why resolution failed
     */
    record Missing(PerasRoundNo roundNo, String reason) implements ResolveResult {
      public Missing {
        Objects.requireNonNull(roundNo, "roundNo");
        Objects.requireNonNull(reason, "reason");
      }
    }

    default boolean isFound() {
      return this instanceof Found;
    }

    /** The resolved context, or empty for a miss. */
    default Optional<BoundedContext> resolvedContext() {
      return this instanceof Found found ? Optional.of(found.context()) : Optional.empty();
    }
  }

  private final AtomicReference<Snapshot> snapshot;

  /** A resolver with Peras enabled in neither retained epoch (resolves nothing). */
  public PerasEpochContextResolver() {
    this(Snapshot.empty());
  }

  /** A resolver initialised with {@code curr} as the current epoch and no previous epoch. */
  public PerasEpochContextResolver(BoundedContext curr) {
    this(new Snapshot(Optional.of(Objects.requireNonNull(curr, "curr")), Optional.empty(),
        Optional.empty()));
  }

  private PerasEpochContextResolver(Snapshot initial) {
    this.snapshot = new AtomicReference<>(initial);
  }

  /** The current immutable {@code (curr, prev)} window. */
  public Snapshot snapshot() {
    return snapshot.get();
  }

  /**
   * Resolve a round number to its bounded epoch context from the current snapshot. The current
   * epoch is consulted first, then the previous (upstream {@code resolveRoundNo} order). Never
   * throws for an unknown round.
   */
  public ResolveResult resolve(PerasRoundNo roundNo) {
    Objects.requireNonNull(roundNo, "roundNo");
    Snapshot current = snapshot.get();
    if (current.error().isPresent()) {
      return new ResolveResult.Missing(roundNo, current.error().get());
    }
    if (current.curr().isPresent() && current.curr().get().contains(roundNo)) {
      return new ResolveResult.Found(current.curr().get());
    }
    if (current.prev().isPresent() && current.prev().get().contains(roundNo)) {
      return new ResolveResult.Found(current.prev().get());
    }
    return new ResolveResult.Missing(roundNo, missReason(current, roundNo));
  }

  /** {@link #resolve} for a raw round word. */
  public ResolveResult resolve(long roundNo) {
    return resolve(new PerasRoundNo(roundNo));
  }

  private static String missReason(Snapshot current, PerasRoundNo roundNo) {
    StringBuilder reason = new StringBuilder("no Peras epoch context for round ");
    reason.append(roundNo.unsignedValue());
    appendRange(reason, "current", current.curr());
    appendRange(reason, "previous", current.prev());
    return reason.toString();
  }

  private static void appendRange(
      StringBuilder reason, String name, Optional<BoundedContext> context) {
    if (context.isEmpty()) {
      reason.append("; no ").append(name).append(" epoch context (Peras not enabled there)");
    } else {
      BoundedContext bounded = context.get();
      reason
          .append("; ")
          .append(name)
          .append(" epoch ")
          .append(bounded.epoch())
          .append(" covers [")
          .append(bounded.startRoundNo().unsignedValue())
          .append(", ")
          .append(bounded.endRoundNo().unsignedValue())
          .append(")");
    }
  }

  /**
   * The {@code [low, high)} round range covered by the retained window (upstream {@code
   * perasEpochContextResolverBounds}); {@code [0, 0)} when nothing is retained.
   */
  public PerasRoundNo[] bounds() {
    Snapshot current = snapshot.get();
    PerasRoundNo low = PerasRoundNo.ZERO;
    PerasRoundNo high = PerasRoundNo.ZERO;
    boolean any = current.error().isEmpty() && (current.curr().isPresent() || current.prev().isPresent());
    if (!any) {
      return new PerasRoundNo[] {low, high};
    }
    low = null;
    for (Optional<BoundedContext> candidate : java.util.List.of(current.curr(), current.prev())) {
      if (candidate.isEmpty()) {
        continue;
      }
      BoundedContext bounded = candidate.get();
      low = low == null || bounded.startRoundNo().compareTo(low) < 0 ? bounded.startRoundNo() : low;
      high = bounded.endRoundNo().compareTo(high) > 0 ? bounded.endRoundNo() : high;
    }
    return new PerasRoundNo[] {low, high};
  }

  /**
   * Advance the window to {@code newCurr} (lock-free CAS; the previous current becomes the
   * previous context only on a faithful one-epoch slide). Returns {@code false} without changing
   * anything when {@code newCurr} is not newer than the retained current epoch.
   */
  public boolean advanceTo(BoundedContext newCurr) {
    Objects.requireNonNull(newCurr, "newCurr");
    while (true) {
      Snapshot current = snapshot.get();
      if (current.error().isEmpty() && current.curr().isPresent()) {
        long cmp = Long.compareUnsigned(newCurr.epoch(), current.curr().get().epoch());
        boolean backfill =
            cmp < 0
                && current.prev().isEmpty()
                && (current.curr().get().epoch() - newCurr.epoch()) == 1L;
        if (cmp <= 0 && !backfill) {
          return false;
        }
      }
      Snapshot next = current.advancedTo(newCurr);
      if (next == current) {
        return false;
      }
      if (snapshot.compareAndSet(current, next)) {
        return true;
      }
    }
  }

  /**
   * Atomically replace the whole {@code (curr, prev)} window (lock-free CAS), clearing any error
   * state. This is the chain-rollback / reorg synchronization entry point (M-4): a fork switch
   * that reverts an epoch boundary or replaces the current epoch's nonce/committee installs the
   * rolled-back window here without a transient {@link #fail} outage and without losing {@code
   * prev} unless the caller says so. Either side may be empty (Peras disabled there).
   */
  public void replace(Optional<BoundedContext> curr, Optional<BoundedContext> prev) {
    Objects.requireNonNull(curr, "curr");
    Objects.requireNonNull(prev, "prev");
    Snapshot next = new Snapshot(curr, prev, Optional.empty());
    while (true) {
      Snapshot current = snapshot.get();
      if (current.equals(next)) {
        return;
      }
      if (snapshot.compareAndSet(current, next)) {
        return;
      }
    }
  }

  /**
   * Refresh the window from a caller-supplied snapshot of the next epoch's context. The supplier
   * runs <b>before</b> any state swap and outside every lock this resolver could hold — this
   * resolver holds none — so the supplier may freely read the ledger tracker, and may even
   * re-enter this resolver, without any lock-ordering hazard (CON4-3). An empty supplier result
   * leaves Peras disabled with the window unchanged apart from retaining the prior snapshot.
   *
   * @return {@code true} when the window advanced to the supplied context
   */
  public boolean refresh(Supplier<Optional<BoundedContext>> nextEpochContext) {
    Objects.requireNonNull(nextEpochContext, "nextEpochContext");
    Optional<BoundedContext> supplied = Objects.requireNonNull(nextEpochContext.get(),
        "next epoch context supplier returned null");
    return supplied.map(this::advanceTo).orElse(false);
  }

  /** Put the resolver into its (recoverable) error state; every resolution then misses. */
  public void fail(String reason) {
    Objects.requireNonNull(reason, "reason");
    while (true) {
      Snapshot current = snapshot.get();
      if (current.error().isPresent() && current.error().get().equals(reason)) {
        return;
      }
      if (snapshot.compareAndSet(current, Snapshot.errored(reason))) {
        return;
      }
    }
  }

  // ---- round arithmetic from the HardFork bound -----------------------------------------------------

  /**
   * The round containing {@code slot}, given the era bound that opened Peras ({@code boundSlot},
   * {@code boundNextPerasRound}) and the round length: {@code boundNextPerasRound + (slot -
   * boundSlot) / roundLength} (unsigned round words). Slots before the bound belong to an era
   * with no Peras rounds of their own and are refused.
   */
  public static PerasRoundNo roundForSlot(
      long slot, long boundSlot, long boundNextPerasRound, long roundLength) {
    if (roundLength <= 0) {
      throw new IllegalArgumentException("Peras round length must be positive");
    }
    if (Long.compareUnsigned(slot, boundSlot) < 0) {
      throw new IllegalArgumentException(
          "slot " + Long.toUnsignedString(slot) + " precedes the Peras era bound slot "
              + Long.toUnsignedString(boundSlot));
    }
    long elapsedRounds =
        Long.divideUnsigned((slot - boundSlot), roundLength);
    long sum = (boundNextPerasRound + elapsedRounds);
    if (Long.compareUnsigned(sum, boundNextPerasRound) < 0) {
      // Unsigned Word64 wraparound (M-4): refuse rather than silently wrapping to a small round.
      throw new ArithmeticException(
          "Peras round for slot " + Long.toUnsignedString(slot) + " overflows an unsigned"
              + " 64-bit round word");
    }
    return new PerasRoundNo(sum);
  }

  /** {@link #roundForSlot} taking the era's {@link HardForkBound} ({@code boundNextPerasRound}). */
  public static PerasRoundNo roundForSlot(long slot, HardForkBound eraBound, long roundLength) {
    Objects.requireNonNull(eraBound, "eraBound");
    return roundForSlot(slot, eraBound.boundSlot(), eraBound.boundNextPerasRound(), roundLength);
  }

  /**
   * The bounded context for an epoch spanning {@code [epochStartSlot, epochEndSlotExclusive)}:
   * its round range is the rounds containing those two boundary slots.
   */
  public static BoundedContext boundedContext(
      long epoch,
      long epochStartSlot,
      long epochEndSlotExclusive,
      HardForkBound eraBound,
      long roundLength,
      PerasCommittee committee) {
    Objects.requireNonNull(eraBound, "eraBound");
    PerasRoundNo start = roundForSlot(epochStartSlot, eraBound, roundLength);
    PerasRoundNo end = roundForSlot(epochEndSlotExclusive, eraBound, roundLength);
    // The slot at which the start round begins: boundSlot + (start - boundNext)*roundLength,
    // in unsigned arithmetic with an overflow refusal (H-2 anchor for roundStartSlot).
    long startDeltaRounds =
        (start.value() - eraBound.boundNextPerasRound());
    BigInteger startSlot =
        new BigInteger(
                1,
                java.nio.ByteBuffer.allocate(8).putLong(eraBound.boundSlot()).array())
            .add(
                new BigInteger(
                        1,
                        java.nio.ByteBuffer.allocate(8).putLong(startDeltaRounds).array())
                    .multiply(BigInteger.valueOf(roundLength)));
    if (startSlot.compareTo(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)) > 0) {
      throw new ArithmeticException("Peras start round slot overflows an unsigned 64-bit word");
    }
    return new BoundedContext(epoch, start, end, committee, startSlot.longValue(), roundLength);
  }

  /** An immutable resolver value with the given window, for snapshot (de)serialisation seams. */
  public static PerasEpochContextResolver of(
      Optional<BoundedContext> curr, Optional<BoundedContext> prev) {
    return new PerasEpochContextResolver(new Snapshot(curr, prev, Optional.empty()));
  }
}
