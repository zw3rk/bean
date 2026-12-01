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

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Per-phase timers of the snapshot-less boot path, default off: {@code
 * -Dcardano.bean.boot.timers=true}. Each wrapped phase emits one {@code [boot-timers]} line with
 * its wall time, calling-thread CPU time and allocation (pool and background threads are NOT
 * counted — the total is a lower bound), the GC milliseconds collected while it ran, and the heap
 * (used, committed, peak — the peak sums every heap pool's lifetime peak, which peak at different
 * times, so it is an upper bound) plus whole-process RSS before and after.
 *
 * <p>The phases are the large-genesis boot blockers: the genesis read, parse and injection, the
 * off-heap UTxO seed, the ledger-state tracker seed (with the stake-distribution and rewards
 * sub-spans), the parameter build and arm, the epoch-nonce build, and the producer arm. On the
 * workbench large-UTxO legs a
 * producer never armed because the tracker seed never finished; these lines attribute that wall
 * time instead of leaving it in heartbeats.
 *
 * <p>Cost when off: {@link #OFF} (or a disabled global) runs the body behind one volatile read and
 * nothing else. No clock is read and nothing is allocated on that path.
 *
 * <p>Not a passed-down instance: the boot runs once per process, so {@link #global()} arms once
 * from the system property on first use. Tests build their own instance over a fake clock and
 * never touch the global.
 */
public final class BootTimers {

  /** Default off. Armed by a case-insensitive {@code true} ({@link Boolean#getBoolean}). */
  public static final String PROPERTY = "cardano.bean.boot.timers";

  /** The disabled timers: every operation runs the body and emits nothing. */
  public static final BootTimers OFF = new BootTimers(false, null, null, null);

  private static final System.Logger LOG = System.getLogger(BootTimers.class.getName());

  private static volatile BootTimers global;

  private final boolean enabled;
  private final Clock clock;
  private final Consumer<String> out;
  private final Supplier<Long> rssBytes;

  /** A body that may throw, so a wrapped boot stage needs no restructuring. */
  @FunctionalInterface
  public interface Op<T> {
    T run() throws Exception;
  }

  /** The clocks a phase reads. A seam so tests drive exact numbers. */
  interface Clock {
    long wallNanos();

    /** CPU time of the calling thread, or -1 where the JVM cannot tell. */
    long cpuNanos();

    /** Bytes the calling thread has allocated, or -1 where the JVM cannot tell. */
    long allocatedBytes();

    /** Accumulated collection time of every collector of this JVM, in milliseconds. */
    long gcMillis();

    /** Peak heap use the pools report (JVM lifetime), in bytes, or -1 where the JVM cannot tell. */
    long heapPeakBytes();

    /** Heap in use right now, in bytes, or -1 where the JVM cannot tell. */
    long heapUsedBytes();

    /** Heap committed right now, in bytes, or -1 where the JVM cannot tell. */
    long heapCommittedBytes();
  }

  private BootTimers(boolean enabled, Clock clock, Consumer<String> out, Supplier<Long> rssBytes) {
    this.enabled = enabled;
    this.clock = clock;
    this.out = out;
    this.rssBytes = rssBytes;
  }

  /**
   * The process timers: live ones under {@code -Dcardano.bean.boot.timers=true}, {@link #OFF}
   * otherwise. Armed once; later property changes do not re-arm a running boot.
   */
  public static BootTimers global() {
    BootTimers seen = global;
    if (seen == null) {
      synchronized (BootTimers.class) {
        seen = global;
        if (seen == null) {
          seen = fromSystemProperty();
          global = seen;
        }
      }
    }
    return seen;
  }

  /** Live timers over the JVM's own clocks when the property arms them, {@link #OFF} otherwise. */
  static BootTimers fromSystemProperty() {
    if (!Boolean.getBoolean(PROPERTY)) {
      return OFF;
    }
    BootTimers timers =
        new BootTimers(
            true,
            new SystemClock(),
            line -> LOG.log(System.Logger.Level.INFO, line),
            ProcessMemory::residentBytes);
    LOG.log(
        System.Logger.Level.INFO,
        "[boot-timers] on (-D" + PROPERTY + "=true): one line per boot phase with wall / CPU /"
            + " allocated / GC / heap / RSS");
    return timers;
  }

  /** Live timers over the given clock, line sink and RSS reader (tests). */
  static BootTimers enabledForTest(Clock clock, Consumer<String> out, Supplier<Long> rssBytes) {
    return new BootTimers(true, clock, out, rssBytes);
  }

  /**
   * Disabled timers over the given line sink (tests): the body runs, nothing is emitted, and no
   * clock is consulted (null clocks are safe).
   */
  static BootTimers disabledForTest(Consumer<String> out) {
    return new BootTimers(false, null, out, null);
  }

  public boolean enabled() {
    return enabled;
  }

  /**
   * Run {@code body} and attribute its wall time to {@code token}, emitting one line. Off: runs
   * {@code body} and nothing else. A throwing body is recorded as failed and rethrown.
   */
  public <T> T phase(String token, Op<T> body) throws Exception {
    if (!enabled) {
      return body.run();
    }
    long w0 = clock.wallNanos();
    long c0 = clock.cpuNanos();
    long a0 = clock.allocatedBytes();
    long g0 = clock.gcMillis();
    long h0 = clock.heapUsedBytes();
    long r0 = rss();
    try {
      T result = body.run();
      emit(line(token, w0, c0, a0, g0, h0, r0, ""));
      return result;
    } catch (Exception | Error t) {
      emit(line(token, w0, c0, a0, g0, h0, r0, " failed=" + t.getClass().getSimpleName()));
      throw t;
    }
  }

  /**
   * As {@link #phase(String, Op)} for a body that returns nothing. A separate name (not an
   * overload): an expression lambda fits both a value-returning and a void functional interface,
   * so overloads would leave every call site ambiguous.
   */
  public void runPhase(String token, Runnable body) {
    if (!enabled) {
      body.run();
      return;
    }
    long w0 = clock.wallNanos();
    long c0 = clock.cpuNanos();
    long a0 = clock.allocatedBytes();
    long g0 = clock.gcMillis();
    long h0 = clock.heapUsedBytes();
    long r0 = rss();
    try {
      body.run();
    } catch (RuntimeException | Error t) {
      emit(line(token, w0, c0, a0, g0, h0, r0, " failed=" + t.getClass().getSimpleName()));
      throw t;
    }
    emit(line(token, w0, c0, a0, g0, h0, r0, ""));
  }

  private long rss() {
    if (rssBytes == null) {
      return -1;
    }
    try {
      return rssBytes.get();
    } catch (RuntimeException unsupported) {
      return -1;
    }
  }

  private String line(String token, long w0, long c0, long a0, long g0, long h0, long r0,
      String suffix) {
    long w1 = clock.wallNanos();
    long c1 = clock.cpuNanos();
    long a1 = clock.allocatedBytes();
    long g1 = clock.gcMillis();
    long h1 = clock.heapUsedBytes();
    long cm1 = clock.heapCommittedBytes();
    long pk1 = clock.heapPeakBytes();
    long r1 = rss();
    StringBuilder s = new StringBuilder(256);
    s.append("[boot-timers] ").append(token);
    s.append(String.format(Locale.ROOT, " wall=%.3fs", (w1 - w0) / 1e9));
    if (c0 >= 0 && c1 >= 0) {
      s.append(String.format(Locale.ROOT, " cpu=%.3fs", (c1 - c0) / 1e9));
    }
    if (a0 >= 0 && a1 >= 0) {
      s.append(String.format(Locale.ROOT, " alloc=%.1fMB", (a1 - a0) / 1048576.0));
    }
    s.append(String.format(Locale.ROOT, " gc=+%dms", Math.max(0, g1 - g0)));
    s.append(" heap=").append(mib(h0)).append("->").append(mib(h1)).append("MB");
    s.append(" committed=").append(mib(cm1)).append("MB");
    s.append(" peak=").append(mib(pk1)).append("MB");
    s.append(" rss=").append(mib(r0)).append("->").append(mib(r1)).append("MB");
    s.append(suffix);
    return s.toString();
  }

  private static String mib(long bytes) {
    return bytes < 0 ? "n/a" : Long.toString(bytes / 1048576);
  }

  /** A diagnostic line to the line sink. A failing sink never breaks the boot. */
  private void emit(String line) {
    try {
      out.accept(line);
    } catch (RuntimeException ignored) {
      // The line is lost; the boot is not.
    }
  }

  /**
   * The JVM's own clocks. No method throws: where the JVM refuses an answer the reading is -1 (or
   * 0 for the collectors), which the line prints as unknown. See {@link #emit} for why.
   */
  private static final class SystemClock implements Clock {
    private final java.lang.management.ThreadMXBean threads =
        ManagementFactory.getThreadMXBean();
    private final com.sun.management.ThreadMXBean allocation =
        threads instanceof com.sun.management.ThreadMXBean t
                && t.isThreadAllocatedMemorySupported()
                && t.isThreadAllocatedMemoryEnabled()
            ? t
            : null;
    private final boolean cpuSupported =
        threads.isCurrentThreadCpuTimeSupported() && threads.isThreadCpuTimeEnabled();
    private final List<GarbageCollectorMXBean> collectors =
        ManagementFactory.getGarbageCollectorMXBeans();

    @Override
    public long wallNanos() {
      return System.nanoTime();
    }

    @Override
    public long cpuNanos() {
      try {
        return cpuSupported ? threads.getCurrentThreadCpuTime() : -1;
      } catch (RuntimeException unsupported) {
        return -1;
      }
    }

    @Override
    public long allocatedBytes() {
      try {
        return allocation != null ? allocation.getCurrentThreadAllocatedBytes() : -1;
      } catch (RuntimeException unsupported) {
        return -1;
      }
    }

    @Override
    public long gcMillis() {
      try {
        long total = 0;
        for (GarbageCollectorMXBean gc : collectors) {
          total += Math.max(0, gc.getCollectionTime());
        }
        return total;
      } catch (RuntimeException unsupported) {
        return 0;
      }
    }

    @Override
    public long heapPeakBytes() {
      try {
        long total = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
          MemoryUsage peak = pool.getType() == MemoryType.HEAP ? pool.getPeakUsage() : null;
          if (peak != null) {
            total += Math.max(0, peak.getUsed());
          }
        }
        return total;
      } catch (RuntimeException unsupported) {
        return -1;
      }
    }

    @Override
    public long heapUsedBytes() {
      try {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
      } catch (RuntimeException unsupported) {
        return -1;
      }
    }

    @Override
    public long heapCommittedBytes() {
      try {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getCommitted();
      } catch (RuntimeException unsupported) {
        return -1;
      }
    }
  }
}
