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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The live {@code Resources} snapshot carries the fifteen upstream {@code ResourceStats} keys
 * verbatim (the exact names locli's {@code parsePartialResourceStates} reads) with values in
 * upstream units, plus the bean-only extras under their historic names.
 *
 * <p>Every upstream key is a non-negative long: locli parses them as {@code Word64} and aeson
 * rejects negatives for unsigned types, so a {@code -1} sentinel would fail the whole event.
 * Bean-only extras keep their historic {@code -1} sentinels (locli ignores unknown keys).
 */
final class TraceResourcesTest {

  /** The fifteen upstream keys, exactly as locli reads them (case-sensitive). */
  private static final Set<String> UPSTREAM_KEYS =
      Set.of(
          "CentiCpu",
          "CentiGC",
          "CentiMut",
          "GcsMajor",
          "GcsMinor",
          "Alloc",
          "Live",
          "Heap",
          "RSS",
          "CentiBlkIO",
          "NetRd",
          "NetWr",
          "FsRd",
          "FsWr",
          "Threads");

  /** Bean-only extras: historic names, never renames of the upstream keys above. */
  private static final Set<String> EXTRA_KEYS =
      Set.of(
          "heapUsedBytes",
          "heapCommittedBytes",
          "heapMaxBytes",
          "nonHeapUsedBytes",
          "threadCount",
          "daemonThreadCount",
          "processCpuTimeMs",
          "gcCountTotal",
          "gcTimeMsTotal",
          "rssBytes");

  @Test
  void snapshotHasKindAndAllUpstreamKeys() {
    TraceEvent event = TraceResources.snapshot();
    assertEquals("Resources", event.namespace());
    Map<String, Object> data = event.data();
    assertEquals("ResourceStats", data.get("kind"));
    for (String key : UPSTREAM_KEYS) {
      assertTrue(data.containsKey(key), "snapshot carries upstream key " + key);
    }
    for (String key : EXTRA_KEYS) {
      assertTrue(data.containsKey(key), "snapshot carries bean extra " + key);
    }
  }

  @Test
  void upstreamKeysAreNonNegativeLongs() {
    Map<String, Object> data = TraceResources.snapshotMap();
    for (String key : UPSTREAM_KEYS) {
      Object value = data.get(key);
      assertTrue(value instanceof Long, key + " is a long series");
      assertTrue((Long) value >= 0L, key + " is non-negative (locli parses Word64)");
    }
  }

  @Test
  void cpuSplitConservesTotalAndLiveTracksHeap() {
    Map<String, Object> data = TraceResources.snapshotMap();
    long centiCpu = (Long) data.get("CentiCpu");
    long centiGc = (Long) data.get("CentiGC");
    long centiMut = (Long) data.get("CentiMut");
    assertEquals(Math.max(0L, centiCpu - centiGc), centiMut, "CentiMut is CentiCpu minus CentiGC");
    assertEquals(data.get("heapUsedBytes"), data.get("Live"), "Live is used heap bytes");
    assertEquals(
        data.get("heapCommittedBytes"), data.get("Heap"), "Heap is committed heap bytes");
    assertTrue(
        (Long) data.get("Threads") >= 1L, "Threads counts at least the current thread");
  }
}
