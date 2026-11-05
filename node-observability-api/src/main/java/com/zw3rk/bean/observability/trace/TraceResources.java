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
package com.zw3rk.bean.observability.trace;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/**
 * Builds the {@code Resources} payload from JVM plus OS/cgroup series under the same upstream
 * namespace.
 *
 * <p>Upstream {@code Resources} renders {@code kind=ResourceStats} plus the GHC-runtime series
 * {@code CentiCpu, CentiGC, CentiMut, GcsMajor, GcsMinor, Alloc, Live, Heap, RSS, CentiBlkIO,
 * NetRd, NetWr, FsRd, FsWr, Threads}. Bean emits all fifteen keys <em>verbatim</em> — the exact
 * names locli's {@code parsePartialResourceStates} reads (all but {@code Heap}/{@code NetRd}/
 * {@code NetWr}/{@code FsRd}/{@code FsWr} are required, so omitting one drops the whole event)
 * — with the closest JVM/OS observable converted to upstream units:
 *
 * <table>
 * <caption>Upstream GHC series to bean JVM/OS value mapping</caption>
 * <tr><th>Upstream (GHC)</th><th>Bean value</th><th>Note</th></tr>
 * <tr><td>{@code Threads}</td><td>live JVM thread count</td><td>same meaning</td></tr>
 * <tr><td>{@code RSS}</td><td>{@code VmRSS} bytes from {@code /proc/self/status}</td><td>same
 * meaning: process resident bytes; 0 when unreadable</td></tr>
 * <tr><td>{@code Heap}</td><td>committed heap bytes</td><td>same unit (bytes)</td></tr>
 * <tr><td>{@code Live}</td><td>used heap bytes</td><td>approximation: the JVM exposes no
 * last-GC live-bytes figure; used heap is the closest observable</td></tr>
 * <tr><td>{@code CentiCpu}</td><td>process CPU time in centiseconds</td><td>{@code
 * processCpuTime} nanos / 10^7; 0 when the platform bean is unavailable</td></tr>
 * <tr><td>{@code CentiGC}</td><td>cumulative GC wall time in centiseconds</td><td>{@code
 * gcTimeMsTotal} / 10</td></tr>
 * <tr><td>{@code CentiMut}</td><td>{@code CentiCpu - CentiGC}, floored at 0</td><td>the GHC
 * identity (mutator = total minus GC)</td></tr>
 * <tr><td>{@code Alloc}, {@code GcsMajor}, {@code GcsMinor}, {@code CentiBlkIO}, {@code NetRd},
 * {@code NetWr}, {@code FsRd}, {@code FsWr}</td><td>0</td><td>no portable JVM source (no
 * allocation-tick counter, no major/minor split, no block/IO counters); IO stays a deployment
 * concern</td></tr>
 * </table>
 *
 * <p>Unavailable upstream counters are {@code 0}, never {@code -1} and never omitted. {@code -1}
 * is unrepresentable here: locli parses every field as {@code Word64}
 * ({@code parsePartialResourceStates :: Value -> Parser (Resources Word64)}) and aeson rejects
 * negatives for unsigned types ({@code parseBoundedIntegral} fails on underflow), so a single
 * {@code -1} would fail the whole event. Bean-only extras below keep their historic {@code -1}
 * sentinels — locli ignores unknown keys, so those never reach its parser.
 *
 * <p>Bean-only extras ride along under their existing names (never renames of the upstream keys):
 * {@code heapUsedBytes}, {@code heapCommittedBytes}, {@code heapMaxBytes} ({@code -1} when
 * undefined), {@code nonHeapUsedBytes}, {@code threadCount}, {@code daemonThreadCount},
 * {@code processCpuTimeMs} ({@code -1} when unavailable), {@code gcCountTotal}, {@code
 * gcTimeMsTotal}, {@code rssBytes} ({@code -1} when unreadable), plus {@code
 * cgroupMemoryUsageBytes} / {@code cgroupMemoryLimitBytes} (Linux cgroup v1/v2 best-effort,
 * omitted when unreadable — the only omitted keys).
 */
public final class TraceResources {

  private TraceResources() {}

  /** One {@code Resources} event with the current JVM/OS snapshot as its payload. */
  public static TraceEvent snapshot() {
    return TraceEvents.resources(snapshotMap());
  }

