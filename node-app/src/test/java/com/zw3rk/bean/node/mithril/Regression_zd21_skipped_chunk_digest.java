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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ZD21: the range digest treats a skipped (empty) chunk as an empty-file trio, not a gap. */
final class Regression_zd21_skipped_chunk_digest {

  private static final ImmutableChunkInfo TINY = new ImmutableChunkInfo(10, true);
  private static final MithrilImmutableDigester DIGESTER = new MithrilImmutableDigester(TINY);
  private static final String EMPTY_SHA256 =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

  private static byte[] body(int seed) {
    return new byte[] {
      (byte) 0x82, 0x06, (byte) 0x82, 0x43, (byte) seed, (byte) (seed + 1), (byte) (seed + 2), 0x40
    };
  }

  private static ImmutableDb store(Path dir, long... slots) {
    ImmutableDb db = new ImmutableDb(dir);
    for (int i = 0; i < slots.length; i++) {
      byte[] h = new byte[32];
      Arrays.fill(h, (byte) (0x40 + i));
      db.append(i, slots[i], h, new byte[] {0x00}, body(0x10 + i));
    }
    return db;
  }

  @Test
  void interiorSkippedChunkDigestsAsEmptyTrio(@TempDir Path dir) {
    // chunks 0 and 2 hold blocks, chunk 1 (slots 10..19) is skipped; the tip is in chunk 3.
    ImmutableDb db = store(dir, 0, 5, 22, 33);
    var result = DIGESTER.digest(db, 0, 2);
    assertEquals(9, result.digests().size());
    assertEquals(EMPTY_SHA256, result.digests().get("00001.chunk"));
    assertEquals(EMPTY_SHA256, result.digests().get("00001.secondary"));
  }

  @Test
  void unsettledRangeStillRefused(@TempDir Path dir) {
    ImmutableDb db = store(dir, 0, 5, 22);
    assertThrows(IllegalStateException.class, () -> DIGESTER.digest(db, 0, 2));
  }
}
