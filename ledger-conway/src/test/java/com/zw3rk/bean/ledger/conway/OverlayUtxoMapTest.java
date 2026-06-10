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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * {@link OverlayUtxoMap} must behave exactly like a mutable {@link HashMap} copy of its base, while
 * never mutating the base. Targeted cases pin the corners (tombstone hides a base entry, re-put
 * after remove, size accounting), and a randomized differential loop compares it against a plain
 * {@code HashMap} reference across thousands of get/put/remove operations over a small key space —
 * the {@code new HashMap<>(base)} this replaces in {@link Mempool} had exactly these semantics.
 */
class OverlayUtxoMapTest {

  private static Transaction.Input in(int n) {
    byte[] id = new byte[32];
    id[31] = (byte) n;
    id[0] = (byte) (n >>> 8);
    return new Transaction.Input(id, n & 1);
  }

  private static UtxoEntry coin(long c) {
    return UtxoEntry.ofCoin(c);
  }

  @Test
  void readsFallThroughToBaseAndOverlayWins() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(in(1), coin(100));
    base.put(in(2), coin(200));
    var m = new OverlayUtxoMap(base);

    assertEquals(100, m.get(in(1)).coin()); // from base
    assertTrue(m.containsKey(in(2)));
    assertNull(m.get(in(3)));
    assertEquals(2, m.size());

    assertEquals(100, m.put(in(1), coin(111)).coin()); // put returns the prior (base) value
    assertEquals(111, m.get(in(1)).coin()); // overlay shadows base
    assertEquals(2, m.size()); // updating an existing key does not change size
    assertEquals(100, base.get(in(1)).coin()); // base is never mutated
  }

  @Test
  void removeTombstonesBaseEntryAndReturnsPrior() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(in(1), coin(100));
    var m = new OverlayUtxoMap(base);

    assertEquals(100, m.remove(in(1)).coin()); // returns prior value
    assertNull(m.get(in(1)));
    assertFalse(m.containsKey(in(1)));
    assertEquals(0, m.size());
    assertEquals(100, base.get(in(1)).coin()); // base intact

    assertNull(m.remove(in(1))); // removing an absent key returns null, size unchanged
    assertEquals(0, m.size());

    // Re-inserting a tombstoned base key brings it back (overlay value) and restores the count.
    assertNull(m.put(in(1), coin(999)));
    assertEquals(999, m.get(in(1)).coin());
    assertEquals(1, m.size());
  }

  @Test
  void overlayOnlyKeysIndependentOfBase() {
    var m = new OverlayUtxoMap(new HashMap<>());
    assertTrue(m.isEmpty());
    assertNull(m.put(in(5), coin(50)));
    assertEquals(1, m.size());
    assertEquals(50, m.remove(in(5)).coin());
    assertEquals(0, m.size());
    assertTrue(m.isEmpty());
  }

  @Test
  void entrySetIsUnsupported() {
    var m = new OverlayUtxoMap(new HashMap<>());
    assertThrows(UnsupportedOperationException.class, m::entrySet);
  }

  @Test
  void matchesHashMapReferenceUnderRandomOps() {
    Random rnd = new Random(20260610L);
    // A base with ~half the key space populated, the other half absent.
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int k = 0; k < 64; k++) {
      if (rnd.nextBoolean()) {
        base.put(in(k), coin(k));
      }
    }
    var overlay = new OverlayUtxoMap(base);
    var reference = new HashMap<>(base); // the materialised copy OverlayUtxoMap replaces

    for (int op = 0; op < 5000; op++) {
      int k = rnd.nextInt(64);
      switch (rnd.nextInt(3)) {
        case 0 -> {
          UtxoEntry v = coin(rnd.nextInt(1_000_000));
          assertEntry(reference.put(in(k), v), overlay.put(in(k), v), k);
        }
        case 1 -> assertEntry(reference.remove(in(k)), overlay.remove(in(k)), k);
        default -> assertEntry(reference.get(in(k)), overlay.get(in(k)), k);
      }
      // Invariants hold after every op.
      assertEquals(reference.size(), overlay.size(), "size diverged at op " + op);
      for (int probe = 0; probe < 64; probe++) {
        assertEntry(reference.get(in(probe)), overlay.get(in(probe)), probe);
        assertEquals(
            reference.containsKey(in(probe)),
            overlay.containsKey(in(probe)),
            "containsKey diverged for " + probe + " at op " + op);
      }
    }
  }

  private static void assertEntry(UtxoEntry expected, UtxoEntry actual, int key) {
    if (expected == null) {
      assertNull(actual, "expected absent for key " + key);
    } else {
      assertNotNull(actual, "expected present for key " + key);
      assertEquals(expected.coin(), actual.coin(), "coin mismatch for key " + key);
    }
  }
}
