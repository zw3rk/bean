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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Whole-block retrieval: ImmutableDb-backed (on-disk) + bounded in-memory (rules 4/8). */
final class BlockStoreTest {

  @TempDir Path dir;

  @Test
  void immutableDbBackedServesBlocksFromDisk() {
    Path root = dir.resolve("imm.dat");
    try (ImmutableDb db = new ImmutableDb(root)) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {0x11, 0x22});
      db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {0x33});
    }
    try (SettledBlockReader reader = SettledBlockReader.open(root)) {
      BlockStore store = new ImmutableDbBlockStore(reader);

      assertArrayEquals(
          new byte[] {0x11, 0x22}, store.blockByHash(Fixtures.hash32(0xA)).orElseThrow());
      assertArrayEquals(new byte[] {0x33}, store.blockByHeight(11).orElseThrow());
      assertArrayEquals(new byte[] {0x33}, store.tipBlock().orElseThrow());
      assertEquals(2, store.range(10, 5).size(), "range stops at the tip");
      assertTrue(store.blockByHash(Fixtures.hash32(0xFF)).isEmpty());
      assertTrue(store.blockByHeight(999).isEmpty());
      assertTrue(store.blockByHash(new byte[31]).isEmpty(), "invalid hashes are rejected");
      assertTrue(store.blockByHeight(-1).isEmpty(), "invalid heights are rejected");
      assertTrue(reader.tip().isPresent(), "the borrowing block store must not close its reader");
    }
  }

  @Test
  void inMemoryRetainsBoundedWindowAndRollsBack() {
    InMemoryBlockStore store = new InMemoryBlockStore(2);
    store.put(10, Fixtures.hash32(0xA), new byte[] {0x0A});
    store.put(11, Fixtures.hash32(0xB), new byte[] {0x0B});
    store.put(12, Fixtures.hash32(0xC), new byte[] {0x0C});

    assertEquals(2, store.size(), "oldest evicted past maxBlocks");
    assertTrue(store.blockByHeight(10).isEmpty(), "block 10 evicted");
    assertArrayEquals(new byte[] {0x0C}, store.tipBlock().orElseThrow());
    assertArrayEquals(new byte[] {0x0B}, store.blockByHash(Fixtures.hash32(0xB)).orElseThrow());

    store.rollbackToHeight(11); // drop block 12
    assertTrue(store.blockByHeight(12).isEmpty());
    assertArrayEquals(new byte[] {0x0B}, store.tipBlock().orElseThrow());
    assertEquals(1, store.size());
  }

  @Test
  void inMemoryRollsBackToPointOrClearsWhenTargetIsNotRetained() {
    InMemoryBlockStore store = new InMemoryBlockStore(10);
    byte[] hashA = Fixtures.hash32(0xA);
    byte[] hashB = Fixtures.hash32(0xB);
    byte[] hashC = Fixtures.hash32(0xC);
    store.put(10, hashA, new byte[] {0x0A});
    store.put(11, hashB, new byte[] {0x0B});
    store.put(12, hashC, new byte[] {0x0C});

    store.rollbackToPoint(new IndexPoint(101, hashB));

    assertArrayEquals(new byte[] {0x0A}, store.blockByHash(hashA).orElseThrow());
    assertArrayEquals(new byte[] {0x0B}, store.tipBlock().orElseThrow());
    assertTrue(store.blockByHash(hashC).isEmpty());

    store.rollbackToPoint(new IndexPoint(99, Fixtures.hash32(0xFF)));

    assertTrue(store.tipBlock().isEmpty(), "unknown rollback target clears volatile live blocks");
    assertEquals(0, store.size());
  }

  @Test
  void chainRollbackEventsPruneVolatileTipBlocks() throws Exception {
    ChainEventBus bus = new ChainEventBus();
    InMemoryBlockStore store = new InMemoryBlockStore(10);
    byte[] hashA = Fixtures.hash32(0xD);
    byte[] hashB = Fixtures.hash32(0xE);
    byte[] hashC = Fixtures.hash32(0xF);

    try (AutoCloseable ignored = BeanIndexMain.subscribeTipBlockRollback(bus, store)) {
      store.put(20, hashA, new byte[] {0x0D});
      store.put(21, hashB, new byte[] {0x0E});
      store.put(22, hashC, new byte[] {0x0F});

      bus.publish(new ChainEvent.RollBackward(new IndexPoint(201, hashB)));

      assertArrayEquals(new byte[] {0x0E}, store.tipBlock().orElseThrow());
      assertTrue(store.blockByHash(hashC).isEmpty());

      store.put(22, hashC, new byte[] {0x0F});
      bus.publish(new ChainEvent.RollBackwardToOrigin());

      assertTrue(store.tipBlock().isEmpty());
      assertEquals(0, store.size());
    }
  }
}
