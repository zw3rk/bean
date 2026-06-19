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
package com.zw3rk.bean.index.utxorpc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryBlockStore;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.Pattern;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** UtxoRPC WatchTx (over the ChainEventBus) + FetchBlock/DumpHistory (over a BlockStore). Rules 4/8. */
final class WatchAndFetchTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);

  @Test
  void watchTxDeliversOnlyMatchingCreatedOutputs() throws Exception {
    InMemoryIndex index = new InMemoryIndex();
    ChainEventBus bus = new ChainEventBus();
    IndexIngestor ingestor = new IndexIngestor(index, bus);
    WatchService watch = new WatchService(index, bus);

    List<Match> seen = new ArrayList<>();
    try (AutoCloseable handle = watch.watchTx(new Pattern.Address(addrA), seen::add)) {
      ingestor.ingest(
          new ChainEvent.RollForward(
              new IngestBlock(
                  Fixtures.point(100, 0xA1),
                  1,
                  List.of(Fixtures.btx(Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L), Fixtures.adaOut(addrB, 2_000_000L))))))));
      assertEquals(1, seen.size());
      assertArrayEquals(addrA, seen.get(0).address());
    }

    // After unsubscribe, further blocks are not delivered.
    ingestor.ingest(
        new ChainEvent.RollForward(
            new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btx(Fixtures.tx(0x20, List.of(), List.of(Fixtures.adaOut(addrA, 5L))))))));
    assertEquals(1, seen.size(), "unsubscribed after close");
  }

  @Test
  void fetchBlockAndDumpHistory() {
    InMemoryIndex index = new InMemoryIndex();
    InMemoryBlockStore blocks = new InMemoryBlockStore(10);
    blocks.put(5, Fixtures.hash32(0xA), new byte[] {0x11, 0x22});
    blocks.put(6, Fixtures.hash32(0xB), new byte[] {0x33});

    UtxoRpcService svc = new UtxoRpcService(index, blocks);
    assertArrayEquals(new byte[] {0x11, 0x22}, svc.fetchBlock(Fixtures.hash32(0xA)).orElseThrow());
    assertEquals(2, svc.dumpHistory(5, 10).size());
    assertTrue(svc.fetchBlock(Fixtures.hash32(0xFF)).isEmpty());

    // No block store configured -> empty (not an error).
    assertTrue(new UtxoRpcService(index).fetchBlock(Fixtures.hash32(0xA)).isEmpty());
  }
}
