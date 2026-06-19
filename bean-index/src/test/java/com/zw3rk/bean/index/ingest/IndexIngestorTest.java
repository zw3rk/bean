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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.OutputRef;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The chain-event ingestor: roll-forward / roll-back / roll-back-to-origin (ADR-0011; rules 4/8). */
final class IndexIngestorTest {

  @Test
  void appliesRollForwardThenRollsBack() {
    InMemoryIndex idx = new InMemoryIndex();
    IndexIngestor ingestor = new IndexIngestor(idx);
    byte[] addrA = Fixtures.baseAddress(0x01, 0x02);

    ingestor.ingest(
        new ChainEvent.RollForward(
            new IngestBlock(
                Fixtures.point(100, 0xA1),
                1,
                List.of(Fixtures.btx(Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L))))))));
    OutputRef refA = new OutputRef(Fixtures.txId(0x10), 0);
    ingestor.ingest(
        new ChainEvent.RollForward(
            new IngestBlock(
                Fixtures.point(200, 0xB2),
                2,
                List.of(Fixtures.btx(Fixtures.tx(0x20, List.of(Fixtures.input(0x10, 0)), List.of(Fixtures.adaOut(addrA, 900_000L))))))));
    assertFalse(idx.getMatch(refA).orElseThrow().isUnspent());

    ingestor.ingest(new ChainEvent.RollBackward(Fixtures.point(100, 0xA1)));
    assertEquals(new IndexPoint(100, Fixtures.hash32(0xA1)), idx.tip().orElseThrow());
    assertTrue(idx.getMatch(refA).orElseThrow().isUnspent(), "spend reversed by rollback");

    ingestor.ingest(new ChainEvent.RollBackwardToOrigin());
    assertTrue(idx.tip().isEmpty());
    assertEquals(0, idx.matchCount());
  }
}
