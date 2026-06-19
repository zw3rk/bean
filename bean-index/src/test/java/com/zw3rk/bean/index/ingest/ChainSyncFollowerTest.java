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
package com.zw3rk.bean.index.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.OutputRef;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The live-follow pump: a fake BlockSource drives the ingestor from the index tip (rules 4/8). */
final class ChainSyncFollowerTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);

  @Test
  void streamsFromTipIntoIndex() throws Exception {
    InMemoryIndex idx = new InMemoryIndex();
    IndexIngestor ingestor = new IndexIngestor(idx);
    // Seed a tip at slot 100.
    ingestor.ingest(
        new ChainEvent.RollForward(
            new IngestBlock(
                Fixtures.point(100, 0xA1),
                1,
                List.of(Fixtures.btx(Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L))))))));

    // The source must be handed the current tip, and may stream forward from it.
    ChainSyncFollower.BlockSource source =
        (resumeFrom, sink) -> {
          assertEquals(Optional.of(new IndexPoint(100, Fixtures.hash32(0xA1))), resumeFrom, "resumes from tip");
          sink.accept(
              new ChainEvent.RollForward(
                  new IngestBlock(
                      Fixtures.point(200, 0xB2),
                      2,
                      List.of(Fixtures.btx(Fixtures.tx(0x20, List.of(), List.of(Fixtures.adaOut(addrA, 5L))))))));
        };

    new ChainSyncFollower(ingestor, source).runOnce();
    assertEquals(new IndexPoint(200, Fixtures.hash32(0xB2)), idx.tip().orElseThrow());
    assertTrue(idx.getMatch(new OutputRef(Fixtures.txId(0x20), 0)).isPresent());
  }

  @Test
  void appliesRollbackFromSource() throws Exception {
    InMemoryIndex idx = new InMemoryIndex();
    IndexIngestor ingestor = new IndexIngestor(idx);
    ingestor.ingest(new ChainEvent.RollForward(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of())));
    ingestor.ingest(new ChainEvent.RollForward(new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of())));

    ChainSyncFollower.BlockSource forkSource =
        (resumeFrom, sink) -> sink.accept(new ChainEvent.RollBackward(new IndexPoint(100, Fixtures.hash32(0xA1))));
    new ChainSyncFollower(ingestor, forkSource).runOnce();

    assertEquals(new IndexPoint(100, Fixtures.hash32(0xA1)), idx.tip().orElseThrow(), "source rollback applied");
  }
}
