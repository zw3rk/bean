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
package com.zw3rk.bean.node;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * First-class latency telemetry for the realtime block path — how close to wall-clock the node
 * forges, adopts, and re-serves blocks, so the "are we on the fast path?" question is answered by
 * the live log rather than inferred. Each sample is one millisecond latency tagged with the block
 * slot; {@link #drainAndFormat} produces a windowed summary (count / min / avg / max, with the slot
 * of the max) that a reporter logs periodically and resets.
 *
 * <p>Metrics the producer/follower record (see their call sites):
 *
 * <ul>
 *   <li>{@code forge} — slot start → forged bytes ready (timeliness of our own block);
 *   <li>{@code adopt} — slot start → block adopted into our ChainDb (end-to-end currency of an
 *       inbound block: the producer's network propagation to us plus our fetch+apply);
 *   <li>{@code fetch+apply} — our internal cost: a run's BlockFetch round-trip + validate + apply;
 *   <li>{@code serve} — slot start → we rolled the block forward to a peer (fan-out timeliness).
 * </ul>
 *
 * <p>Thread-safe and allocation-light on the hot path — a handful of atomics per sample, no locks.
 * The window drain is best-effort (a sample straddling the reset may land in either window), which
 * is fine for telemetry.
 */
public final class LatencyStats {

  private static final class Acc {
    final AtomicLong count = new AtomicLong();
    final AtomicLong sumMs = new AtomicLong();
    final AtomicLong minMs = new AtomicLong(Long.MAX_VALUE);
    final AtomicLong maxMs = new AtomicLong(Long.MIN_VALUE);
    final AtomicLong maxSlot = new AtomicLong(-1);
    // Lifetime (never reset by drain): for rare events like forges, the 30s window almost always
    // holds 0-or-1 sample, so an accumulated distribution needs its own non-resetting tally.
    final AtomicLong lifeCount = new AtomicLong();
    final AtomicLong lifeSumMs = new AtomicLong();
    final AtomicLong lifeMinMs = new AtomicLong(Long.MAX_VALUE);
    final AtomicLong lifeMaxMs = new AtomicLong(Long.MIN_VALUE);
  }

  private final Map<String, Acc> metrics = new ConcurrentHashMap<>();
  private final CopyOnWriteArrayList<String> order = new CopyOnWriteArrayList<>(); // stable output

  /**
   * Record one latency sample ({@code ms}) for {@code metric}, tagged with the block {@code slot}.
   */
  public void record(String metric, long ms, long slot) {
    if (ms < 0) {
      ms = 0; // clock skew / a serve before the slot's wall-clock start: clamp, don't skew the avg
    }
    Acc a = metrics.get(metric);
    if (a == null) {
      a = metrics.computeIfAbsent(metric, k -> new Acc());
      // Publish the accumulator before making its name visible to either reporter.
      order.addIfAbsent(metric);
    }
    a.count.incrementAndGet();
    a.sumMs.addAndGet(ms);
    a.minMs.accumulateAndGet(ms, Math::min);
    long prevMax = a.maxMs.getAndAccumulate(ms, Math::max);
    if (ms > prevMax) {
      a.maxSlot.set(slot); // racy under contention, but only the human-readable "@slot" context
    }
    a.lifeCount.incrementAndGet();
    a.lifeSumMs.addAndGet(ms);
    a.lifeMinMs.accumulateAndGet(ms, Math::min);
    a.lifeMaxMs.accumulateAndGet(ms, Math::max);
  }

  /**
   * Format the <em>lifetime</em> (never-reset) distribution of every metric whose name starts with
   * {@code prefix} — for rare events (forges) where the windowed view holds too few samples.
   * Returns {@code ""} when none have fired yet.
   */
  public String formatLifetime(String prefix) {
    StringBuilder sb = new StringBuilder();
    for (String name : order) {
      if (!name.startsWith(prefix)) {
        continue;
      }
      Acc a = metrics.get(name);
      if (a == null) {
        continue;
      }
      long n = a.lifeCount.get();
      if (n == 0) {
        continue;
      }
      if (sb.length() > 0) {
        sb.append("  ");
      }
      sb.append(name)
          .append(" n=")
          .append(n)
          .append(" min=")
          .append(a.lifeMinMs.get())
          .append(" avg=")
          .append(a.lifeSumMs.get() / n)
          .append(" max=")
          .append(a.lifeMaxMs.get())
          .append("ms");
    }
    return sb.toString();
  }

  /** Format the current window and reset it; {@code ""} when no samples were recorded. */
  public String drainAndFormat() {
    StringBuilder sb = new StringBuilder();
    for (String name : order) {
      Acc a = metrics.get(name);
      if (a == null) {
        continue;
      }
      long n = a.count.getAndSet(0);
      long sum = a.sumMs.getAndSet(0);
      long min = a.minMs.getAndSet(Long.MAX_VALUE);
      long max = a.maxMs.getAndSet(Long.MIN_VALUE);
      long maxSlot = a.maxSlot.get();
      if (n == 0) {
        continue;
      }
      if (sb.length() > 0) {
        sb.append("  ");
      }
      sb.append(name)
          .append(" n=")
          .append(n)
          .append(" min=")
          .append(min)
          .append(" avg=")
          .append(sum / n)
          .append(" max=")
          .append(max)
          .append("ms@")
          .append(maxSlot);
    }
    return sb.toString();
  }
}
