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
package com.zw3rk.bean.network.mux;

import java.util.concurrent.atomic.AtomicLong;

/**
 * A node-wide budget on un-decoded (buffered, unread) inbound mux bytes, shared by every {@link
 * Mux} on a listener (NET-1).
 *
 * <p>Each {@link Mux} already bounds its own backlog ({@link
 * Mux#DEFAULT_MAX_INGRESS_BUFFERED_BYTES}, 32 MiB, the N-SINK aggregate): that holds however one
 * peer spreads its flood across channels, but it is still per bearer. With {@code MAX_CONNECTIONS =
 * 256} inbound peers — or {@code poolCount × 32} on a scaled producer — parked incomplete
 * reassembly sums to 8–20 GiB against a 3 GiB heap while each connection keeps its own cap. This
 * budget is the cross-connection aggregate that closes that gap: every connection reports its
 * current buffered total here once per delivered SDU, and the connection that pushes the node-wide
 * total over the cap is torn down.
 *
 * <p>It counts only bytes a reader has not consumed, so it is a backlog bound, not a throughput
 * one: drained connections sit near zero however much they carry. Thread-safe: every ingress loop
 * reports concurrently.
 */
public final class MuxIngressBudget {

  /** _floor: even a single-connection listener gets a usable budget. */
  static final long MIN_BUDGET_BYTES = 64L << 20;

  /**
   * Per-connection share of the node-wide budget: one sixteenth of the per-connection aggregate — a
   * catching-up peer may legitimately buffer several MiB (one BlockFetch batch is already 8 MiB),
   * while 256 fully-parked bearers still sum to ~512 MiB, an order of magnitude below the 8 GiB the
   * per-connection aggregate allowed and well inside a 3 GiB heap.
   */
  static final long BUDGET_PER_CONNECTION_BYTES = 2L << 20;

  /** The node-wide default for a listener admitting {@code maxConnections} inbound bearers. */
  public static long defaultForConnections(int maxConnections) {
    return Math.max(
        MIN_BUDGET_BYTES, (long) Math.max(1, maxConnections) * BUDGET_PER_CONNECTION_BYTES);
  }

  private final long capBytes;
  private final AtomicLong total = new AtomicLong();

  /** A budget tripping when the reported node-wide buffered total exceeds {@code capBytes}. */
  public MuxIngressBudget(long capBytes) {
    if (capBytes <= 0) {
      throw new IllegalArgumentException("ingress budget cap must be positive: " + capBytes);
    }
    this.capBytes = capBytes;
  }

  /** The node-wide buffered-bytes ceiling. */
  public long capBytes() {
    return capBytes;
  }

  /** The currently reported node-wide buffered total (approximate under concurrency). */
  public long totalBytes() {
    return total.get();
  }

  /**
   * Replace one bearer's contribution ({@code previous} → {@code current}) and return the new
   * node-wide total. Called once per delivered SDU by that bearer's ingress loop.
   */
  public long report(long previous, long current) {
    long delta = current - previous;
    return delta == 0 ? total.get() : total.addAndGet(delta);
  }

  /** Retract one bearer's whole contribution (it is going away). Returns the new total. */
  public long withdraw(long contribution) {
    return total.addAndGet(-contribution);
  }
}
