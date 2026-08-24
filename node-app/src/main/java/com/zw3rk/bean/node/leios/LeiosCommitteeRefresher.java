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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The epoch-boundary committee refresher's <b>decision logic</b>, extracted from {@code
 * FullNodeMain}'s polling virtual thread so the decision is driven by tests rather than inferred
 * from the helper one level above it.
 *
 * <p>Per poll cycle the thread reads the tracker's current epoch and, when that epoch has not been
 * handled yet and a non-empty per-epoch distribution is available, calls {@link #onEpoch}. This
 * class owns everything that follows: which epochs count as handled, what a failed {@code
 * leios_key} join means, and when bean must stop voting altogether.
 *
 * <p><b>{@code BEAN-ADR-20260817-10}, the epoch-boundary half.</b> Under w32 committee semantics a failed
 * {@code leios_key} join must never fall back to the legacy committee — that re-seats every pool and
 * re-keys every seat while the network is still on w32. The first fix said so and stopped there: the
 * refresher logged a SKIP and kept the committee in force, <em>unbounded</em>. That is not the
 * boot path's discipline. Seats are ordered by descending stake and stake moves at every epoch
 * boundary, so the committee in force is only as good as the epoch it was computed for; keeping it
 * across boundaries is voting under a superseded seat table by the finding's own argument, merely
 * with real keys instead of derived ones. So the retry is bounded: see {@link
 * #MAX_CONSECUTIVE_SKIPPED_REFRESHES}.
 *
 * <p>Not thread-safe by design — the single polling virtual thread owns one instance. The producer
 * surface it drives ({@link LeiosProducerService#suspendVoting}/{@link
 * LeiosProducerService#resumeVoting}) is atomic, so the suspension a reader sees is never torn.
 */
public final class LeiosCommitteeRefresher {

  private static final System.Logger LOG =
      System.getLogger(LeiosCommitteeRefresher.class.getName());

  /**
   * How many CONSECUTIVE refresh attempts may be skipped on a failed {@code leios_key} join before
   * bean stops voting altogether — {@code BEAN-ADR-20260817-10}.
   *
   * <p><b>Why 2.</b> The join is an in-memory read of the ledger's live registration map, retried by
   * the polling thread about every 15 s. A single failure is plausibly a transient — a boundary race
   * against the fold that installs the new epoch's state — so the first skip is tolerated exactly as
   * before, and the retry it buys is a full poll cycle. A <em>second</em> consecutive failure says
   * the join is not healing on its own, and by then bean has been voting for ~15 s under a committee
   * it cannot re-derive. The bound is therefore also the wall-clock tolerance, and it is
   * deliberately small: the seat order is only valid for the epoch it was computed for, and the
   * asymmetry is decisive — not voting costs missed votes for as long as the fault lasts plus one
   * poll, while voting wrongly emits votes nobody can verify and cannot be taken back.
   *
   * <p>Recovery is automatic and needs no restart: the skipped epoch is never marked handled, so
   * every later poll retries the join and the first success resumes voting ({@link #onEpoch}).
   */
  public static final int MAX_CONSECUTIVE_SKIPPED_REFRESHES = 2;

  private final LeiosProducerService producer;

  /** Last epoch whose refresh was applied (or was a deliberate no-op). MIN_VALUE = none yet. */
  private long lastRefreshedEpoch = Long.MIN_VALUE;

  /** Consecutive refreshes skipped because the {@code leios_key} join failed. */
  private int consecutiveSkips;

  public LeiosCommitteeRefresher(LeiosProducerService producer) {
    this.producer = producer;
  }

  /**
   * Whether {@code epoch} still needs a refresh attempt. A cheap guard so the polling thread does
   * not re-fetch the per-epoch distribution every cycle once an epoch has been handled.
   */
  public boolean pending(long epoch) {
    return epoch != lastRefreshedEpoch;
  }

  /**
   * One refresh attempt for {@code epoch}.
   *
   * @param epoch the epoch being refreshed
   * @param w32Input the join outcome for this epoch; {@link Optional#empty()} means the join FAILED
   *     and the committee cannot be keyed, so this refresh is skipped rather than applied
   */
  public void onEpoch(long epoch, Supplier<Optional<LeiosBlsStakeDistribution>> w32Input) {
    if (!pending(epoch)) {
      return;
    }
    Optional<LeiosBlsStakeDistribution> w32 = w32Input.get();
    // A present-but-EMPTY distribution is a failed join too, not a benign "no pools". The loader
    // emits one entry per distribution pool and the poller only calls in with a non-empty
    // distribution, so an empty one cannot be a real outcome — but treating it as one would fall
    // through to the success path below, mark the epoch handled and RESUME voting on a committee
    // that was never re-derived. Both shapes take the bounded-retry path.
    if (w32.isEmpty() || w32.get().isEmpty()) {
      onSkip(epoch);
      return;
    }
    if (producer.refreshCommittee(epoch, w32.get())) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format("🌿 Leios committee refreshed at epoch %d — %s", epoch, producer.status()));
    }
    // Mark this epoch handled even on a no-op (identical committee), so a stable distribution does
    // not re-poll every cycle. Deliberately NOT marked on a skip, so the next cycle retries.
    lastRefreshedEpoch = epoch;
    consecutiveSkips = 0;
    // The lift itself now lives in refreshCommittee, which is the only place that knows a refresh
    // succeeded — so a caller that is not this refresher recovers too, instead of staying silently
    // non-voting forever. This call is the idempotent second half: resumeVoting returns true only
    // for whichever call actually lifted the suspension, so on the ordinary path refreshCommittee
    // has already logged the recovery and this stays quiet.
    if (producer.resumeVoting()) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 Leios w32: the leios_key join RECOVERED at epoch %d — the committee is current"
                  + " again, RESUMING voting (BEAN-ADR-20260817-10)",
              epoch));
    }
  }

  /**
   * A refresh that could not be performed: the {@code leios_key} join failed while the w32 gate is
   * enforced, and falling back to the legacy committee would re-seat every pool ({@code
   * BEAN-ADR-20260817-10}). Below {@link #MAX_CONSECUTIVE_SKIPPED_REFRESHES} the committee in force
   * is kept — the deliberate transient tolerance; at the bound bean gives up voting entirely, which
   * is the same outcome the boot path produces by refusing to build the producer.
   */
  private void onSkip(long epoch) {
    if (consecutiveSkips < MAX_CONSECUTIVE_SKIPPED_REFRESHES) {
      consecutiveSkips++; // saturating: past the bound the count carries no further decision
    }
    if (consecutiveSkips < MAX_CONSECUTIVE_SKIPPED_REFRESHES) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 Leios w32: committee refresh at epoch %d SKIPPED (%d of %d tolerated) — the"
                  + " leios_key join failed and falling back to the legacy committee would re-seat"
                  + " every pool; keeping the current committee and retrying",
              epoch, consecutiveSkips, MAX_CONSECUTIVE_SKIPPED_REFRESHES));
      return;
    }
    // The bound. Log the transition once — the refresher keeps retrying every poll, and the
    // suspension itself stays visible on LeiosProducerService.status() until it is lifted.
    if (producer.suspendVoting("leios_key join failed at epoch " + epoch)) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 Leios w32: committee refresh FAILED %d consecutive times (through epoch %d) —"
                  + " the committee in force was computed for an earlier epoch and its seat"
                  + " indices are superseded, so bean is NOT VOTING until the leios_key join"
                  + " succeeds again. Falling back to the legacy committee would re-seat every"
                  + " pool and every vote would resolve to the wrong key"
                  + " (BEAN-ADR-20260817-10). Retrying every poll; a successful refresh resumes"
                  + " voting with no restart.",
              consecutiveSkips, epoch));
    }
  }

  /** Last epoch whose refresh was applied; {@link Long#MIN_VALUE} until the first one. */
  public long lastRefreshedEpoch() {
    return lastRefreshedEpoch;
  }

  /** How many consecutive refreshes have been skipped on a failed {@code leios_key} join. */
  public int consecutiveSkips() {
    return consecutiveSkips;
  }
}
