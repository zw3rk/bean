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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.bench.StageTimer;
import com.zw3rk.bean.node.perf.LiveMetrics;
import com.zw3rk.bean.node.perf.jfr.BlockAdoptionEvents;
import com.zw3rk.bean.observability.jfr.BeanEventNames;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Closed-loop ground-truth for the live-performance framework
 * (lode/plan/live-performance-framework.md; the "(a)" validation): inject a <b>known</b> delay into
 * the REAL {@code emit → JFR → ingest → CDF} path and confirm the framework recovers it — the test
 * that turns "the reducer arithmetic is correct" into "the framework measures the true latency".
 *
 * <p>It drives the production emit seams ({@link NodeFollower#validateFetchedBlock} → a deliberate
 * {@code Thread.sleep(D)} → {@link NodeFollower#adoptDecodedBlock}) over several distinct blocks
 * while a recording is active, then feeds the recording through the live {@link LiveMetrics}
 * aggregator (the real consumer) and asserts the measured {@code fetched → adopted} p50 ≈ D.
 */
final class PerfMeasurementGroundTruthTest {

  private static final long DELAY_MS = 150; // injected fetch→adopt gap
  private static final int BLOCKS = 4;

  @Test
  void measuredFetchedToAdoptedRecoversTheInjectedDelay(@TempDir Path dir) throws Exception {
    Path jfr = Files.createTempFile("bean-groundtruth", ".jfr");
    List<RecordedEvent> events;
    try (Recording r = new Recording()) {
      r.enable(BeanEventNames.BLOCK_FETCHED);
      r.enable(BeanEventNames.BLOCK_ADOPTED);
      r.start();
      for (int i = 0; i < BLOCKS; i++) {
        // The fixture blocks do not chain (each is block 1 with no parent), so each one is adopted
        // onto its own empty store, opened before the timed window and wired with the adoption
        // seam exactly as FullNodeMain#openChainDb wires it.
        try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable-" + i)), 2160)) {
          chainDb.adoptionObserver(BlockAdoptionEvents.observer(0L));
          // Distinct slot → distinct header hash → a distinct block timeline per iteration.
          byte[] header =
              BlockFixtures.conwayHeader(i, 4, BlockFixtures.bodyHashOf(BlockFixtures.EMPTY_BODY));
          byte[] raw = BlockFixtures.conwayBlock(header, BlockFixtures.EMPTY_BODY);
          BlockView view = BlockView.decode(raw);
          // Fetched is emitted here (validateFetchedBlock)…
          NodeFollower.DecodedBlock decoded =
              NodeFollower.validateFetchedBlock(
                  raw, view.headerHash(), Point.at(view.header().slot(), view.headerHash()));
          Thread.sleep(DELAY_MS); // …the injected propagation/processing delay…
          // …and Adopted is emitted when adoptDecodedBlock links it (the store's adoption seam).
          NodeFollower.adoptDecodedBlock(
              chainDb, null, null, null, header, decoded, StageTimer.NOOP);
        }
      }
      r.stop();
      r.dump(jfr);
      events = RecordingFile.readAllEvents(jfr);
    } finally {
      Files.deleteIfExists(jfr);
    }

    // Reduce through the REAL live aggregator, exactly as the running node would.
    LiveMetrics live = new LiveMetrics(1024);
    events.forEach(live::accept);
    LiveMetrics.Snapshot s = live.snapshot();

    assertEquals(BLOCKS, s.adoptedCount(), "every block's adoption was observed");
    assertEquals(BLOCKS, s.fetchedToAdoptedNs().count(), "every fetched→adopted interval measured");
    double p50ms = s.fetchedToAdoptedNs().p50() / 1_000_000.0;
    // The pipeline must RECOVER the injected delay: the sleep is a hard floor (≥ D), and only the
    // tiny adopt-work + scheduling jitter sits on top. A broken pipeline would read ~0 or garbage.
    assertTrue(
        p50ms >= DELAY_MS * 0.9,
        "measured p50 " + p50ms + "ms is below the injected " + DELAY_MS + "ms");
    assertTrue(
        p50ms <= DELAY_MS + 120,
        "measured p50 " + p50ms + "ms is far above the injected " + DELAY_MS + "ms (mis-timed)");
  }
}
