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
package com.zw3rk.bean.ledger.conway;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Default-off, thread-confined work counters and inclusive phase timers for validation probes.
 *
 * <p>The gate is a {@code static final} read once from {@code cardano.bean.validationCostProbe} at
 * class initialisation. With the property unset the hot path ({@code AssetId.equals} / {@code
 * hashCode}) pays nothing: C2 folds the check away, including the volatile session read. A session
 * records only when the JVM was started with {@code -Dcardano.bean.validationCostProbe=true}.
 */
public final class ValidationCostProbe {
  public enum Work {
    RAW_LOOKUP,
    OUTPUT_DECODE,
    PHASE1,
    PHASE2,
    STATE_APPLY,
    ASSET_HASH,
    ASSET_EQUAL,
    ASSET_COMPARE,
    ASSET_COPY
  }

  private static final ThreadLocal<Session> CURRENT = new ThreadLocal<>();
  private static final AtomicInteger ACTIVE = new AtomicInteger();

  /** {@code -Dcardano.bean.validationCostProbe=true} at JVM start. Folded when false. */
  private static final boolean ENABLED =
      Boolean.parseBoolean(System.getProperty("cardano.bean.validationCostProbe", "false"));

  private ValidationCostProbe() {}

  /** Whether this JVM was started with the probe enabled. */
  public static boolean enabled() {
    return ENABLED;
  }

  /** Begin an independent measurement on the current thread. Sessions cannot be nested. */
  public static Session begin() {
    if (CURRENT.get() != null) throw new IllegalStateException("validation probe already active");
    Session session = new Session(Thread.currentThread());
    CURRENT.set(session);
    if (ENABLED) {
      ACTIVE.incrementAndGet();
    }
    return session;
  }

  /** Return a timer token; zero when this thread is not being measured. */
  public static long startTimer() {
    if (!ENABLED || ACTIVE.get() == 0 || CURRENT.get() == null) return 0;
    return System.nanoTime();
  }

  /** Attribute an inclusive timer and one operation to this thread's session. */
  public static void endTimer(Work work, long started) {
    if (!ENABLED || started == 0) return;
    Session session = CURRENT.get();
    if (session != null) {
      session.nanos.merge(work, System.nanoTime() - started, Long::sum);
      session.counts.merge(work, 1L, Long::sum);
    }
  }

  /** Count a single operation without starting a timer. */
  public static void count(Work work) {
    if (!ENABLED || ACTIVE.get() == 0) return;
    Session session = CURRENT.get();
    if (session != null) session.counts.merge(work, 1L, Long::sum);
  }

  /** A session belongs to its starting thread and may be closed once. */
  public static final class Session implements AutoCloseable {
    private final Thread owner;
    private final EnumMap<Work, Long> counts = new EnumMap<>(Work.class);
    private final EnumMap<Work, Long> nanos = new EnumMap<>(Work.class);
    private boolean closed;

    private Session(Thread owner) {
      this.owner = owner;
    }

    public Map<Work, Long> counts() {
      return Map.copyOf(counts);
    }

    public Map<Work, Long> nanos() {
      return Map.copyOf(nanos);
    }

    @Override
    public void close() {
      if (Thread.currentThread() != owner || closed || CURRENT.get() != this)
        throw new IllegalStateException("invalid validation probe close");
      closed = true;
      CURRENT.remove();
      if (ENABLED) {
        ACTIVE.decrementAndGet();
      }
    }
  }
}
