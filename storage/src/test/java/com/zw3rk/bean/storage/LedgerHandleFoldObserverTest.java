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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC21: the {@link SettledStore} fold-observer seam {@link LedgerHandle#foldThrough} drives — the
 * hook the UTxO pins' undo log records its priors through. (+) a watching store is told, before the
 * first write, every key whose winning layer lies above its floor, with that layer's slot, and it
 * reads the pre-write values then; (-) a store that does not watch (the default) is never told
 * anything; {@code endFold} pairs with every {@code beginFold}, also on a failed flush.
 */
final class LedgerHandleFoldObserverTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int n) {
    byte[] t = new byte[32];
    t[0] = (byte) n;
    t[1] = (byte) (n >>> 8);
    return t;
  }

  private static byte[] val(int n) {
    return new byte[] {(byte) n, (byte) (n >>> 8), (byte) (n >>> 16), (byte) (n >>> 24)};
  }

  private static UtxoKey key(int id) {
    return new UtxoKey(txId(id), 0);
  }

  /** A store over an {@link LsmUtxoStore} that records the observer calls. */
  private static final class Watching implements SettledStore {
    final LsmUtxoStore inner;
    final long floor;
    final List<String> calls = new ArrayList<>();
    final Map<UtxoKey, Long> announced = new HashMap<>();
    final Map<UtxoKey, UtxoLookup> preWrite = new HashMap<>();
    boolean failFlush;

    Watching(LsmUtxoStore inner, long floor) {
      this.inner = inner;
      this.floor = floor;
    }

    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      return inner.lookup(txId, ix);
    }

    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {
      calls.add("put");
      inner.put(txId, ix, value, slot);
    }

    @Override
    public void delete(byte[] txId, long ix, long slot) {
      calls.add("delete");
      inner.delete(txId, ix, slot);
    }

    @Override
    public UtxoRun flush(long slot) throws IOException {
      if (failFlush) {
        throw new IOException("injected flush failure");
      }
      return inner.flush(slot);
    }

    @Override
    public long highestFlushedSlot() {
      return inner.highestFlushedSlot();
    }

    @Override
    public long beginFold(long settledSlot) {
      calls.add("begin:" + settledSlot);
      return floor;
    }

    @Override
    public void beforeFoldWrites(long settledSlot, Map<UtxoKey, Long> sourceSlots) {
      calls.add("announce:" + settledSlot);
      announced.putAll(sourceSlots);
      sourceSlots.keySet().forEach(k -> preWrite.put(k, lookup(k.txId(), k.ix())));
    }

    @Override
    public void endFold(long settledSlot) {
      calls.add("end:" + settledSlot);
    }
  }

  /**
   * Layers at slots 10, 20, 30, 40: key 1 created at 10 and spent at 30, key 2 created at 20, key 3
   * created at 40, key 4 created at 10 and never touched again.
   */
  private static LedgerHandle chain(SettledStore s) {
    return LedgerHandle.base(s)
        .apply(
            Map.of(key(1), new UtxoLookup.Present(val(1)), key(4), new UtxoLookup.Present(val(4))),
            10)
        .apply(Map.of(key(2), new UtxoLookup.Present(val(2))), 20)
        .apply(Map.of(key(1), UtxoLookup.TOMBSTONE), 30)
        .apply(Map.of(key(3), new UtxoLookup.Present(val(3))), 40);
  }

  @Test
  void aWatchingStoreIsToldTheWinningSlotOfEveryKeyAboveItsFloorBeforeTheFirstWrite(
      @TempDir Path dir) throws Exception {
    try (LsmUtxoStore inner = LsmUtxoStore.create(dir, BPK)) {
      Watching s = new Watching(inner, 15);
      LedgerHandle folded = chain(s).foldThrough(35);
      // key 1's winning layer is the spend at 30 (above 15); key 2's is 20; key 4's is 10 (at or
      // below the floor, so not announced); key 3 (slot 40) is not folded at all.
      assertEquals(Map.of(key(1), 30L, key(2), 20L), s.announced);
      assertEquals("begin:35", s.calls.get(0));
      assertEquals("announce:35", s.calls.get(1), "announced before the first write");
      assertEquals("end:35", s.calls.get(s.calls.size() - 1));
      // The observer read the pre-write values: nothing was settled before this fold.
      assertInstanceOf(UtxoLookup.Absent.class, s.preWrite.get(key(1)));
      assertInstanceOf(UtxoLookup.Absent.class, s.preWrite.get(key(2)));
      // The fold itself is unchanged: key 4 settled, key 1 gone, key 3 still a layer.
      assertArrayEquals(val(4), folded.get(txId(4), 0).orElseThrow());
      assertTrue(folded.get(txId(1), 0).isEmpty());
      assertEquals(1, folded.depth());
    }
  }

  @Test
  void aStoreThatDoesNotWatchIsNeverToldAnything(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore inner = LsmUtxoStore.create(dir, BPK)) {
      Watching s = new Watching(inner, Long.MAX_VALUE);
      chain(s).foldThrough(35);
      assertTrue(s.announced.isEmpty(), "no announcement without a watch floor");
      assertTrue(s.calls.stream().noneMatch(c -> c.startsWith("announce")), s.calls.toString());
      assertEquals("begin:35", s.calls.get(0));
      assertEquals("end:35", s.calls.get(s.calls.size() - 1));
    }
  }

  @Test
  void aFoldWithNothingToSettleDoesNotBeginAFold(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore inner = LsmUtxoStore.create(dir, BPK)) {
      Watching s = new Watching(inner, 0);
      LedgerHandle h = chain(s);
      assertEquals(h, h.foldThrough(5), "nothing at or below slot 5");
      assertTrue(s.calls.isEmpty(), s.calls.toString());
    }
  }

  @Test
  void endFoldPairsWithBeginFoldWhenTheFlushFails(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore inner = LsmUtxoStore.create(dir, BPK)) {
      Watching s = new Watching(inner, 0);
      s.failFlush = true;
      LedgerHandle h = chain(s);
      // CN158: the settled flush fault is a StorageException (was a raw UncheckedIOException).
      assertThrows(StorageException.class, () -> h.foldThrough(35));
      assertEquals("begin:35", s.calls.get(0));
      assertEquals("end:35", s.calls.get(s.calls.size() - 1), "endFold ran on the failure path");
    }
  }

  @Test
  void cn158SettledFlushFaultClassifiesAsAStorageFailureWithTheCauseKept(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore inner = LsmUtxoStore.create(dir, BPK)) {
      Watching s = new Watching(inner, 0);
      s.failFlush = true;
      LedgerHandle h = chain(s);
      StorageException e = assertThrows(StorageException.class, () -> h.foldThrough(35));
      assertTrue(StorageFailures.isStorageFailure(e), "the node-halt classifier sees it");
      assertInstanceOf(IOException.class, e.getCause());
      assertEquals("injected flush failure", e.getCause().getMessage());
    }
  }

  @Test
  void lookupLayersAboveNeverReadsTheSettledStoreAndStopsAtTheFloor(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore inner = LsmUtxoStore.create(dir, BPK)) {
      inner.put(txId(9), 0, val(9), 1);
      inner.flush(1);
      LedgerHandle h = chain(inner);
      assertInstanceOf(UtxoLookup.Tombstone.class, h.lookupLayersAbove(key(1), 0));
      assertInstanceOf(UtxoLookup.Tombstone.class, h.lookupLayersAbove(key(1), 29));
      assertInstanceOf(UtxoLookup.Absent.class, h.lookupLayersAbove(key(1), 30), "floor is >");
      assertInstanceOf(UtxoLookup.Present.class, h.lookupLayersAbove(key(2), 19));
      assertInstanceOf(UtxoLookup.Absent.class, h.lookupLayersAbove(key(4), 10), "floor is >");
      assertInstanceOf(UtxoLookup.Absent.class, h.lookupLayersAbove(key(9), 0), "settled unread");
      assertTrue(h.readsThrough(inner));
    }
  }
}
