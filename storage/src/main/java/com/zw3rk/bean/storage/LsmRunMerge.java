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

import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;

/** The stateless priority-queue sorted-run merge iterator used by {@link LsmUtxoStore}. */
final class LsmRunMerge {

  private LsmRunMerge() {}

  /** Shared empty value for emitted tombstones (the build ignores a tombstone's value bytes). */
  private static final byte[] EMPTY_TOMBSTONE_VALUE = new byte[0];

  /**
   * A streaming k-way merge of {@code segment} (newest-first): at each key the newest run's value
   * wins; shadowed entries are skipped; tombstones are emitted unless {@code dropTombstones}.
   */
  static Iterator<UtxoRun.RawEntry> mergeIterator(
      List<LsmUtxoStore.RunRef> segment, boolean dropTombstones, LsmUtxoStore.BaseFloor baseFloor) {
    return new Iterator<>() {
      final PriorityQueue<Cursor> pq =
          new PriorityQueue<>(
              Comparator.<Cursor, byte[]>comparing(c -> c.currentKey, UtxoRun::compareKey)
                  .thenComparingInt(c -> c.idx)); // ties: lowest idx = newest run wins
      UtxoRun.RawEntry nextEntry;

      {
        for (int i = 0; i < segment.size(); i++) {
          Cursor c = new Cursor(segment.get(i).run(), i);
          if (c.hasCurrent()) {
            pq.add(c);
          }
        }
        advance();
      }

      @Override
      public boolean hasNext() {
        return nextEntry != null;
      }

      @Override
      public UtxoRun.RawEntry next() {
        if (nextEntry == null) {
          throw new NoSuchElementException();
        }
        UtxoRun.RawEntry e = nextEntry;
        advance();
        return e;
      }

      private void advance() {
        nextEntry = null;
        while (!pq.isEmpty()) {
          Cursor first = pq.poll(); // newest cursor at the smallest key
          byte[] key = first.currentKey;
          UtxoLookup winner = first.run.valueAt(first.pos);
          first.step();
          if (first.hasCurrent()) {
            pq.add(first);
          }
          while (!pq.isEmpty() && UtxoRun.compareKey(pq.peek().currentKey, key) == 0) {
            Cursor shadowed = pq.poll(); // older entry for the same key — dropped
            shadowed.step();
            if (shadowed.hasCurrent()) {
              pq.add(shadowed);
            }
          }
          if (dropTombstones && winner instanceof UtxoLookup.Tombstone) {
            // Oldest level and no base value beneath — drop the tombstone. When there is no base
            // floor at all there is nothing to shadow, so skip the key split entirely.
            if (baseFloor == null) {
              continue;
            }
            byte[] txId = UtxoRun.txIdOf(key);
            long ix = UtxoRun.ixOf(key);
            if (!baseFloor.shadowsBase(txId, ix)) {
              continue;
            }
            nextEntry = new UtxoRun.RawEntry(txId, ix, EMPTY_TOMBSTONE_VALUE, true);
            return;
          }
          // Borrowed entries: the txId split and the run's value bytes are shared, never
          // cloned — the compaction build copies every value byte synchronously.
          byte[] txId = UtxoRun.txIdOf(key);
          long ix = UtxoRun.ixOf(key);
          nextEntry =
              winner instanceof UtxoLookup.Present p
                  ? new UtxoRun.RawEntry(txId, ix, p.value(), false)
                  : new UtxoRun.RawEntry(txId, ix, EMPTY_TOMBSTONE_VALUE, true);
          return;
        }
      }
    };
  }

  /** A position in a run during a merge; caches the current key for the priority queue. */
  private static final class Cursor {
    final UtxoRun run;
    final int idx; // position in the segment (0 = newest)
    final long size;
    long pos;
    byte[] currentKey;

    // Two reusable key buffers, alternated on every step: the tie-break in advance() compares
    // the previous first.currentKey while first.step() reads the next key, so stepping into a
    // single shared buffer would clobber the key under comparison.
    private final byte[] bufA = new byte[UtxoRun.KEY_BYTES];
    private final byte[] bufB = new byte[UtxoRun.KEY_BYTES];
    private boolean useA = true;

    private byte[] nextKeyBuf() {
      byte[] dst = useA ? bufA : bufB;
      useA = !useA;
      return dst;
    }

    Cursor(UtxoRun run, int idx) {
      this.run = run;
      this.idx = idx;
      this.size = run.size();
      this.pos = 0;
      this.currentKey = size > 0 ? run.keyAt(0, nextKeyBuf()) : null;
    }

    boolean hasCurrent() {
      return pos < size;
    }

    void step() {
      pos++;
      currentKey = pos < size ? run.keyAt(pos, nextKeyBuf()) : null;
    }
  }
}
