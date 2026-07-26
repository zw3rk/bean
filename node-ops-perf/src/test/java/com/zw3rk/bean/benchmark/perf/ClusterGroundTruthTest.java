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
package com.zw3rk.bean.benchmark.perf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.perf.jfr.BlockEvents;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;

/**
 * Cluster closed-loop ground-truth (lode/plan/live-performance-framework.md; the "(a)" validation,
 * cluster variant): build one real {@code .jfr} per node with each node adopting the same blocks a
 * known stagger Δ after the previous, run the {@code perf-cluster} pipeline
 * ({@link ClusterDiffusion#ingest} → {@link ClusterDiffusion#reduce}), and confirm it recovers the
 * injected ordering — every block reaches all nodes ({@code fullyReached}), and the time-to-100% is
 * later than the time-to-50% and in the ballpark of the injected inter-node spread.
 */
final class ClusterGroundTruthTest {

  private static final int NODES = 3;
  private static final int BLOCKS = 3;
  private static final long DELTA_MS = 90; // each node adopts DELTA after the previous one

  @Test
  void clusterDiffusionRecoversTheInjectedPerNodeStagger() throws Exception {
    Map<String, List<RecordedEvent>> byNode = new LinkedHashMap<>();
    for (int n = 0; n < NODES; n++) {
      if (n > 0) {
        Thread.sleep(DELTA_MS); // node n sees the blocks DELTA later than node n-1
      }
      byNode.put("node" + n, recordAdoptions(BLOCKS));
    }

    ClusterDiffusion.Report r =
        ClusterDiffusion.reduce(ClusterDiffusion.ingest(byNode).values(), NODES);

    assertEquals(BLOCKS, r.blocks());
    assertEquals(BLOCKS, r.fullyReached(), "every block reached all " + NODES + " nodes");
    double halfMs = r.timeToHalfNs().p50() / 1_000_000.0;
    double fullMs = r.timeToFullNs().p50() / 1_000_000.0;
    double injectedFloor = (NODES - 1) * (double) DELTA_MS; // the sleeps are a hard lower bound
    // The pipeline recovers the injected ordering: the last node is strictly later than the median,
    // and time-to-100% is AT LEAST the injected inter-node stagger (each node sleeps ≥ Δ after the
    // previous, so the spread can only exceed (N-1)·Δ). We assert a floor, not a ceiling: the per-
    // node record→dump→read cycle between sequential recordings adds unbounded extra wall-clock on
    // top, which is a test-harness artifact, not a framework property. Tight magnitude accuracy is
    // proven separately by the single-node PerfMeasurementGroundTruthTest (one clean recording).
    assertTrue(fullMs > halfMs, "time-to-100% (" + fullMs + ") should exceed time-to-50% (" + halfMs + ")");
    assertTrue(fullMs >= injectedFloor * 0.9, "time-to-100% " + fullMs + "ms below injected " + injectedFloor + "ms");
  }

  /** A per-node recording adopting {@code blocks} distinct hashes at (roughly) the current instant. */
  private static List<RecordedEvent> recordAdoptions(int blocks) throws Exception {
    Path jfr = Files.createTempFile("bean-clustergt", ".jfr");
    try (Recording r = new Recording()) {
      r.enable("bean.block.Adopted");
      r.start();
      for (int b = 0; b < blocks; b++) {
        BlockEvents.Adopted a = new BlockEvents.Adopted();
        a.blockHash = "blk" + b;
        a.slot = b;
        a.blockNo = b;
        a.commit();
      }
      r.stop();
      r.dump(jfr);
      return RecordingFile.readAllEvents(jfr);
    } finally {
      Files.deleteIfExists(jfr);
    }
  }
}
