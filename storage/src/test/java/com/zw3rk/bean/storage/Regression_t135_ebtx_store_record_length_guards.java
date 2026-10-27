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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T135/T152: size guards on the EB closure read path. A record length that cannot fit one
 * allocation (past 2^31) reads as absent — the resolver re-acquires it from the network — instead
 * of wrapping the {@code (int)} cast or demanding a hopeless buffer; and a record truncated
 * mid-body is dropped by the scan instead of indexed.
 */
final class Regression_t135_ebtx_store_record_length_guards {

  private static final byte[] EB = new byte[32];

  static {
    Arrays.fill(EB, (byte) 0xE1);
  }

  @SuppressWarnings("unchecked")
  private static Map<Object, long[]> indexOf(EbTxStore store) throws Exception {
    Field snapshot = EbTxStore.class.getDeclaredField("snapshot");
    snapshot.setAccessible(true);
    Object snap = snapshot.get(store);
    Method index = snap.getClass().getDeclaredMethod("index");
    index.setAccessible(true);
    return (Map<Object, long[]>) index.invoke(snap);
  }

  @Test
  void oversizedRecordLengthReadsAbsentInsteadOfWrapping(@TempDir Path dir) throws Exception {
    EbTxStore store = new EbTxStore(dir);
    store.put(7L, EB, List.of(new byte[] {1, 2, 3}));
    Map<Object, long[]> index = indexOf(store);
    assertEquals(1, index.size());
    long[] loc = index.values().iterator().next();
    // Corrupt the indexed length past 2^31 (a rewritten file or a grown-then-shrunk one).
    index.replaceAll((key, value) -> new long[] {value[0], 5L << 30});
    Optional<List<byte[]>> got = store.get(7L, EB);
    assertTrue(got.isEmpty(), "an unallocatable record length must read absent, not wrap");
    store.close();
  }

  @Test
  void truncatedTailIsDroppedByTheScan(@TempDir Path dir) throws Exception {
    EbTxStore store = new EbTxStore(dir);
    store.put(7L, EB, List.of(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}));
    store.close();
    Path data = dir.resolve(EbTxStore.DATA_FILE);
    long size = Files.size(data);
    try (FileChannel ch =
        FileChannel.open(data, StandardOpenOption.WRITE, StandardOpenOption.READ)) {
      ch.truncate(size - 5);
    }
    EbTxStore reopened = new EbTxStore(dir);
    assertTrue(reopened.get(7L, EB).isEmpty(), "the torn record must not be indexed");
    reopened.close();
  }

  @Test
  void intactRecordStillReadsBack(@TempDir Path dir) throws Exception {
    EbTxStore store = new EbTxStore(dir);
    store.put(7L, EB, List.of(new byte[] {1, 2, 3}));
    assertEquals(1, store.get(7L, EB).orElseThrow().size());
    store.close();
  }
}
