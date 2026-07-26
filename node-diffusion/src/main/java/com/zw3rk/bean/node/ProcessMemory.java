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

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * This process's own memory figures — for the off-heap-UTxO footprint soak (ADR-0022). A process is
 * always permitted to read <i>its own</i> memory, so this works where external tools do not:
 * hardened macOS blocks {@code ps -o rss} ("requires entitlement") and {@code jcmd} attach for
 * another process, but {@code proc_pid_rusage(getpid(), …)} on ourselves is fine; Linux reads
 * {@code /proc/self/status}. The node logs a {@code 📊 mem: …} line periodically so the soak's RSS
 * curve is captured box-independently, with no entitlement and no JVM attach.
 *
 * <ul>
 *   <li><b>heap_used / heap_committed</b> — the GC-relevant figure (pure {@link ManagementFactory},
 *       no native call). The off-heap design's headline: this stays bounded as the UTxO grows.
 *   <li><b>rss</b> (resident set) and <b>footprint</b> (macOS phys footprint) — the whole-process
 *       size, which <i>includes</i> the mmap'd UTxO runs (the off-heap data we deliberately keep
 *       out of the heap).
 * </ul>
 *
 * Every accessor is fail-safe: it returns {@code -1} (never throws) if the figure is unavailable on
 * this platform, so logging it can never break the node.
 */
public final class ProcessMemory {

  private ProcessMemory() {}

  private static final String OS = System.getProperty("os.name", "").toLowerCase();
  private static final boolean DARWIN = OS.contains("mac") || OS.contains("darwin");
  private static final boolean LINUX = OS.contains("linux");

  // macOS: int proc_pid_rusage(int pid, int flavor, rusage_info_t *buffer). RUSAGE_INFO_V2's struct
  // is uint8 uuid[16] then a run of uint64s; ri_resident_size is the 7th uint64 (offset 64) and
  // ri_phys_footprint the 8th (offset 72). The struct is a couple hundred bytes — 512 is ample.
  private static final int RUSAGE_INFO_V2 = 2;
  private static final long OFF_RESIDENT_SIZE = 64;
  private static final long OFF_PHYS_FOOTPRINT = 72;
  private static final int RUSAGE_BUF_BYTES = 512;
  private static final int PID = (int) ProcessHandle.current().pid();
  private static final MethodHandle PROC_PID_RUSAGE = darwinRusageHandle();

  private static MethodHandle darwinRusageHandle() {
    if (!DARWIN) {
      return null;
    }
    try {
      Linker linker = Linker.nativeLinker();
      MemorySegment sym = linker.defaultLookup().find("proc_pid_rusage").orElse(null);
      if (sym == null) {
        sym =
            SymbolLookup.libraryLookup("libproc.dylib", Arena.global())
                .find("proc_pid_rusage")
                .orElse(null);
      }
      if (sym == null) {
        return null;
      }
      return linker.downcallHandle(
          sym,
          FunctionDescriptor.of(
              ValueLayout.JAVA_INT,
              ValueLayout.JAVA_INT,
              ValueLayout.JAVA_INT,
              ValueLayout.ADDRESS));
    } catch (Throwable t) {
      return null;
    }
  }

  /** Java heap currently in use, in bytes. The figure the off-heap design keeps bounded. */
  public static long heapUsedBytes() {
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  /** Java heap committed (reserved from the OS), in bytes. */
  public static long heapCommittedBytes() {
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getCommitted();
  }

  /** Whole-process resident set size in bytes (incl. mmap'd off-heap UTxO), or {@code -1}. */
  public static long residentBytes() {
    if (DARWIN) {
      return darwinRusageField(OFF_RESIDENT_SIZE);
    }
    if (LINUX) {
      return linuxStatusField("VmRSS:");
    }
    return -1;
  }

  /** macOS physical footprint in bytes (what Activity Monitor charges), or {@code -1} elsewhere. */
  public static long physFootprintBytes() {
    return DARWIN ? darwinRusageField(OFF_PHYS_FOOTPRINT) : -1;
  }

  private static long darwinRusageField(long offset) {
    if (PROC_PID_RUSAGE == null) {
      return -1;
    }
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment buf = arena.allocate(RUSAGE_BUF_BYTES);
      int rc = (int) PROC_PID_RUSAGE.invoke(PID, RUSAGE_INFO_V2, buf);
      if (rc != 0) {
        return -1;
      }
      return buf.get(ValueLayout.JAVA_LONG, offset);
    } catch (Throwable t) {
      return -1;
    }
  }

  private static long linuxStatusField(String key) {
    try {
      for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
        if (line.startsWith(key)) {
          String[] parts = line.trim().split("\\s+");
          return Long.parseLong(parts[1]) * 1024; // value is in kB
        }
      }
    } catch (Throwable t) {
      // fall through to -1
    }
    return -1;
  }

  /**
   * A compact, parseable one-line snapshot for the node log (figures in MiB, {@code n/a} if
   * absent).
   */
  public static String snapshot() {
    return "rss="
        + mib(residentBytes())
        + " footprint="
        + mib(physFootprintBytes())
        + " heap_used="
        + mib(heapUsedBytes())
        + " heap_committed="
        + mib(heapCommittedBytes());
  }

  private static String mib(long bytes) {
    return bytes < 0 ? "n/a" : (bytes / (1024 * 1024)) + "MiB";
  }
}
