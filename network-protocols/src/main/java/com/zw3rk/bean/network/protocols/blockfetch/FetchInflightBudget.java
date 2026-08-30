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
package com.zw3rk.bean.network.protocols.blockfetch;

import java.util.concurrent.atomic.AtomicLong;

/**
 * AR4-09a: bounds the SIMULTANEOUS batch-accumulation bytes across every concurrent {@link
 * BlockFetchClient#collectBatch} sharing this budget — a single batch is already bounded by its own
 * {@code MAX_BATCH_BYTES}, but N concurrent followers each accumulating a batch could transiently
 * buffer N × that with no cross-session sum, an OOM against a bounded box. Extracted from a pair of
 * private statics (A3 of the de-static plan) so the budget is an injectable, unit-testable seam
 * rather than a single process-wide pair of fields.
 */
final class FetchInflightBudget {

  /**
   * The process-wide budget every {@link BlockFetchClient} defaults to. 768 MiB admits three full
   * concurrent {@code MAX_BATCH_BYTES} (256 MiB) batches; a burst beyond it is rejected rather than
   * allowed to grow the heap. DO NOT give each client its own default budget instead of sharing
   * this one — that multiplies the process bound by peer count, the exact OOM this budget closed.
   */
  public static final FetchInflightBudget GLOBAL = new FetchInflightBudget(768L * 1024 * 1024);

  private final long limit;
  private final AtomicLong inflight = new AtomicLong();

  FetchInflightBudget(long limit) {
    this.limit = limit;
  }

  /**
   * Attempt to reserve {@code bytes} against this budget. On success the reservation is held (the
   * caller must {@link #release} it later); on failure — the reservation would breach the limit —
   * it is rolled back immediately, so a failed {@code tryReserve} never leaves a partial hold.
   */
  boolean tryReserve(long bytes) {
    if (inflight.addAndGet(bytes) > limit) {
      inflight.addAndGet(-bytes);
      return false;
    }
    return true;
  }

  /** Release a previously (successfully) reserved amount. */
  void release(long bytes) {
    if (bytes != 0) {
      inflight.addAndGet(-bytes);
    }
  }
}
