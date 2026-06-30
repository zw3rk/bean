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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The snapshot read view: isolation + lock-free reads under concurrent ingest (ADR-0011; rules 4/8). */
final class ConcurrencyTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);

  private static IngestBlock blockTo(byte[] addr, int i) {
    return new IngestBlock(
        Fixtures.point((i + 1) * 10L, i + 1),
        i + 1L,
        List.of(Fixtures.btx(Fixtures.tx(i + 1, List.of(), List.of(Fixtures.adaOut(addr, 1_000_000L))))));
  }

  @Test
  void snapshotIsIsolatedFromLaterIngest() {
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(blockTo(addrA, 0));
    idx.apply(blockTo(addrA, 1));

    InMemoryIndex snap = idx.snapshot();
    assertEquals(2, snap.matchCount());

    idx.apply(blockTo(addrA, 2)); // mutate the original after snapshotting
    assertEquals(2, snap.matchCount(), "snapshot is frozen");
    assertEquals(3, idx.matchCount());
    assertEquals(2, snap.matchesByAddress(addrA).size(), "snapshot's secondary index works");
  }

  @Test
  @Timeout(60)
  void concurrentSnapshotReadsDoNotRaceIngest() throws Exception {
    InMemoryIndex idx = new InMemoryIndex();
    IndexIngestor ingestor = new IndexIngestor(idx);
    AtomicBoolean stop = new AtomicBoolean(false);
    AtomicReference<Throwable> readerError = new AtomicReference<>();

    Thread reader =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    while (!stop.get()) {
                      InMemoryIndex view = idx.snapshot(); // atomic under the index read lock
                      view.matchesByAddress(addrA); // queried lock-free on the frozen view
                      view.allMatches();
                    }
                  } catch (Throwable t) {
                    readerError.set(t);
                  }
                });

    for (int i = 0; i < 100; i++) {
      ingestor.ingest(new ChainEvent.RollForward(blockTo(addrA, i)));
    }
    stop.set(true);
    reader.join();

    assertNull(readerError.get(), "reads on snapshots never race ingest");
    assertEquals(100, idx.matchCount());
  }
}
