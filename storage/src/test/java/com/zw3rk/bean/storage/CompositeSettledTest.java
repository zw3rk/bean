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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link CompositeSettled} (ADR-0023, L2.3): the immutable snapshot {@link RawUtxoStore base} under
 * the {@link LsmUtxoStore overlay}'s settled runs, read as a single {@link SettledStore}. Positive
 * (base-only, overlay-only, overlay-wins, settled tip, put-then-lookup), negative (an overlay
 * tombstone hides the tombstone-free base; absent → Absent; delete-then-lookup), and a randomized
 * differential against a HashMap base + tombstoned HashMap overlay reference model.
 */
final class CompositeSettledTest {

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

  /** A base snapshot holding {@code (1,0)->100} and {@code (2,0)->200}. */
  private static RawUtxoStore baseWith12(Path dir) throws IOException {
    List<RawUtxoStore.Entry> entries =
        List.of(
            new RawUtxoStore.Entry(txId(1), 0, val(100)),
            new RawUtxoStore.Entry(txId(2), 0, val(200)));
    return RawUtxoStore.build(dir, entries.iterator());
  }

  // ----------------------------------------------------------------- positive

  @Test
  void keyInBaseOnlyReadsTheBaseValue(@TempDir Path baseDir, @TempDir Path overlayDir)
      throws Exception {
    try (RawUtxoStore base = baseWith12(baseDir);
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      CompositeSettled c = new CompositeSettled(base, overlay);
      UtxoLookup r = c.lookup(txId(1), 0);
      assertInstanceOf(UtxoLookup.Present.class, r);
      assertArrayEquals(val(100), ((UtxoLookup.Present) r).value());
    }
  }

  @Test
  void keyInOverlayOnlyReadsTheOverlayValue(@TempDir Path baseDir, @TempDir Path overlayDir)
      throws Exception {
    try (RawUtxoStore base = baseWith12(baseDir);
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      overlay.put(txId(7), 0, val(700), 9);
      overlay.flush(9); // settle into a run — the overlay holds it, the base does not
      CompositeSettled c = new CompositeSettled(base, overlay);
      UtxoLookup r = c.lookup(txId(7), 0);
      assertInstanceOf(UtxoLookup.Present.class, r);
      assertArrayEquals(val(700), ((UtxoLookup.Present) r).value());
    }
  }

  @Test
  void keyInBothOverlayWins(@TempDir Path baseDir, @TempDir Path overlayDir) throws Exception {
    try (RawUtxoStore base = baseWith12(baseDir);
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      overlay.put(txId(1), 0, val(999), 9); // re-write of a base key — overlay is newer
      overlay.flush(9);
      CompositeSettled c = new CompositeSettled(base, overlay);
      UtxoLookup r = c.lookup(txId(1), 0);
      assertInstanceOf(UtxoLookup.Present.class, r);
      assertArrayEquals(val(999), ((UtxoLookup.Present) r).value(), "overlay shadows the base");
    }
  }

  @Test
  void highestFlushedSlotReflectsTheOverlay(@TempDir Path baseDir, @TempDir Path overlayDir)
      throws Exception {
    try (RawUtxoStore base = baseWith12(baseDir);
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      overlay.put(txId(7), 0, val(700), 42);
      overlay.flush(42);
      CompositeSettled c = new CompositeSettled(base, overlay);
      assertEquals(42, c.highestFlushedSlot());
      assertEquals(overlay.highestFlushedSlot(), c.highestFlushedSlot());
    }
  }

  @Test
  void putThenLookupGoesToTheOverlay(@TempDir Path baseDir, @TempDir Path overlayDir)
      throws Exception {
    try (RawUtxoStore base = baseWith12(baseDir);
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      CompositeSettled c = new CompositeSettled(base, overlay);
      c.put(txId(8), 0, val(800), 10); // write through the composite — lands in the overlay
      UtxoLookup r = c.lookup(txId(8), 0);
      assertInstanceOf(UtxoLookup.Present.class, r);
      assertArrayEquals(val(800), ((UtxoLookup.Present) r).value());
      // and it surfaces in the bare overlay too (writes go there, not the immutable base).
      assertTrue(overlay.get(txId(8), 0).isPresent());
    }
  }

  // ----------------------------------------------------------------- negative

  @Test
  void overlayTombstoneHidesTheTombstoneFreeBase(@TempDir Path baseDir, @TempDir Path overlayDir)
      throws Exception {
    try (RawUtxoStore base = baseWith12(baseDir);
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      // (1,0) IS still physically in the base (which has no tombstones); the overlay spends it.
      overlay.delete(txId(1), 0, 9);
      overlay.flush(9); // settle the tombstone into a run
      CompositeSettled c = new CompositeSettled(base, overlay);
      UtxoLookup r = c.lookup(txId(1), 0);
      assertInstanceOf(
          UtxoLookup.Tombstone.class, r, "the overlay tombstone wins over the base value");
      assertTrue(base.get(txId(1), 0).isPresent(), "the base still physically holds the value");
    }
  }

