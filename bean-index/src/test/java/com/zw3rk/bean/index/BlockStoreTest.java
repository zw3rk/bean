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

import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Whole-block retrieval: ImmutableDb-backed (on-disk) + bounded in-memory (rules 4/8). */
final class BlockStoreTest {

  @TempDir Path dir;

  @Test
  void immutableDbBackedServesBlocksFromDisk() {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm.dat"))) {
      db.append(10, 100, Fixtures.hash32(0xA), new byte[] {1}, new byte[] {0x11, 0x22});
      db.append(11, 200, Fixtures.hash32(0xB), new byte[] {1}, new byte[] {0x33});
      BlockStore store = new ImmutableDbBlockStore(db);

      assertArrayEquals(new byte[] {0x11, 0x22}, store.blockByHash(Fixtures.hash32(0xA)).orElseThrow());
      assertArrayEquals(new byte[] {0x33}, store.blockByHeight(11).orElseThrow());
      assertArrayEquals(new byte[] {0x33}, store.tipBlock().orElseThrow());
      assertEquals(2, store.range(10, 5).size(), "range stops at the tip");
      assertTrue(store.blockByHash(Fixtures.hash32(0xFF)).isEmpty());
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
}
