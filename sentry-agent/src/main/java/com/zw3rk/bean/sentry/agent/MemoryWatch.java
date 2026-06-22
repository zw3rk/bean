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
package com.zw3rk.bean.sentry.agent;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryNotificationInfo;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import javax.management.NotificationEmitter;
import javax.management.ObjectName;

/**
 * OOM diagnostics for the sentry, designed for an <b>ephemeral</b> 256 MB fly machine where a heap
 * dump cannot survive the OOM-restart — so everything goes to <b>stderr</b> (and thus {@code fly
 * logs}, which persists). Two signals:
 *
 * <ul>
 *   <li>{@link #summary()} — a compact {@code heap=/rss=/threads=} token for the heartbeat, so the
 *       <em>trend</em> toward an OOM is visible every beat (heap-only growth ⇒ a heap leak;
 *       RSS/thread growth without heap ⇒ off-heap / native / virtual-thread accumulation).
 *   <li>{@link #start()} — a collection-usage-threshold listener on the old generation; when a GC
 *       leaves the old gen above {@value #PRESSURE_FRACTION_PERCENT}% it logs a (throttled) live
 *       class histogram — the retained set just before the wall, naming the culprit.
 * </ul>
 */
public final class MemoryWatch {

  private static final int PRESSURE_FRACTION_PERCENT = 85;
  private static final long HISTOGRAM_THROTTLE_NANOS = 60_000_000_000L; // ≤ 1 histogram / minute
  private static final int HISTOGRAM_TOP_ROWS = 25;

  private final AtomicLong lastHistogramNanos = new AtomicLong(Long.MIN_VALUE);

  /** A compact memory token for the heartbeat: {@code heap=used/maxMiB rss=NMiB threads=N}. */
  public static String summary() {
    MemoryUsage h = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
    long rssKb = parseVmRssKb(readProcSelfStatus());
    int threads = ManagementFactory.getThreadMXBean().getThreadCount();
    return "heap="
        + (h.getUsed() >> 20)
        + "/"
        + (h.getMax() >> 20)
        + "MiB rss="
        + (rssKb < 0 ? "?" : Long.toString(rssKb >> 10))
        + "MiB threads="
        + threads;
  }

  /**
   * Arm the memory-pressure histogram. Idempotent-ish (safe to call once at startup); a no-op on a
   * JVM whose old-gen pool does not support a collection-usage threshold.
   */
  public void start() {
    MemoryPoolMXBean oldGen = oldGenPool();
    if (oldGen == null) {
      return;
    }
    long max = oldGen.getUsage().getMax();
    if (max <= 0) {
      return;
    }
    oldGen.setCollectionUsageThreshold(max / 100 * PRESSURE_FRACTION_PERCENT);
    NotificationEmitter emitter = (NotificationEmitter) ManagementFactory.getMemoryMXBean();
    emitter.addNotificationListener(
        (notification, handback) -> {
          if (MemoryNotificationInfo.MEMORY_COLLECTION_THRESHOLD_EXCEEDED.equals(
              notification.getType())) {
            onPressure();
          }
        },
        null,
        null);
  }

  private void onPressure() {
    long now = System.nanoTime();
    long last = lastHistogramNanos.get();
    if (now - last < HISTOGRAM_THROTTLE_NANOS || !lastHistogramNanos.compareAndSet(last, now)) {
      return; // throttled — one histogram per minute is plenty to characterise a leak
    }
    System.err.println("🛑 sentry: MEMORY PRESSURE (" + summary() + ") — top retained classes:");
    for (String row : topHistogram(liveClassHistogram(), HISTOGRAM_TOP_ROWS)) {
      System.err.println("    " + row);
    }
  }

  /** The biggest-{@code n} class rows of a {@code jcmd GC.class_histogram} dump, plus its Total. */
  static List<String> topHistogram(String raw, int n) {
    List<String> out = new ArrayList<>();
    for (String line : raw.split("\n")) {
      String row = line.strip();
      if (row.isEmpty()) {
        continue;
      }
      if (row.startsWith("Total")) {
        out.add(row);
        break;
      }
      // jcmd data rows are "  <rank>:  <#instances>  <#bytes>  <class>" — already ordered by bytes.
      if (!row.isEmpty() && Character.isDigit(row.charAt(0)) && row.indexOf(':') > 0) {
        if (out.size() < n) {
          out.add(row);
        }
      }
    }
    return out;
  }

  /** Parse {@code VmRSS} (kB) from {@code /proc/self/status} content; {@code -1} if absent. */
  static long parseVmRssKb(String procStatus) {
    for (String line : procStatus.split("\n")) {
      if (line.startsWith("VmRSS:")) {
        String[] parts = line.trim().split("\\s+");
        if (parts.length >= 2) {
          try {
            return Long.parseLong(parts[1]);
          } catch (NumberFormatException ignore) {
            return -1;
          }
        }
      }
    }
    return -1;
  }

  // Invoke jcmd GC.class_histogram in-process via the DiagnosticCommand MBean (a live, post-GC
  // histogram — the retained set, not garbage). Best-effort: any failure becomes a one-line note.
  private static String liveClassHistogram() {
    try {
      Object result =
          ManagementFactory.getPlatformMBeanServer()
              .invoke(
                  new ObjectName("com.sun.management:type=DiagnosticCommand"),
                  "gcClassHistogram",
                  new Object[] {new String[0]},
                  new String[] {String[].class.getName()});
      return String.valueOf(result);
    } catch (Exception e) {
      return "(class histogram unavailable: " + e + ")";
    }
  }

  private static MemoryPoolMXBean oldGenPool() {
    MemoryPoolMXBean fallback = null;
    for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
      if (pool.getType() == MemoryType.HEAP && pool.isCollectionUsageThresholdSupported()) {
        String name = pool.getName().toLowerCase(java.util.Locale.ROOT);
        if (name.contains("old") || name.contains("tenured")) {
          return pool; // SerialGC "Tenured Gen" / G1 "G1 Old Gen"
        }
        fallback = pool;
      }
    }
    return fallback;
  }

  private static String readProcSelfStatus() {
    try {
      return java.nio.file.Files.readString(java.nio.file.Path.of("/proc/self/status"));
    } catch (Exception notLinux) {
      return "";
    }
  }
}
