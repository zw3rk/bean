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
package com.zw3rk.bean.sentry.protocol;

/**
 * The small, bounded per-sensor capture state shared across all of a sensor's peer connections: a
 * seenpool of transaction ids and one of block hashes, so the {@code new-local}/{@code first-peer}
 * policies fetch each body once across peers. This is the <em>entire</em> mutable state a
 * lightweight sentry keeps — no chain, no UTxO, no mempool.
 *
 * @param seenTx the transaction-id seenpool
 * @param seenBlocks the block-hash seenpool
 */
public record CaptureState(SeenCache seenTx, SeenCache seenBlocks) {

  /** Create caches bounded to the given sizes (ids age out under a sustained flood). */
  public static CaptureState create(int maxTxIds, int maxBlockHashes) {
    return new CaptureState(new SeenCache(maxTxIds), new SeenCache(maxBlockHashes));
  }

  /** A default-sized state: 1,000,000 txids, 4,096 block hashes. */
  public static CaptureState createDefault() {
    return create(1_000_000, 4_096);
  }
}
