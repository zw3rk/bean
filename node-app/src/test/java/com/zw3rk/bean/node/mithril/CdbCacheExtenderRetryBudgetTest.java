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

import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2e: the closed-channel retry shares the tick's budget. A tick with budget 2 whose first chunk
 * committed before the channel died used to commit up to three chunks and report only the retry's.
 */
final class CdbCacheExtenderRetryBudgetTest {

  private static final ImmutableChunkInfo TINY = new ImmutableChunkInfo(10, true);

  private static byte[] hash(int seed) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) seed);
    return h;
  }

  private static byte[] body(int seed) {
    return new byte[] {
      (byte) 0x82, 0x06, (byte) 0x82, 0x43, (byte) seed, (byte) (seed + 1), (byte) (seed + 2), 0x40
    };
  }

  /**
   * Delegates to {@code real}, but its second {@code append} fails as an interrupted write does.
   */
  private static ImmutableDigestCache dyingOnSecondAppend(ImmutableDigestCache real) {
    int[] appends = {0};
    return (ImmutableDigestCache)
        Proxy.newProxyInstance(
            ImmutableDigestCache.class.getClassLoader(),
            new Class<?>[] {ImmutableDigestCache.class, AutoCloseable.class},
            (proxy, method, args) -> {
              if (method.getName().equals("append") && ++appends[0] == 2) {
                throw new ClosedChannelException();
              }
              try {
                return method.invoke(real, args);
              } catch (InvocationTargetException e) {
                throw e.getCause();
              }
            });
  }

  @Test
  void theRetryNeverCommitsMoreThanTheTickBudget(@TempDir Path dir) throws IOException {
    ImmutableDb db = new ImmutableDb(dir.resolve("db"));
    long[] slots = {0, 5, 12, 15, 22, 25, 35}; // chunks 0, 1 and 2 are sealed
    for (int i = 0; i < slots.length; i++) {
      db.append(i, slots[i], hash(0x40 + i), new byte[] {0}, body(0x10 + i));
    }
    FileImmutableDigestCache first = FileImmutableDigestCache.open(dir.resolve("m"), 1);
    int[] opens = {0};
    CdbCacheExtender ex =
        new CdbCacheExtender(
            db,
            new IncrementalTrioDigester(TINY),
            () -> {
              opens[0]++;
              return opens[0] == 1
                  ? dyingOnSecondAppend(first)
                  : FileImmutableDigestCache.open(dir.resolve("m"), 1);
            },
            2,
            new ArrayList<String>()::add);

    CdbCacheExtender.Result r = ex.tick();

    assertEquals(2, opens[0], "the closed channel was retried once");
    assertEquals(2L, ex.contiguousFrom0(), "chunk 0 before the failure plus one in the retry");
    assertEquals(2, r.appended(), "the report counts the whole tick");
  }
}
