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
 * Optional fast path for immutable-db backfills into a persistent backend.
 *
 * <p>The blocks passed through this interface are settled immutable-db blocks, not volatile
 * live-follow blocks. Implementations may therefore skip rollback journalling for that prefix, but
 * must leave the backend ready for normal rollback-aware {@link LiveIndex#apply} calls afterwards.
 */
public interface SettledBackfillIndex {

  /** Fold one settled immutable-db block forward. */
  void applySettled(IngestBlock block);

  /** Finish any deferred projections before the index is served or live-followed. */
  default void finishSettledBackfill() {}
}
