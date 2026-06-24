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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The pure parsing helpers behind the OOM diagnostics. */
final class MemoryWatchTest {

  private static final String HISTOGRAM =
      """
       num     #instances         #bytes  class name (module)
      -------------------------------------------------------
         1:         50000        9000000  [B (java.base@25)
         2:         30000        2400000  java.lang.String (java.base@25)
         3:         10000        1600000  com.zw3rk.bean.network.mux.MuxChannel
         4:          8000         640000  java.util.HashMap$Node (java.base@25)
      Total        123456       98765432
      """;

  @Test
  void topHistogramReturnsTheNBiggestRowsPlusTotal() {
    List<String> top = MemoryWatch.topHistogram(HISTOGRAM, 2);
    assertEquals(3, top.size(), top.toString()); // 2 data rows + the Total line
    assertTrue(top.get(0).contains("[B"), top.get(0)); // biggest by bytes, in jcmd order
    assertTrue(top.get(1).contains("java.lang.String"), top.get(1));
    assertTrue(top.get(2).startsWith("Total"), top.get(2));
  }

  @Test
  void topHistogramSkipsHeaderAndSeparatorLines() {
    List<String> top = MemoryWatch.topHistogram(HISTOGRAM, 10);
    for (String row : top) {
      assertTrue(row.matches("^\\d+:.*") || row.startsWith("Total"), "unexpected row: " + row);
    }
    assertTrue(top.stream().anyMatch(r -> r.contains("MuxChannel")), top.toString());
  }

  @Test
  void parsesVmRssFromProcStatus() {
    String status = "Name:\tjava\nVmHWM:\t  204800 kB\nVmRSS:\t  186420 kB\nThreads:\t42\n";
    assertEquals(186420L, MemoryWatch.parseVmRssKb(status));
  }

  @Test
  void parseVmRssReturnsMinusOneWhenAbsent() {
    assertEquals(-1L, MemoryWatch.parseVmRssKb("Name:\tjava\nThreads:\t42\n"));
  }

  @Test
  void parsesCgroupMemoryLimit() {
    assertEquals(268435456L, MemoryWatch.parseCgroupMax("268435456\n")); // 256 MiB
  }

  @Test
  void cgroupUnlimitedIsMinusOne() {
    assertEquals(-1L, MemoryWatch.parseCgroupMax("max\n")); // v2 unlimited
    assertEquals(-1L, MemoryWatch.parseCgroupMax("9223372036854771712")); // v1 sentinel
    assertEquals(-1L, MemoryWatch.parseCgroupMax(""));
  }

  @Test
  void parsesMemTotalFromMeminfo() {
    String meminfo = "MemTotal:         251234 kB\nMemFree:  100000 kB\nMemAvailable: 120000 kB\n";
    assertEquals(251234L, MemoryWatch.parseMemTotalKb(meminfo));
  }

  @Test
  void parseMemTotalReturnsMinusOneWhenAbsent() {
    assertEquals(-1L, MemoryWatch.parseMemTotalKb("MemFree:  100000 kB\n"));
  }

  @Test
  void pickLimitPrefersCgroupButFallsBackToMemTotalOnAMicroVm() {
    // Container: a real cgroup limit wins.
    assertEquals(268435456L, MemoryWatch.pickLimit(268435456L, 999_999_999L));
    // fly Firecracker microVM: cgroup unconstrained (-1) ⇒ fall back to the VM's MemTotal, so the
    // RSS-pressure watcher still arms (it never did before — the blind kernel-OOM on iad).
    assertEquals(257_286_144L, MemoryWatch.pickLimit(-1L, 257_286_144L));
    // Neither knowable ⇒ -1 (watcher stays off rather than poll against a bogus ceiling).
    assertEquals(-1L, MemoryWatch.pickLimit(-1L, -1L));
  }
}
