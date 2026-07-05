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
package com.zw3rk.bean.index.backfill;

/**
 * Where a {@link BackfillJob} writes its re-fold and how it is made live. This is the "shadow +
 * swap" seam: a target prepares a shadow output, the job folds the settled store into it (invisible
 * to live readers), and the target then makes the shadow live in one atomic step — or discards it
 * with live untouched.
 *
 * <p>Deliberately an <b>open</b> interface (not a sealed hierarchy): the whole point is that a
 * future backfill can supply its own target — a shadow ClickHouse table set ({@link
 * ClickHouseTableTarget}), a shadow projection directory ({@link ProjectionDirTarget}), or
 * something new — without touching this module. The two shipped implementations cover the two
 * on-disk shapes bean-index has (ClickHouse tables, projection bundle dirs).
 *
 * <p><b>Contract.</b> The job calls {@link #beginShadow()} once, then folds, then exactly one of
 * {@link #commit()} / {@link #abort()}. Both {@code commit} and {@code abort} must be
 * <b>idempotent</b> (a repeat call is a no-op) and both must leave the live index in a consistent
 * state: {@code commit} swaps atomically (readers never observe a half-built index); {@code abort}
 * discards the shadow with the live index exactly as it was.
 */
public interface BackfillTarget extends AutoCloseable {

  /**
   * Prepare a clean, empty shadow output to receive the fold (dropping/recreating any stale shadow
   * from a previous aborted run). Idempotent.
   */
  void beginShadow();

  /**
   * Atomically promote the shadow to live. Readers of any given output never observe a half-built
   * state. A second call after a successful commit is a no-op.
   */
  void commit();

  /** Discard the shadow; the live index is left exactly as it was. Idempotent. */
  void abort();

  /** Release any resources (HTTP client, file handles). Does not itself commit or abort. */
  @Override
  default void close() {}
}
