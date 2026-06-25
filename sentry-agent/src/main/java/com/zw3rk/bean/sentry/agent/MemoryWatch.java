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

  private static final int PRESSURE_FRACTION_PERCENT = 85; // old-gen heap pressure
  // Process RSS vs the memory limit. NOT 90%: on a fly microVM the kernel OOM-kills the JVM when
  // its
  // *anon* RSS is only ~73% of MemTotal (page cache + the fly init + the raw-TCP proxies consume
  // the
  // rest), so a 90% trip never fires before the wall (proven: ord died at java-rss 152 / MemTotal
  // 207
  // with no dump). Fire at 65% with a faster poll so the NMT/histogram dump lands BEFORE the kill.
  private static final int RSS_PRESSURE_PERCENT = 65;
  private static final long RSS_POLL_MILLIS = 10_000;
  private static final long HISTOGRAM_THROTTLE_NANOS = 60_000_000_000L; // ≤ 1 dump / minute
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
            onPressure("heap");
          }
        },
        null,
        null);
    // The heap threshold above only catches a HEAP OOM. On a small box the more likely OOM is RSS
    // breaching the memory limit (off-heap: metaspace/threads/native/direct) → a silent kernel
    // OOM-kill with NO heap pressure. Poll RSS vs the limit to catch that precursor too.
    //
    // The limit is the cgroup memory.max where present, but on a fly.io Firecracker **microVM** the
    // in-guest cgroup is unconstrained (memory.max = "max"): the RAM cap lives at the hypervisor,
    // so
    // the guest only sees it as /proc/meminfo MemTotal. Without the fallback the watcher never
    // armed
    // there — exactly the blind kernel-OOM we saw on iad (no NMT dump before exit 137). Fall back
    // to
    // MemTotal so the on-pressure NMT/histogram dump fires before the wall on a microVM too.
    long limit = effectiveMemoryLimitBytes();
    if (limit > 0) {
      Thread.ofVirtual().name("sentry-rss-watch").start(() -> rssWatchLoop(limit));
    }
  }

  private void rssWatchLoop(long cgroupMaxBytes) {
    long threshold = cgroupMaxBytes / 100 * RSS_PRESSURE_PERCENT;
    while (true) {
      try {
        Thread.sleep(RSS_POLL_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      long rssKb = parseVmRssKb(readProcSelfStatus());
      if (rssKb > 0 && (rssKb << 10) >= threshold) {
        onPressure("rss");
      }
    }
  }

  private void onPressure(String reason) {
    long now = System.nanoTime();
    long last = lastHistogramNanos.get();
    if (now - last < HISTOGRAM_THROTTLE_NANOS || !lastHistogramNanos.compareAndSet(last, now)) {
      return; // throttled — one dump per minute is plenty to characterise a leak
    }
    System.err.println(
        "🛑 sentry: MEMORY PRESSURE [" + reason + "] (" + summary() + ") — top retained classes:");
    for (String row : topHistogram(liveClassHistogram(), HISTOGRAM_TOP_ROWS)) {
      System.err.println("    " + row);
    }
    // Off-heap breakdown (needs -XX:NativeMemoryTracking) — the only way to see an RSS leak that
    // the
    // heap histogram is blind to: metaspace / thread / code / GC / internal / direct buffers.
    System.err.println("🛑 sentry: native memory (NMT):");
    for (String row : nativeMemorySummary().split("\n")) {
      String t = row.strip();
      if (t.startsWith("-") || t.startsWith("Total")) {
        System.err.println("    " + t);
      }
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

  static String readProcSelfStatus() {
    try {
      return java.nio.file.Files.readString(java.nio.file.Path.of("/proc/self/status"));
    } catch (Exception notLinux) {
      return "";
    }
  }

  /** The cgroup memory limit in bytes (v2 then v1); {@code -1} if unknown or unlimited. */
  static long cgroupMemoryLimitBytes() {
    long v2 = parseCgroupMax(readFile("/sys/fs/cgroup/memory.max"));
    if (v2 > 0) {
      return v2;
    }
    return parseCgroupMax(readFile("/sys/fs/cgroup/memory/memory.limit_in_bytes"));
  }

  /**
   * The memory ceiling the RSS watcher polls against: the cgroup limit if one is set, else (a fly
   * Firecracker microVM, where the guest cgroup is unconstrained) the VM's {@code /proc/meminfo}
   * MemTotal. {@code -1} only if neither is knowable.
   */
  static long effectiveMemoryLimitBytes() {
    return pickLimit(cgroupMemoryLimitBytes(), memTotalBytes());
  }

  /** The cgroup limit when set (&gt; 0), otherwise the host/VM MemTotal — pure, for tests. */
  static long pickLimit(long cgroupBytes, long memTotalBytes) {
    return cgroupBytes > 0 ? cgroupBytes : memTotalBytes;
  }

  /** Total RAM the kernel reports in {@code /proc/meminfo}, in bytes; {@code -1} if absent. */
  static long memTotalBytes() {
    long kb = parseMemTotalKb(readFile("/proc/meminfo"));
    return kb > 0 ? kb << 10 : -1;
  }

  /** Parse {@code MemTotal} (kB) from {@code /proc/meminfo} content; {@code -1} if absent. */
  static long parseMemTotalKb(String meminfo) {
    for (String line : meminfo.split("\n")) {
      if (line.startsWith("MemTotal:")) {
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

  /** Parse a cgroup limit file: {@code "max"} (unlimited) or a huge sentinel ⇒ {@code -1}. */
  static long parseCgroupMax(String content) {
    String t = content.strip();
    if (t.isEmpty() || t.equals("max")) {
      return -1;
    }
    try {
      long v = Long.parseLong(t);
      // cgroup "unlimited" v1 sentinel is a near-Long.MAX value; treat anything ≥ 1 TiB as
      // unlimited.
      return (v <= 0 || v >= (1L << 40)) ? -1 : v;
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  // NMT summary via the DiagnosticCommand MBean (only populated with -XX:NativeMemoryTracking).
  private static String nativeMemorySummary() {
    try {
      Object result =
          ManagementFactory.getPlatformMBeanServer()
              .invoke(
                  new ObjectName("com.sun.management:type=DiagnosticCommand"),
                  "vmNativeMemory",
                  new Object[] {new String[] {"summary"}},
                  new String[] {String[].class.getName()});
      return String.valueOf(result);
    } catch (Exception e) {
      return "(NMT unavailable — add -XX:NativeMemoryTracking=summary: " + e + ")";
    }
  }

  private static String readFile(String path) {
    try {
      return java.nio.file.Files.readString(java.nio.file.Path.of(path));
    } catch (Exception e) {
      return "";
    }
  }
}
