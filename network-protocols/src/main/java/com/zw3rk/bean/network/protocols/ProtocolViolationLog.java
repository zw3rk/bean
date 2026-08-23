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

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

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
   * The process-wide default: counts and emits the canonical {@code [violation] …} line to stderr —
   * the production sink the static {@link Responders#endOnViolation} path uses. A {@code static
   * final} reference to a thread-safe object (not mutable global state).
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
   * Counting + emitting implementation. Per-type tallies live in an {@link EnumMap} of {@link
   * LongAdder}s — pre-populated so the map is never mutated after construction (only the adders
   * are), making it safe to read from any thread without synchronization. The {@code emitter}
   * runs per record (the {@link #shared()} instance prints the canonical line).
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

  /** Lazy holder for the process-wide stderr-emitting counting log (initialization-on-demand). */
  final class Shared {
    private Shared() {}

    static final ProtocolViolationLog INSTANCE =
        new Counting(v -> ProtocolViolationLog.LOG.log(System.Logger.Level.WARNING, v.logLine()));
  }
}
