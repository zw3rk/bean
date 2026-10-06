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
package com.zw3rk.bean.node.mithril.history;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Per-phase wall-clock timers of the history backfill (performance rule: instrument first). Default
 * OFF: {@link #fromProperties()} returns the shared no-op instance unless {@value #PROPERTY} is
 * {@code true}; a disabled timer costs one branch per call and prints nothing. The key is the same
 * one {@code MithrilMetrics} documents for the node's Mithril phase timers.
 *
 * <p>Phases are summed over every thread that reports them. With parallel fetch {@link
 * Phase#DOWNLOAD_UNPACK} therefore adds up the time of all fetch threads (it can exceed the elapsed
 * time), while {@link Phase#FETCH_WAIT} is only the time the single consuming thread sat waiting
 * for the next chunk (its share of the elapsed time). {@link Phase#STORE_DURABILITY} is a subset of
 * {@link Phase#RANGE_APPEND}.
 *
 * <p>Progress lines carry the MARGINAL rate between two samples, never a cumulative counter divided
 * by the whole run.
 */
public final class BackfillTimers {

  /** System property that turns the timers on (default off). */
  public static final String PROPERTY = "cardano.bean.mithril.metrics.timers.enabled";

  /** The phases of one chunk's life, in pipeline order. */
  public enum Phase {
    /** One-off: the digest-list certification (certificate chain to the genesis key). */
    CERTIFY("digest list certification (one-off, inside the first fetch)"),
    /** The consumer waiting for the next chunk's trio from the source. */
    FETCH_WAIT("fetch wait (consumer blocked on the source)"),
    /** HTTP download plus tar.zst unpack plus reading the three files (all fetch threads). */
    DOWNLOAD_UNPACK("download + unpack (summed over fetch threads)"),
    /** SHA-256 of the three files and the digest-list comparison. */
    SHA256_VERIFY("SHA-256 verify"),
    /** Block decode: CBOR walk, header hash, tx hashes, hash-chain link check. */
    DECODE("block decode + chain link"),
    /** Rebuilding .chunk/.primary/.secondary from the decoded blocks and comparing. */
    RECONSTRUCT("index reconstruction + compare"),
    /** Folding blocks into ranges and appending closed ranges to the store. */
    RANGE_APPEND("range append (includes store durability)"),
    /** The once-per-chunk durable commit of the range store (batch mode; zero per-append). */
    RANGE_COMMIT("range store commit (batch mode)"),
    /** Time inside the store's force / checkpoint write, rename and directory sync. */
    STORE_DURABILITY("  of which store durability (fsync)"),
    /** Digest cache append (three forces per chunk). */
    DIGEST_APPEND("digest cache append"),
    /** Cursor save. */
    CURSOR_SAVE("cursor save");

    final String label;

    Phase(String label) {
      this.label = label;
    }
  }

  private static final BackfillTimers DISABLED = new BackfillTimers(false);

  private final boolean enabled;
  private final Map<Phase, LongAdder> nanos = new EnumMap<>(Phase.class);

  // Progress sample (consumer thread only).
  private long lastSampleNanos;
  private long lastSampleChunks;

  private BackfillTimers(boolean enabled) {
    this.enabled = enabled;
    for (Phase p : Phase.values()) {
      nanos.put(p, new LongAdder());
    }
  }

  /** The timers the system properties ask for: enabled only when {@value #PROPERTY} is true. */
  public static BackfillTimers fromProperties() {
    return Boolean.getBoolean(PROPERTY) ? new BackfillTimers(true) : DISABLED;
  }

  /** An enabled instance, for tests. */
  static BackfillTimers enabled() {
    return new BackfillTimers(true);
  }

  /** The shared disabled instance. */
  public static BackfillTimers disabled() {
    return DISABLED;
  }

  public boolean isEnabled() {
    return enabled;
  }

  /** A start mark for {@link #stop}; 0 when disabled. */
  public long start() {
    return enabled ? System.nanoTime() : 0L;
  }

  /** Charge the time since {@code startMark} to {@code phase}. */
  public void stop(Phase phase, long startMark) {
    if (enabled) {
      nanos.get(phase).add(System.nanoTime() - startMark);
    }
  }

  /** Charge an externally measured duration. */
  public void add(Phase phase, long durationNanos) {
    if (enabled) {
      nanos.get(phase).add(durationNanos);
    }
  }

  long nanos(Phase phase) {
    return nanos.get(phase).sum();
  }

  /**
   * Charge the store's durability time: the difference between two readings of its running total.
   */
  public void chargeDurability(LongSupplier storeDurabilityNanos, long before) {
    if (enabled) {
      add(Phase.STORE_DURABILITY, storeDurabilityNanos.getAsLong() - before);
    }
  }

  /**
   * A progress line if timers are on and at least {@code minIntervalNanos} passed since the last
   * one (the first call only takes the first sample). The rate is the marginal chunks/s since the
   * previous sample.
   */
  public void progress(
      Consumer<String> sink,
      long minIntervalNanos,
      long chunkNo,
      long chunksDone,
      long blocks,
      long bytes) {
    if (!enabled) {
      return;
    }
    long now = System.nanoTime();
    if (lastSampleNanos == 0) {
      lastSampleNanos = now;
      lastSampleChunks = chunksDone;
      return;
    }
    long dt = now - lastSampleNanos;
    if (dt < minIntervalNanos) {
      return;
    }
    double rate = (chunksDone - lastSampleChunks) / (dt / 1_000_000_000.0);
    lastSampleNanos = now;
    lastSampleChunks = chunksDone;
    sink.accept(
        String.format(
            "progress: chunk=%d chunksDone=%d blocks=%d bytes=%d marginal=%.3f chunks/s (last"
                + " %.0f s)",
            chunkNo, chunksDone, blocks, bytes, rate, dt / 1_000_000_000.0));
  }

  /** {@code delegate}, charging every fetch to {@link Phase#DOWNLOAD_UNPACK}; itself when off. */
  public ImmutableChunkSource timed(ImmutableChunkSource delegate) {
    if (!enabled) {
      return delegate;
    }
    return chunkNo -> {
      long mark = start();
      try {
        return delegate.fetch(chunkNo);
      } finally {
        stop(Phase.DOWNLOAD_UNPACK, mark);
      }
    };
  }

  /** The per-phase table for the final summary; empty when disabled. */
  public String summary() {
    if (!enabled) {
      return "";
    }
    StringBuilder sb = new StringBuilder("phase timers (seconds):\n");
    for (Phase p : Phase.values()) {
      sb.append(String.format("  %-52s %10.2f%n", p.label, nanos.get(p).sum() / 1e9));
    }
    return sb.toString();
  }
}
