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

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;

/**
 * Validates {@link ProcessMemory} on whatever platform the build runs on. Crucially, on macOS this
 * exercises the {@code proc_pid_rusage} FFM call and its struct offsets against THIS very JVM — so
 * a wrong offset (reading a time/uuid field instead of {@code ri_resident_size}) fails here, before
 * it could ship into the soak's RSS curve.
 */
class ProcessMemoryTest {

  private static final long MIB = 1024 * 1024;
  private static final long GIB = 1024 * MIB;

  private static boolean isMac() {
    return System.getProperty("os.name", "").toLowerCase().contains("mac");
  }

  private static boolean isLinux() {
    return System.getProperty("os.name", "").toLowerCase().contains("linux");
  }

  @Test
  void heapIsAlwaysReadable() {
    assertTrue(ProcessMemory.heapUsedBytes() > 0, "heap_used must be positive in a live JVM");
    assertTrue(
        ProcessMemory.heapCommittedBytes() >= ProcessMemory.heapUsedBytes(),
        "committed must be >= used");
  }

  @Test
  void residentIsPlausibleOnDarwinOrLinux() {
    long rss = ProcessMemory.residentBytes();
    if (isMac() || isLinux()) {
      // A running JVM's resident set is well over 16 MiB and well under 64 GiB. A wrong struct
      // offset would fall outside this band (a uuid/time field reads as ~0 or a huge nanosecond
      // count), failing on this box.
      assertTrue(rss > 16 * MIB, "RSS should be > 16 MiB for a running JVM, was " + rss);
      assertTrue(rss < 64 * GIB, "RSS implausibly large: " + rss);
      assertTrue(
          rss >= ProcessMemory.heapUsedBytes() / 2,
          "RSS ("
              + rss
              + ") should be at least ~half heap_used ("
              + ProcessMemory.heapUsedBytes()
              + ")");
    } else {
      assertEquals(-1, rss, "RSS is -1 (fail-safe) on unsupported platforms");
    }
  }

  @Test
  void darwinResidentAndFootprintTrackTogether() {
    assumeTrue(isMac(), "darwin-only: proc_pid_rusage resident vs phys-footprint");
    long rss = ProcessMemory.residentBytes();
    long fp = ProcessMemory.physFootprintBytes();
    assertTrue(rss > 0 && fp > 0, "both readable on darwin: rss=" + rss + " footprint=" + fp);
    // ri_resident_size and ri_phys_footprint are adjacent struct fields that track together; a
    // wrong
    // offset would read an unrelated field and the two would not be the same order of magnitude.
    assertTrue(
        Math.max(rss, fp) < 4 * Math.min(rss, fp),
        "rss(" + rss + ") and footprint(" + fp + ") should be the same order of magnitude");
  }

  @Test
  void snapshotIsParseable() {
    String s = ProcessMemory.snapshot();
    assertTrue(s.contains("rss="), s);
    assertTrue(s.contains("heap_used="), s);
    assertTrue(s.contains("heap_committed="), s);
  }
}
