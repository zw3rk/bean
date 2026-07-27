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
package com.zw3rk.bean.index.storage;

import java.util.function.BinaryOperator;

/**
 * How a {@link SortedMerge} reduces the entries that share a key when it compacts several runs into
 * one (ADR-0025). One policy per map kind:
 *
 * <ul>
 *   <li>{@link KeepAll} — multimaps ({@code byAddress}, …): keep every <b>distinct</b> {@code (key,
 *       value)} (exact duplicates are collapsed, so a re-fold is idempotent).
 *   <li>{@link KeepFirst} — unique-key maps ({@code matches}, {@code datumByHash}, …): one value
 *       per key. The analytics index only collides a unique key with an <b>equal</b> value (a datum
 *       hash always maps to the same datum), so any of them is correct — no run-recency needed.
 *   <li>{@link Accumulate} — accumulators ({@code assetSupply} sum, {@code assetFirstMint} min):
 *       fold all of a key's values with a <b>commutative, associative</b> op (the merge applies it
 *       in sorted-value order across runs).
 * </ul>
 */
public sealed interface MergePolicy {

  /** Multimap: keep every distinct {@code (key, value)} pair. */
  record KeepAll() implements MergePolicy {}

  /** Unique-key map: one value per key (collisions carry equal values). */
  record KeepFirst() implements MergePolicy {}

  /** Accumulator: combine all of a key's values with a commutative/associative op (sum, min). */
  record Accumulate(BinaryOperator<byte[]> op) implements MergePolicy {}
}
