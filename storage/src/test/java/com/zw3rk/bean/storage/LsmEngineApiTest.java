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

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for the engine's integration API: {@link LsmUtxoStore#bootstrap}, {@code scanLive}, and the
 * memtable hooks.
 */
class LsmEngineApiTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[0] = (byte) (n >>> 8);
    id[31] = (byte) n;
    return id;
  }

  private static byte[] val(int n) {
    return new byte[] {(byte) n, (byte) (n >>> 8)};
  }

  private static String hex(byte[] txId, long ix) {
    return HexFormat.of().formatHex(UtxoRun.key(txId, ix));
  }

  @Test
  void bootstrapFromBaseThenMutateAndPersist(@TempDir Path dir) throws Exception {
    var base = List.of(UtxoRun.Entry.of(txId(1), 0, val(1)), UtxoRun.Entry.of(txId(2), 0, val(2)));
    try (var store = LsmUtxoStore.bootstrap(dir, BPK, base.iterator(), 10)) {
      assertEquals(1, store.runCount());
      assertEquals(10, store.highestFlushedSlot());
      assertArrayEquals(val(1), store.get(txId(1), 0).orElseThrow());

      store.put(txId(3), 0, val(3), 11); // post-snapshot create
      store.delete(txId(1), 0, 12); // spend a base entry
      assertArrayEquals(val(3), store.get(txId(3), 0).orElseThrow());
      assertTrue(store.get(txId(1), 0).isEmpty());

      // memtable hooks: the create is present in the memtable; the base entry is not.
      assertInstanceOf(UtxoLookup.Present.class, store.memtableGet(txId(3), 0));
      assertInstanceOf(UtxoLookup.Tombstone.class, store.memtableGet(txId(1), 0));
      assertInstanceOf(UtxoLookup.Absent.class, store.memtableGet(txId(2), 0));

      store.flush(12); // make the post-snapshot changes durable
    }
    try (var store = LsmUtxoStore.open(dir, BPK)) {
      assertTrue(store.get(txId(1), 0).isEmpty(), "spend survives reopen");
      assertArrayEquals(val(2), store.get(txId(2), 0).orElseThrow());
      assertArrayEquals(val(3), store.get(txId(3), 0).orElseThrow());
    }
  }

  @Test
  void removeUnflushedRevertsAMemtableEntry(@TempDir Path dir) throws Exception {
    try (var store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(5), 0, val(5), 1);
      assertTrue(store.get(txId(5), 0).isPresent());
      store.removeUnflushed(txId(5), 0);
      assertTrue(store.get(txId(5), 0).isEmpty());
    }
  }

  @Test
  void scanLiveMatchesReferenceBeforeAndAfterCompaction(@TempDir Path dir) throws Exception {
    var base =
        List.of(
            UtxoRun.Entry.of(txId(1), 0, val(1)),
            UtxoRun.Entry.of(txId(2), 0, val(2)),
            UtxoRun.Entry.of(txId(3), 0, val(3)));
    try (var store = LsmUtxoStore.bootstrap(dir, BPK, 2, base.iterator(), 10)) {
      store.put(txId(4), 0, val(4), 11); // create
      store.delete(txId(1), 0, 12); // spend base
      store.flush(12);
      store.put(txId(5), 0, val(5), 13); // another create
      store.delete(txId(2), 0, 14); // spend base
      store.flush(14);

      // Live set = {3, 4, 5} (1 and 2 spent).
      assertEquals(Map.of(hex(txId(3), 0), 3, hex(txId(4), 0), 4, hex(txId(5), 0), 5), live(store));

      store.compactFully();
      assertEquals(Map.of(hex(txId(3), 0), 3, hex(txId(4), 0), 4, hex(txId(5), 0), 5), live(store));
    }
  }

  /** Collect scanLive's output as {hex(key) -> first value byte} for a compact comparison. */
  private static Map<String, Integer> live(LsmUtxoStore store) {
    Map<String, Integer> out = new TreeMap<>();
    store.scanLive((k, v) -> out.put(HexFormat.of().formatHex(k), (int) v[0]));
    return out;
  }
}