  @Test
  void absentKeyReadsAbsent(@TempDir Path baseDir, @TempDir Path overlayDir) throws Exception {
    try (RawUtxoStore base = baseWith12(baseDir);
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      CompositeSettled c = new CompositeSettled(base, overlay);
      assertInstanceOf(
          UtxoLookup.Absent.class, c.lookup(txId(123), 0), "in neither overlay nor base");
    }
  }

  @Test
  void deleteThenLookupTombstonesABaseKey(@TempDir Path baseDir, @TempDir Path overlayDir)
      throws Exception {
    try (RawUtxoStore base = baseWith12(baseDir);
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      CompositeSettled c = new CompositeSettled(base, overlay);
      // memtable-resident delete (no preceding flush): the unflushed spend of a base key still
      // shadows the base, because the overlay has nothing present to "cancel out".
      c.delete(txId(2), 0, 11);
      assertInstanceOf(UtxoLookup.Tombstone.class, c.lookup(txId(2), 0));
    }
  }

  // ------------------------------------------------------------- differential

  /**
   * Random put/delete/lookup ops against {@link CompositeSettled}, mirrored into a reference model
   * that splits the overlay the way {@link LsmUtxoStore} does — an unflushed <i>memtable</i> map
   * over a settled <i>runs</i> map — atop an immutable HashMap base. Modelling the memtable/runs
   * split is what makes {@code delete} faithful: a delete of a key still present-and-unflushed in
   * the memtable cancels out (no tombstone), but a delete of a key whose value was already flushed
   * into a run writes a tombstone shadowing it. The composite, the bare overlay, and the model must
   * agree on every read.
   */
  @Test
  void differentialAgainstReferenceModel(@TempDir Path baseDir, @TempDir Path overlayDir)
      throws Exception {
    Random rnd = new Random(2026);
    int pool = 60; // key ids; ix is always 0

    // Reference base: a fixed immutable snapshot of a random subset.
    Map<Integer, byte[]> refBase = new HashMap<>();
    List<RawUtxoStore.Entry> baseEntries = new ArrayList<>();
    for (int id = 0; id < pool; id++) {
      if (rnd.nextBoolean()) {
        byte[] v = val(id * 7 + 1);
        refBase.put(id, v);
        baseEntries.add(new RawUtxoStore.Entry(txId(id), 0, v));
      }
    }

    // The overlay model mirrors LsmUtxoStore: an unflushed memtable map over a settled runs map.
    // A value is either a present byte[] or the TOMB sentinel; absence ⇒ "look older / fall
    // through".
    final byte[] tomb = new byte[0];
    Map<Integer, byte[]> mem = new HashMap<>(); // memtable: unflushed put/delete
    Map<Integer, byte[]> runs = new HashMap<>(); // settled runs (after flush)

    try (RawUtxoStore base = RawUtxoStore.build(baseDir, baseEntries.iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      CompositeSettled c = new CompositeSettled(base, overlay);

      for (int op = 1; op <= 4000; op++) {
        int id = rnd.nextInt(pool);
        int roll = rnd.nextInt(10);
        if (roll < 5) { // put
          byte[] v = val(op * 13 + id);
          c.put(txId(id), 0, v, op);
          mem.put(id, v);
        } else if (roll < 8) { // delete (spend)
          c.delete(txId(id), 0, op);
          byte[] m = mem.get(id);
          if (m != null && m != tomb) {
            mem.remove(id); // unflushed create cancels out — no tombstone
          } else {
            mem.put(id, tomb); // shadow the value living in a run / the base
          }
        } else if (roll == 8) { // occasionally settle the memtable into runs
          overlay.flush(op);
          mem.forEach(runs::put); // settled entries (incl. tombstones) move into the runs
          mem.clear();
        }
        // Read a (possibly different) key and compare against the reference every op.
        int q = rnd.nextInt(pool);
        UtxoLookup got = c.lookup(txId(q), 0);
        // Resolve the model newest-first: memtable, then runs, then the base.
        byte[] ov = mem.containsKey(q) ? mem.get(q) : runs.get(q);
        if (ov == tomb) {
          assertInstanceOf(UtxoLookup.Tombstone.class, got, "tombstoned at op " + op + " id " + q);
        } else if (ov != null) {
          assertInstanceOf(
              UtxoLookup.Present.class, got, "overlay present at op " + op + " id " + q);
          assertArrayEquals(
              ov, ((UtxoLookup.Present) got).value(), "value at op " + op + " id " + q);
        } else { // overlay absent → fall through to base
          byte[] bv = refBase.get(q);
          if (bv == null) {
            assertInstanceOf(UtxoLookup.Absent.class, got, "absent at op " + op + " id " + q);
          } else {
            assertInstanceOf(
                UtxoLookup.Present.class, got, "base present at op " + op + " id " + q);
            assertArrayEquals(bv, ((UtxoLookup.Present) got).value(), "base value at op " + op);
          }
        }
      }
    }
  }
}
