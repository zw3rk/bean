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

/**
 * Per-transaction forge facts (forge-precompute plan, item 1): values the forge's body build and EB
 * build would otherwise re-derive for every held transaction on every build. One instance lives
 * inside one {@link Mempool.Tx} and dies with it, so the cache is bounded by the mempool's own
 * lifetime and holds no global state. A {@code Tx} copy ({@code asCanonicalShape}, {@code
 * withDerivedValidity}, a rebuild's re-decode) gets an empty instance: a fact is bound to the exact
 * transaction and envelope bytes it was computed from.
 *
 * <p>The instance is not part of the transaction's identity: {@link #equals} is always true and
 * {@link #hashCode} constant, so {@code Tx.equals} is what it was before the component existed.
 *
 * <h2>What is cached</h2>
 *
 * <ul>
 *   <li><b>The parent-only reference-script size.</b> The total of {@code
 *       txNonDistinctRefScriptsSize} for the transaction's <em>top-level</em> spend and reference
 *       inputs, recorded only when <em>every</em> distinct input resolved through the parent UTxO.
 *       An unresolved input (a held parent's output) is never recorded, and never as 0: such a
 *       transaction records nothing and is measured afresh on every build. The size does not depend
 *       on the protocol major (the parent is consulted before any in-block output, so a parent-only
 *       measure is the same under the accumulating and the parent-only accounting), and it is the
 *       top-level measure the block rule uses, never a sum over Dijkstra hierarchy levels.
 *   <li><b>The EB closure entry.</b> The bytes the EB serves for the transaction and the reference
 *       over them, keyed by the wire generation (W42 changes the representation).
 * </ul>
 *
 * <h2>Why the reference-script fact stays true</h2>
 *
 * A fact says "input {@code i} resolved to output {@code o} in base {@code B}", and an output is
 * immutable under its out-ref. It can only stop holding if {@code i} leaves {@code B}. Three things
 * keep a stale fact from being read:
 *
 * <ol>
 *   <li>A fact carries the identity of the base it was measured on and the mempool's {@linkplain
 *       Mempool#forgeFactsGeneration() facts generation}. A different base, or a generation that
 *       moved, is a miss (and the fact is then re-measured and replaced).
 *   <li>The generation moves on every event that is not a forward step of the chain: a full rebuild
 *       or tip change, a rollback or reorg in flight, a re-admit of drained transactions. Only
 *       forward block adoption leaves it alone.
 *   <li>Forward adoption only consumes outputs. The mempool's incremental reconcile checks that
 *       every spend and reference input of every held transaction still resolves, and drops the
 *       transaction otherwise, so a transaction that survives it still has all the inputs the fact
 *       counted, and the forge only builds when the mempool is reconciled at the tip it builds on.
 * </ol>
 *
 * Anything this cannot prove falls back to the fresh lookup, which is the flag-off behaviour.
 */
public final class TxForgeFacts {

  /** The reference-script measure of one transaction against one base and generation. */
  private record RefScript(Object base, long generation, long size) {}

  /** A closure entry for one wire generation. */
  private record Closure(Object wire, Object value) {}

  private volatile RefScript refScript;
  private volatile Closure closure;

  /** An empty fact set. */
  public TxForgeFacts() {}

  /**
   * The cached parent-only reference-script size measured on {@code base} (compared by identity) at
   * {@code generation}, or {@code -1} when there is none that applies.
   */
  public long parentOnlyRefScriptSize(Object base, long generation) {
    RefScript r = refScript;
    return r != null && r.base == base && r.generation == generation ? r.size : -1L;
  }

  /**
   * Record a size that resolved every distinct input through {@code base}. Callers must pass the
   * generation read <em>before</em> the lookups, so a generation that moved meanwhile leaves a fact
   * that never matches.
   */
  public void rememberParentOnlyRefScriptSize(Object base, long generation, long size) {
    refScript = new RefScript(base, generation, size);
  }

  /** The cached closure entry for {@code wire} (compared with {@code equals}), or {@code null}. */
  public Object closureEntry(Object wire) {
    Closure c = closure;
    return c != null && c.wire.equals(wire) ? c.value : null;
  }

  /** Record the closure entry computed for {@code wire}. */
  public void rememberClosureEntry(Object wire, Object value) {
    closure = new Closure(wire, value);
  }

  /** Facts are a cache, not state: they never take part in a transaction's equality. */
  @Override
  public boolean equals(Object o) {
    return o instanceof TxForgeFacts;
  }

  @Override
  public int hashCode() {
    return 0;
  }

  @Override
  public String toString() {
    return "TxForgeFacts";
  }
}
