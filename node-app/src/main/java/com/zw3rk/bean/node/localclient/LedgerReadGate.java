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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A <b>serialized</b> read over the node's live {@link LedgerState} — the single seam every N2C
 * staking query ({@code GetFilteredDelegationsAndRewardAccounts} 10, {@code GetStakePools} 16,
 * {@code GetStakePoolParams} 17, {@code GetPoolState} 19, {@code GetStakeSnapshots} 20, {@code
 * GetStakeDelegDeposits} 22, {@code GetStakeDistribution2} 37) reads the ledger through.
 *
 * <p><b>Why (A-MED-24).</b> {@link LedgerState} is mutated <em>in place</em> by the follow thread's
 * fold and documents "this class itself is not synchronized — confinement and locking are the
 * caller's responsibility"; {@code StakeSnapshots} likewise says "not thread-safe". Each N2C
 * connection is served by its own virtual thread, so a staking query ran concurrently with {@code
 * applyBlock} / {@code rollbackTo} / {@code tickEpoch}. Fetching the {@link LedgerState}
 * <em>reference</em> under a monitor (which {@code LedgerStateTracker.ledgerState()} does) publishes
 * nothing about the object's contents, so the observable failures were real answers, not just
 * theory: {@code query stake-snapshots} taken across a {@code StakeSnapshots.rotate()} returned a
 * <b>torn</b> mark/set/go triple as authoritative stake; {@code query stake-distribution} walked the
 * ~1M-entry delegations map while {@code applyTransaction} rehashed it ({@link
 * java.util.ConcurrentModificationException}, or a silently mixed distribution); {@code query
 * stake-address-info} could report a <b>registered</b> credential as unregistered mid-resize.
 *
 * <p><b>How.</b> The whole projection — every read the reply is derived from — runs inside one hold
 * of the monitor the ledger's writer holds, so the query observes exactly one fold position. This is
 * the pattern the governance path already uses (synchronized getters over immutable copy-on-write
 * state) and that {@code LedgerStateTracker.relaysOf} / {@code lookup} use for the mempool.
 *
 * <p><b>Hold-time tradeoff.</b> All but one of these queries touch only the registered-pool
 * population (thousands of entries): the hold is negligible. {@code GetStakeDistribution2} is the
 * exception — {@code LedgerState.totalStakeFractionDistribution()} aggregates every delegating
 * credential (~1.3M on mainnet). We hold the monitor for that single pass rather than copying the
 * map first, because a copy is <em>not</em> cheaper: it is the same O(n) walk under the same lock,
 * plus an n-sized allocation, and the aggregate result (one entry per pool) is already three orders
 * of magnitude smaller than the input. There is no cheap consistent snapshot of a 1M-entry
 * in-place-mutated {@code HashMap}. Encoding the reply CBOR happens <em>outside</em> the hold (it
 * needs only the extracted immutable summary), so the fold is blocked for the aggregation alone.
 *
 * <p>Instances are immutable and safe to publish through a volatile field.
 */
public final class LedgerReadGate {

  /**
   * The object whose intrinsic lock the ledger's <em>writer</em> holds while it mutates, or {@code
   * null} for the confined form (no locking).
   */
  private final Object monitor;

  private final Supplier<LedgerState> source;

  private LedgerReadGate(Object monitor, Supplier<LedgerState> source) {
    this.monitor = monitor;
    this.source = Objects.requireNonNull(source, "source");
  }

  /**
   * The <b>production</b> form: read the ledger while holding {@code monitor}.
   *
   * @param monitor the object whose intrinsic lock the ledger's writer holds for the duration of
   *     every mutation. For the node this is the {@code LedgerStateTracker} instance itself — every
   *     mutator on it ({@code applyBlock}, {@code applyDecoded}, {@code applyTxBody}, {@code
   *     rollbackTo}, {@code advanceEpochTo}, {@code setEnactedIdsForEpoch}) is a {@code
   *     synchronized} instance method, so the tracker's own monitor is exactly the fold's exclusion.
   *     Re-entrant with the tracker's synchronized accessors, so {@code source} may be {@code
   *     tracker::ledgerState}.
   * @param source the current {@link LedgerState} reference (may return {@code null} on an unsynced
   *     node)
   */
  public static LedgerReadGate over(Object monitor, Supplier<LedgerState> source) {
    return new LedgerReadGate(Objects.requireNonNull(monitor, "monitor"), source);
  }

  /**
   * The <b>confined</b> form: no locking, for a caller that genuinely owns the {@link LedgerState}
   * exclusively — single-threaded fixtures, tests, and replay/diagnostic tools. Using this where a
   * follow thread concurrently folds re-opens A-MED-24; production must use {@link #over}.
   */
  public static LedgerReadGate confined(Supplier<LedgerState> source) {
    return new LedgerReadGate(null, source);
  }

  /**
   * Run {@code projection} over the live ledger as of one fold position. Every read the caller's
   * reply depends on must happen <em>inside</em> {@code projection}: splitting them across two
   * {@code read} calls re-admits the torn-reply defect this gate exists to close.
   *
   * @return whatever {@code projection} returns (conventionally {@code null} when the ledger is not
   *     seeded for the query, which the dispatcher turns into the era-correct empty reply)
   */
  public <R> R read(Function<LedgerState, R> projection) {
    if (monitor == null) {
      return projection.apply(source.get());
    }
    synchronized (monitor) {
      return projection.apply(source.get());
    }
  }

  /** Whether reads through this gate are serialized against the fold (the {@link #over} form). */
  public boolean serialized() {
    return monitor != null;
  }
}
