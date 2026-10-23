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
package com.zw3rk.bean.network.protocols;

import java.time.Duration;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The single observer every peer protocol violation is emitted through, so adversarial behaviour is
 * attributable (logged with the peer's identity) and tallied per type (so an operator can de-peer).
 *
 * <p>Wired the way the codebase wires its other observers (e.g. {@code DiffusionObserver}): an
 * interface with a {@link #NOOP} default, passed by constructor / parameter injection rather than a
 * mutable global. Implementations are called concurrently from the many peer-serving virtual
 * threads, so they <b>must be thread-safe</b>.
 *
 * <p>The default {@link #shared()} instance is the one production path: it counts and emits the
 * canonical {@code [violation] …} line to stderr. It is a {@code static final} reference to an
 * immutable, internally-thread-safe object — not mutable global state.
 */
public interface ProtocolViolationLog {

  // Interface fields are implicitly public static final (an explicit `private` modifier is not
  // permitted here).
  System.Logger LOG = System.getLogger(ProtocolViolationLog.class.getName());

  /** Record one violation. Must be thread-safe (called from many peer-serving virtual threads). */
  void record(ProtocolViolation violation);

  /** How many violations of {@code type} have been recorded so far. */
  long count(ProtocolViolationType type);

  /** Total violations recorded across all types. */
  long total();

  /** A sink that records nothing and counts nothing — the safe default to wire everywhere. */
  ProtocolViolationLog NOOP =
      new ProtocolViolationLog() {
        @Override
        public void record(ProtocolViolation violation) {}

        @Override
        public long count(ProtocolViolationType type) {
          return 0;
        }

        @Override
        public long total() {
          return 0;
        }
      };

  /**
   * The process-wide default: counts every violation and emits the canonical {@code [violation] …}
   * line to stderr, aggregated (first per type per minute + summaries) — the production sink the
   * static {@link Responders#endOnViolation} path uses. A {@code static final} reference to a
   * thread-safe object (not mutable global state).
   */
  static ProtocolViolationLog shared() {
    return Shared.INSTANCE;
  }

  /**
   * A fresh counting log that hands each recorded violation to {@code emitter} (for tests, or for a
   * caller that wants its own emission policy). Per-type counts are accumulated thread-safely.
   */
  static ProtocolViolationLog counting(Consumer<ProtocolViolation> emitter) {
    return new Counting(emitter);
  }

  /**
   * A fresh counting log that aggregates emission (NET-4): the first violation of each type in a
   * window is emitted immediately, repeats are counted but not emitted, and a summary line per type
   * is emitted when the next window starts. Counts ({@link #count}, {@link #total}) stay exact —
   * only log <em>lines</em> are bounded.
   *
   * @param emitter where emitted lines (firsts and summaries) go
   * @param summaryInterval how often a repeat burst earns at most one summary line per type
   * @param nanoTime the clock (tests inject a manual one)
   */
  static ProtocolViolationLog throttled(
      Consumer<ProtocolViolation> emitter, Duration summaryInterval, LongSupplier nanoTime) {
    return new Throttled(emitter, summaryInterval, nanoTime);
  }

  /**
   * Counting + emitting implementation. Per-type tallies live in an {@link EnumMap} of {@link
   * LongAdder}s — pre-populated so the map is never mutated after construction (only the adders
   * are), making it safe to read from any thread without synchronization. The {@code emitter} runs
   * per record (the {@link #shared()} instance prints the canonical line).
   */
  final class Counting implements ProtocolViolationLog {
    private final Map<ProtocolViolationType, LongAdder> counts =
        new EnumMap<>(ProtocolViolationType.class);
    private final Consumer<ProtocolViolation> emitter;

    Counting(Consumer<ProtocolViolation> emitter) {
      this.emitter = emitter;
      for (ProtocolViolationType t : ProtocolViolationType.values()) {
        counts.put(t, new LongAdder());
      }
    }

    @Override
    public void record(ProtocolViolation violation) {
      counts.get(violation.type()).increment();
      emitter.accept(violation);
    }

    @Override
    public long count(ProtocolViolationType type) {
      return counts.get(type).sum();
    }

    @Override
    public long total() {
      long sum = 0;
      for (LongAdder a : counts.values()) {
        sum += a.sum();
      }
      return sum;
    }
  }

  /**
   * Counting + aggregating implementation (NET-4). Post-handshake mini-protocol violations used to
   * emit one {@code WARNING} line per violation with no rate limit, so a connect-handshake-violate
   * loop from one peer produced unbounded log output; pre-handshake refusals already aggregate
   * ({@code RelayServer} N-ACCLOG). Now the first violation of each type per window still logs
   * immediately (the operator sees a new condition at once), repeats are only counted, and the next
   * window opens with one summary line per repeated type. Per-source attribution is bounded: the
   * suppressed table is FIFO-capped, like the refusal table.
   */
  final class Throttled implements ProtocolViolationLog {
    /** Suppressed repeats tracked per (type, peer); FIFO-capped so one peer cannot grow it. */
    private record SuppressedKey(ProtocolViolationType type, String peer) {}

    private static final int MAX_SUPPRESSED_SOURCES = 512;

    private final Consumer<ProtocolViolation> emitter;
    private final long summaryIntervalNanos;
    private final LongSupplier nanoTime;
    private final Map<ProtocolViolationType, LongAdder> counts =
        new EnumMap<>(ProtocolViolationType.class);
    // Guarded by this: window state + the bounded suppressed table.
    private final Map<SuppressedKey, Long> suppressed =
        new LinkedHashMap<>() {
          @Override
          protected boolean removeEldestEntry(Map.Entry<SuppressedKey, Long> eldest) {
            return size() > MAX_SUPPRESSED_SOURCES;
          }
        };
    private final Map<ProtocolViolationType, Boolean> loggedThisWindow =
        new EnumMap<>(ProtocolViolationType.class);
    private long windowStartNanos;

    Throttled(
        Consumer<ProtocolViolation> emitter, Duration summaryInterval, LongSupplier nanoTime) {
      this.emitter = emitter;
      this.summaryIntervalNanos = Math.max(1L, summaryInterval.toNanos());
      this.nanoTime = nanoTime;
      for (ProtocolViolationType t : ProtocolViolationType.values()) {
        counts.put(t, new LongAdder());
      }
      this.windowStartNanos = nanoTime.getAsLong();
    }

    @Override
    public void record(ProtocolViolation violation) {
      counts.get(violation.type()).increment();
      ProtocolViolation toEmit = null;
      java.util.List<ProtocolViolation> summaries = null;
      synchronized (this) {
        long now = nanoTime.getAsLong();
        if (now - windowStartNanos >= summaryIntervalNanos) {
          summaries = drainSummariesLocked();
          windowStartNanos = now;
          loggedThisWindow.clear();
        }
        if (loggedThisWindow.containsKey(violation.type())) {
          suppressed.merge(new SuppressedKey(violation.type(), violation.peer()), 1L, Long::sum);
        } else {
          loggedThisWindow.put(violation.type(), Boolean.TRUE);
          toEmit = violation;
        }
      }
      if (summaries != null) {
        for (ProtocolViolation summary : summaries) {
          emitter.accept(summary);
        }
      }
      if (toEmit != null) {
        emitter.accept(toEmit);
      }
    }

    /**
     * Caller holds the monitor. Turns the suppressed table into one line per type and clears it.
     */
    private java.util.List<ProtocolViolation> drainSummariesLocked() {
      Map<ProtocolViolationType, Long> perType = new EnumMap<>(ProtocolViolationType.class);
      Map<ProtocolViolationType, java.util.Set<String>> peers =
          new EnumMap<>(ProtocolViolationType.class);
      for (Map.Entry<SuppressedKey, Long> e : suppressed.entrySet()) {
        perType.merge(e.getKey().type(), e.getValue(), Long::sum);
        peers
            .computeIfAbsent(e.getKey().type(), t -> new java.util.HashSet<>())
            .add(e.getKey().peer());
      }
      suppressed.clear();
      java.util.List<ProtocolViolation> out = new java.util.ArrayList<>(perType.size());
      for (Map.Entry<ProtocolViolationType, Long> e : perType.entrySet()) {
        int sources = peers.getOrDefault(e.getKey(), java.util.Set.of()).size();
        out.add(
            new ProtocolViolation(
                "<aggregate>",
                e.getKey(),
                "suppressed "
                    + e.getValue()
                    + " repeat(s) from "
                    + sources
                    + " peer(s) in the last window; counts kept"));
      }
      return out;
    }

    @Override
    public long count(ProtocolViolationType type) {
      return counts.get(type).sum();
    }

    @Override
    public long total() {
      long sum = 0;
      for (LongAdder a : counts.values()) {
        sum += a.sum();
      }
      return sum;
    }
  }

  /** Lazy holder for the process-wide stderr-emitting counting log (initialization-on-demand). */
  final class Shared {
    private Shared() {}

    static final ProtocolViolationLog INSTANCE =
        new Throttled(
            v -> ProtocolViolationLog.LOG.log(System.Logger.Level.WARNING, v.logLine()),
            Duration.ofMinutes(1),
            System::nanoTime);
  }
}
