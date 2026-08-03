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

import java.util.concurrent.atomic.AtomicLong;

/**
 * The <b>σ-fold census</b>: how many transactions the stake fold failed to apply and therefore
 * dropped. Attached to a {@link LedgerState}, so the boot replay ({@code MultiEraStakingReplay}) and
 * the live follow fold ({@code LedgerStateTracker}) contribute to the same running total — one
 * number that answers "is this node's σ the ledger's σ?".
 *
 * <p><b>Why this exists.</b> Both folds are deliberately best-effort: a transaction body they cannot
 * decode is skipped rather than propagated, because wedging the follow on one surprising payload is
 * worse than a σ that lags (the Leios demo wire diffuses synthetic EB payloads that are not Conway
 * transactions at all, and they must not stall anything). But a dropped body is <em>not</em>
 * cosmetic: the fold advances past it and never revisits it, so every stake effect that body carried
 * is missing from σ permanently —
 *
 * <ul>
 *   <li>a <b>pool delegation</b> never counts toward that pool's σ (the σ-6 failure class);
 *   <li>a <b>stake registration / de-registration</b> leaves the credential in the wrong registered
 *       set, so σ counts a departed delegator forever (or ignores a new one);
 *   <li>a <b>pool registration</b> leaves the pool with no VRF key — {@code distributionOf} drops
 *       it, so the node can never be VRF-elected for it;
 *   <li>a <b>pool retirement</b> is never scheduled, so POOLREAP never clears its delegations;
 *   <li>a <b>withdrawal</b> leaves the reward half of σ stale and over-counted (#160);
 *   <li>the transaction's <b>inputs/outputs</b> never move in the incremental stake, so σ's UTxO
 *       half diverges from the UTxO sink permanently (#159); and
 *   <li>its <b>fee</b> never reaches the pot, under-paying every pool at the next boundary.
 * </ul>
 *
 * <p>Until this census existed the only trace was a {@code System.err} line, so the divergence was
 * invisible in practice — it surfaced days later as a leadership miss, which is exactly how σ-6 went
 * unnoticed for 9.5 days on mainnet. The count is therefore surfaced on the node's periodic status
 * lines ({@link #alarmLine()} / {@link #statusLine()}), not only at the failure site.
 *
 * <p><b>Two severities.</b> {@link #recordDropped} — the transaction contributed nothing, either
 * because it failed in the decode phase (before any mutation) or because the caller unwound its
 * partial mutations through the block's undo journal; σ is bit-exact at the pre-transaction state,
 * merely missing this body's effects. {@link #recordPartial} — mutations were applied and could
 * <em>not</em> be unwound (no journal open, i.e. the boot-replay path); σ is now internally
 * inconsistent, strictly worse, and the node should be re-folded.
 *
 * <p><b>Monotonic, never rolled back.</b> This is a diagnostic event count, not ledger state: a
 * reorg must not decrement it, and a rolled-back-then-re-applied failing body legitimately counts
 * twice. Thread-safe (the follow fold writes, status threads read).
 */
public final class SigmaFoldCensus {

  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong partial = new AtomicLong();
  private volatile String lastReason = "";

  /** Transactions dropped cleanly — σ is exact-minus-this-body, with no partial mutation. */
  public long dropped() {
    return dropped.get();
  }

  /** Transactions whose partial mutations could not be unwound — σ is internally inconsistent. */
  public long partial() {
    return partial.get();
  }

  /** Every transaction the stake fold failed to apply. */
  public long total() {
    return dropped.get() + partial.get();
  }

  /** The most recent failure's description ({@code ""} while clean). */
  public String lastReason() {
    return lastReason;
  }

  /** True while the fold has applied every transaction it was handed. */
  public boolean clean() {
    return total() == 0;
  }

  /** Record a clean drop; returns the new {@link #total()} so the caller can log it. */
  public long recordDropped(String reason) {
    lastReason = reason;
    dropped.incrementAndGet();
    return total();
  }

  /** Record an un-unwindable partial apply; returns the new {@link #total()}. */
  public long recordPartial(String reason) {
    lastReason = reason;
    partial.incrementAndGet();
    return total();
  }

  /**
   * The line for an <b>always-on</b> periodic status loop: {@code null} while clean (a healthy node
   * adds no noise), and a loud, self-explanatory alarm once anything has been dropped — repeated on
   * every tick for as long as the node runs, so it cannot scroll away like the failure-site line
   * did.
   */
  public String alarmLine() {
    return clean() ? null : render();
  }

  /**
   * The line for a <b>σ-specific</b> periodic heartbeat: always non-null, so an operator watching σ
   * can see that the counter exists and reads zero.
   */
  public String statusLine() {
    return clean()
        ? "[σ-fold] clean — every transaction folded into σ (0 dropped)"
        : render();
  }

  private String render() {
    return String.format(
        "🚨 [σ-fold] σ DIVERGENCE: %d transaction(s) never folded into the stake state"
            + " (%d dropped cleanly, %d PARTIALLY APPLIED) — their delegations, registrations,"
            + " pool params, withdrawals and UTxO flow are MISSING from σ and are never retried,"
            + " so leadership σ is not the ledger's. Re-fold from a checkpoint to converge."
            + " Last: %s",
        total(), dropped(), partial(), lastReason);
  }
}
