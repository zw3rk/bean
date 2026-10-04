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
package com.zw3rk.bean.node.mithril;

import java.io.IOException;
import java.util.Optional;

/**
 * A forward-only, closeable stream of {@link BlockSource}s in ascending block-number order — the
 * common seam between the Mithril-archive streamer ({@code HistoryBackfill}, MW4) and bean's own
 * store (feeding {@code IncrementalTrioDigester} / incremental range-root append, MW5/MW3)
 * (interface freeze S0, {@code lode/plan/2026-10-04-mithril-full-signer-implementation.md} §4 I5).
 *
 * <p>Deliberately pull-based (one block fetched per {@link #next()} call) rather than a bulk list
 * or a push callback: a from-genesis mainnet backfill walks 14.0 M blocks over 232.8 GB
 * decompressed (draft §6) and must run with bounded memory, "one archive at a time" (plan §5 MW4).
 * {@link AutoCloseable} so a caller can always release the underlying archive/store handle via
 * try-with-resources, including on an exception from {@link #next()}.
 */
public interface BlockSourceStream extends AutoCloseable {

  /**
   * The next block in ascending block-number order, or {@link Optional#empty()} at the end of this
   * stream (not an error — a backfill reaching the configured end, or bean's own store reaching its
   * current tip, both end this way).
   *
   * @throws IOException on a read failure (a corrupt archive, a truncated chunk, an I/O error on
   *     bean's own store) — never silently skips a block
   */
  Optional<BlockSource> next() throws IOException;

  /** Release any underlying resource (an open archive file, a store cursor, ...). */
  @Override
  void close() throws IOException;
}
