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

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MemTable} — the LSM write buffer (slot-tagged, sorted, with tombstones).
 */
class MemTableTest {

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[0] = (byte) (n >>> 8);
    id[31] = (byte) n;
    return id;
  }

  @Test
  void putGetDeleteRemove() {
    MemTable mt = new MemTable();
    assertInstanceOf(UtxoLookup.Absent.class, mt.get(txId(1), 0));

    mt.put(txId(1), 0, new byte[] {7}, 5);
    assertArrayEquals(new byte[] {7}, ((UtxoLookup.Present) mt.get(txId(1), 0)).value());

    mt.delete(txId(1), 0, 6);
    assertInstanceOf(UtxoLookup.Tombstone.class, mt.get(txId(1), 0));

    mt.remove(txId(1), 0);
    assertInstanceOf(UtxoLookup.Absent.class, mt.get(txId(1), 0));
  }

  @Test
  void collectAndRemoveSettledBySlot() {
    MemTable mt = new MemTable();
    mt.put(txId(1), 0, new byte[] {1}, 1); // settled at slot 3
    mt.delete(txId(3), 0, 3); // settled at slot 3
    mt.put(txId(2), 0, new byte[] {2}, 5); // NOT settled at slot 3

    List<UtxoRun.Entry> settled = mt.collectSettled(3);
    assertEquals(2, settled.size());
    // Returned in key order: txId(1) < txId(3).
    assertArrayEquals(txId(1), settled.get(0).txId());
    assertFalse(settled.get(0).tombstone());
    assertArrayEquals(txId(3), settled.get(1).txId());
    assertTrue(settled.get(1).tombstone());

    // collectSettled must not mutate.
    assertEquals(3, mt.size());

    assertEquals(2, mt.removeSettled(3));
    assertEquals(1, mt.size());
    assertInstanceOf(UtxoLookup.Absent.class, mt.get(txId(1), 0));
    assertInstanceOf(UtxoLookup.Absent.class, mt.get(txId(3), 0));
    assertInstanceOf(UtxoLookup.Present.class, mt.get(txId(2), 0));
  }

  @Test
  void removeSettledKeepsKeysUpdatedPastTheWatermark() {
    MemTable mt = new MemTable();
    mt.put(txId(1), 0, new byte[] {1}, 2);
    // Re-write the same key at a later, unsettled slot — removeSettled(5) must keep it.
    mt.put(txId(1), 0, new byte[] {9}, 10);
    assertEquals(0, mt.removeSettled(5));
    assertArrayEquals(new byte[] {9}, ((UtxoLookup.Present) mt.get(txId(1), 0)).value());
  }

  @Test
  void approxBytesTracksContent() {
    MemTable mt = new MemTable();
    assertEquals(0, mt.approxBytes());
    mt.put(txId(1), 0, new byte[100], 1);
    long withValue = mt.approxBytes();
    assertTrue(withValue >= 100, "approxBytes should include the value bytes");
    mt.remove(txId(1), 0);
    assertEquals(0, mt.approxBytes());
  }
}