  /** The snapshot payload map (kind {@code ResourceStats}). */
  public static Map<String, Object> snapshotMap() {
    MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
    ThreadMXBean threads = ManagementFactory.getThreadMXBean();

    long gcCount = 0;
    long gcTimeMs = 0;
    for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
      long count = gc.getCollectionCount();
      long time = gc.getCollectionTime();
      if (count >= 0) {
        gcCount += count;
      }
      if (time >= 0) {
        gcTimeMs += time;
      }
    }

    long heapUsed = memory.getHeapMemoryUsage().getUsed();
    long heapCommitted = memory.getHeapMemoryUsage().getCommitted();
    long cpuMs = processCpuTimeMs();
    long centiCpu = cpuMs < 0 ? 0L : cpuMs / 10L;
    long centiGc = gcTimeMs / 10L;
    long rss = procResidentBytes(); // -1 when unreadable; clamped for the upstream key below

    Map<String, Object> data = new TreeMap<>();
    data.put("kind", "ResourceStats");
    // Upstream keys verbatim, in upstream units; unavailable counters are 0 (never -1: locli
    // parses Word64 — see the class javadoc).
    data.put("Alloc", 0L);
    data.put("CentiBlkIO", 0L);
    data.put("CentiCpu", centiCpu);
    data.put("CentiGC", centiGc);
    data.put("CentiMut", Math.max(0L, centiCpu - centiGc));
    data.put("FsRd", 0L);
    data.put("FsWr", 0L);
    data.put("GcsMajor", 0L);
    data.put("GcsMinor", 0L);
    data.put("Heap", Math.max(0L, heapCommitted));
    data.put("Live", Math.max(0L, heapUsed));
    data.put("NetRd", 0L);
    data.put("NetWr", 0L);
    data.put("RSS", Math.max(0L, rss));
    data.put("Threads", (long) threads.getThreadCount());
    // Bean-only extras under their historic names (locli ignores unknown keys).
    data.put("heapUsedBytes", heapUsed);
    data.put("heapCommittedBytes", heapCommitted);
    data.put("heapMaxBytes", memory.getHeapMemoryUsage().getMax());
    data.put("nonHeapUsedBytes", memory.getNonHeapMemoryUsage().getUsed());
    data.put("threadCount", (long) threads.getThreadCount());
    data.put("daemonThreadCount", (long) threads.getDaemonThreadCount());
    data.put("processCpuTimeMs", cpuMs);
    data.put("gcCountTotal", gcCount);
    data.put("gcTimeMsTotal", gcTimeMs);
    data.put("rssBytes", rss);
    cgroupMemoryUsageBytes().ifPresent(v -> data.put("cgroupMemoryUsageBytes", v));
    cgroupMemoryLimitBytes().ifPresent(v -> data.put("cgroupMemoryLimitBytes", v));
    return data;
  }

  private static long processCpuTimeMs() {
    try {
      java.lang.management.OperatingSystemMXBean os =
          ManagementFactory.getOperatingSystemMXBean();
      if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
        long nanos = sun.getProcessCpuTime();
        return nanos < 0 ? -1L : nanos / 1_000_000L;
      }
      return -1L;
    } catch (Exception e) {
      return -1L;
    }
  }

  /** Resident set size from {@code /proc/self/status} ({@code VmRSS}); -1 when unreadable. */
  private static long procResidentBytes() {
    try {
      for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
        if (line.startsWith("VmRSS:")) {
          String[] parts = line.trim().split("\\s+");
          return Long.parseLong(parts[1]) * 1024L;
        }
      }
      return -1L;
    } catch (Exception e) {
      return -1L;
    }
  }

  private static java.util.OptionalLong cgroupMemoryUsageBytes() {
    Long v2 = readFirstLong(Path.of("/sys/fs/cgroup/memory.current"));
    if (v2 != null) {
      return java.util.OptionalLong.of(v2);
    }
    Long v1 = readFirstLong(Path.of("/sys/fs/cgroup/memory/memory.usage_in_bytes"));
    return v1 == null ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(v1);
  }

  private static java.util.OptionalLong cgroupMemoryLimitBytes() {
    Long v2 = readFirstLong(Path.of("/sys/fs/cgroup/memory.max"));
    if (v2 != null) {
      return java.util.OptionalLong.of(v2);
    }
    Long v1 = readFirstLong(Path.of("/sys/fs/cgroup/memory/memory.limit_in_bytes"));
    return v1 == null ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(v1);
  }

  private static Long readFirstLong(Path file) {
    try {
      String text = Files.readString(file).trim();
      if (text.equals("max")) {
        return -1L;
      }
      return Long.parseLong(text.split("\\s+")[0]);
    } catch (Exception e) {
      return null;
    }
  }
}
