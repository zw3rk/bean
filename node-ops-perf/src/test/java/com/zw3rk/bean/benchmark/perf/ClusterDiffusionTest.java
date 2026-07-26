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

import com.zw3rk.bean.benchmark.perf.ClusterDiffusion.BlockDiffusion;
import com.zw3rk.bean.benchmark.perf.ClusterDiffusion.Report;
import com.zw3rk.bean.node.perf.jfr.BlockEvents;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;

/** Unit tests for the cross-host diffusion analyser (live-perf framework §8 D10). */
final class ClusterDiffusionTest {

  private static final double EPS = 1.0;

  @Test
  void perBlockTimeToHalfAndFullAcrossNodes() {
    Instant t = Instant.ofEpochSecond(1000);
    // 3 nodes adopt block "a" at +0/+20/+30ms → 50% reached at 20ms, 100% at 30ms.
    BlockDiffusion a =
        new BlockDiffusion("a", 5, List.of(t, t.plusMillis(20), t.plusMillis(30)));
    Report r = ClusterDiffusion.reduce(List.of(a), 3);
    assertEquals(3, r.nodes());
    assertEquals(1, r.blocks());
    assertEquals(0, r.forkSlots());
    assertEquals(1, r.fullyReached(), "all 3 nodes adopted it");
    assertEquals(20_000_000.0, r.timeToHalfNs().p50(), EPS);
    assertEquals(30_000_000.0, r.timeToFullNs().p50(), EPS);
  }

  @Test
  void aBlockReachingOnlyAMinorityIsNotScoredAsFullyDiffused() {
    Instant t = Instant.ofEpochSecond(1000);
    // 3-node cluster, but block "x" was adopted by only 1 node → it reached neither 50% nor 100%.
    BlockDiffusion x = new BlockDiffusion("x", 5, List.of(t));
    Report r = ClusterDiffusion.reduce(List.of(x), 3);
    assertEquals(1, r.blocks());
    assertEquals(0, r.fullyReached(), "1 of 3 nodes is not full reach");
    assertEquals(0, r.timeToFullNs().count(), "under-reached block contributes no time-to-100%");
    assertEquals(0, r.timeToHalfNs().count(), "1 of 3 < 50% (ceil(1.5)=2 nodes), so not counted");
  }

  @Test
  void twoBlocksAtTheSameSlotAreAForkSlot() {
    Instant t = Instant.ofEpochSecond(1000);
    Report r =
        ClusterDiffusion.reduce(
            List.of(
                new BlockDiffusion("a", 7, List.of(t, t.plusMillis(10))),
                new BlockDiffusion("b", 7, List.of(t, t.plusMillis(10)))),
            2);
    assertEquals(1, r.forkSlots());
    assertEquals(2, r.blocks());
  }

  @Test
  void ingestGroupsAdoptionsAcrossPerNodeRecordings() throws Exception {
    Map<String, List<RecordedEvent>> byNode = new LinkedHashMap<>();
    byNode.put("node0", adoptedRecording("aa", 9));
    byNode.put("node1", adoptedRecording("aa", 9));

    Map<String, BlockDiffusion> blocks = ClusterDiffusion.ingest(byNode);
    assertEquals(1, blocks.size());
    assertEquals(2, blocks.get("aa").adoptions().size(), "both nodes' adoptions of 'aa' are joined");

    Report r = ClusterDiffusion.reduce(blocks.values(), byNode.size());
    assertEquals(2, r.nodes());
    assertEquals(1, r.blocks());
  }

  @Test
  void aNodeReAdoptingTheSameBlockCountsOnce() throws Exception {
    // node0 adopts "z" TWICE (a reorg re-application); node1 adopts it once → 2 distinct adopters.
    Map<String, List<RecordedEvent>> byNode = new LinkedHashMap<>();
    byNode.put("node0", adoptedRecording("z", 5, 2));
    byNode.put("node1", adoptedRecording("z", 5, 1));

    Map<String, BlockDiffusion> blocks = ClusterDiffusion.ingest(byNode);
    assertEquals(
        2,
        blocks.get("z").adoptions().size(),
        "node0's re-adoption is deduped to one (earliest), so 2 distinct adopters not 3");

    // 2-node cluster, both distinct nodes adopted → fully reached; not over-counted past nodeCount.
    Report r = ClusterDiffusion.reduce(blocks.values(), 2);
    assertEquals(1, r.fullyReached());
  }

  private static List<RecordedEvent> adoptedRecording(String hash, long slot) throws Exception {
    return adoptedRecording(hash, slot, 1);
  }

  /** A recording that adopts {@code hash} {@code times} times (to exercise per-node dedup). */
  private static List<RecordedEvent> adoptedRecording(String hash, long slot, int times)
      throws Exception {
    Path jfr = Files.createTempFile("bean-cluster", ".jfr");
    try (Recording r = new Recording()) {
      r.enable("bean.block.Adopted");
      r.start();
      for (int i = 0; i < times; i++) {
        BlockEvents.Adopted a = new BlockEvents.Adopted();
        a.blockHash = hash;
        a.slot = slot;
        a.blockNo = 1;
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
