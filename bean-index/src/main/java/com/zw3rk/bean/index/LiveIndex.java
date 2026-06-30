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
package com.zw3rk.bean.index;

/**
 * Mutable, rollback-aware index contract for live chain following.
 *
 * <p>Readers use the inherited {@link QueryIndex} surface through {@link QueryIndex#read}; writers
 * call these methods through {@link com.zw3rk.bean.index.ingest.IndexIngestor} via
 * {@link #write}. Both route through the index's {@link com.zw3rk.bean.index.IndexLock}:
 * readers share, the single writer and {@code close()} are exclusive.
 */
public interface LiveIndex extends QueryIndex {

  /**
   * Run {@code mutate} (an {@code apply}/{@code rollback}) under this index's exclusive write lock,
   * excluding all concurrent readers (see {@link IndexLock}). Default is a pass-through; the live
   * backends override it. Called only by {@link com.zw3rk.bean.index.ingest.IndexIngestor}.
   */
  default void write(Runnable mutate) {
    mutate.run();
  }

  /** Fold one block forward. */
  void apply(IngestBlock block);

  /** Roll back until {@link #tip()} is {@code target}. */
  void rollbackTo(IndexPoint target);

  /** Roll back to origin when the backend can represent origin. */
  void rollbackToOrigin();
}
