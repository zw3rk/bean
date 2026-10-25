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

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The in-memory write buffer of {@link LsmUtxoStore} — the LSM "memtable". It holds the volatile
 * window of UTxO changes (puts and tombstoned deletes) not yet flushed to an on-disk {@link
 * UtxoRun}, keyed and kept sorted by {@link Key} so a flush feeds the run builder a sorted stream
 * and (later) range scans are cheap.
 *
 * <p>Each entry is tagged with the <b>slot</b> at which it was written. A {@link #collectSettled
 * flush} moves entries at or below a settled slot (older than the rollback window) into a run and
 * {@link #removeSettled drops} them from the heap — the mechanism that bounds the memtable (and
 * thus the JVM heap and GC churn) to the volatile window regardless of how much chain has been
 * processed.
 *
 * <p><b>Threading.</b> A {@link ConcurrentSkipListMap} backs lock-free concurrent reads; the writes
 * ({@link #put}/{@link #delete}/{@link #remove}/{@link #removeSettled}) are driven by a single
 * writer (the block-application thread), matching {@code LsmUtxoStore}'s contract.
 *
 * <p><b>Value ownership.</b> {@link #put} stores the value array <i>by reference</i> (the block
 * path passes a fresh slice); callers must not mutate it afterwards, and {@link #get} returns that
 * same reference (treat it as read-only). The run builder copies the bytes into the file on flush.
 */
public final class MemTable {

  private static final byte[] EMPTY = new byte[0];

  /** Rough per-entry heap cost (Key + 32B txId + Entry + skiplist node) for the budget figure. */
  private static final long ENTRY_OVERHEAD = 96;

  /**
   * A stored value: present bytes or a tombstone, tagged with the writing slot. The {@link
   * UtxoLookup} is built once on insertion and shared by every read, instead of allocating a fresh
   * {@code Present} per lookup.
   */
  private record Entry(byte[] value, boolean tombstone, long slot, UtxoLookup lookup) {
    static Entry present(byte[] value, long slot) {
      return new Entry(value, false, slot, new UtxoLookup.Present(value));
    }

    static Entry tombstone(long slot) {
      return new Entry(EMPTY, true, slot, UtxoLookup.TOMBSTONE);
    }
  }

  /**
   * A UTxO key: a 32-byte transaction id and a non-negative output index. {@link #owned} clones the
   * id (for insertion — the map must own its keys); {@link #probe} borrows it (for lookups — a
   * short-lived query key that never enters the map). Ordering matches {@link UtxoRun}'s on-disk
   * key order ({@code txId} as unsigned bytes, then {@code ix} numerically).
   */
  private static final class Key implements Comparable<Key> {
    byte[] txId;
    long ix;

    private Key(byte[] txId, long ix) {
      this.txId = txId;
      this.ix = ix;
    }

    /**
     * Reusable thread-local probe: lookups ({@link #probe}) borrow this instead of allocating a key
     * per read. Never enters the map — insertion paths ({@link #owned}, {@link #toOwned}) always
     * allocate — and never escapes the calling thread, so sharing is safe. The fields are non-final
     * only for this reuse.
     */
    private static final ThreadLocal<Key> PROBE =
        ThreadLocal.withInitial(() -> new Key(new byte[32], 0L));

    private static void validate(byte[] txId, long ix) {
      if (txId.length != 32) {
        throw new IllegalArgumentException("txId must be 32 bytes, was " + txId.length);
      }
      if (ix < 0) {
        throw new IllegalArgumentException("ix must be non-negative, was " + ix);
      }
    }

    /** An owning key: clones {@code txId}. For insertion. */
    static Key owned(byte[] txId, long ix) {
      byte[] copy = txId.clone();
      validate(copy, ix);
      return new Key(copy, ix);
    }

    /** A borrowing key: shares {@code txId} without cloning. For lookups only. */
    static Key probe(byte[] txId, long ix) {
      validate(txId, ix);
      Key p = PROBE.get();
      p.txId = txId;
      p.ix = ix;
      return p;
    }

    /** An owning copy of this key, for the one insertion path that first probed. */
    Key toOwned() {
      // Already validated when probed; the clone keeps the length, the ix is unchanged.
      return new Key(txId.clone(), ix);
    }

    byte[] txId() {
      return txId;
    }

    long ix() {
      return ix;
    }

    @Override
    public int compareTo(Key o) {
      int c = java.util.Arrays.compareUnsigned(txId, o.txId);
      return c != 0 ? c : Long.compare(ix, o.ix); // ix >= 0, so signed compare == numeric order
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Key k && ix == k.ix && java.util.Arrays.equals(txId, k.txId);
    }

    @Override
    public int hashCode() {
      return 31 * java.util.Arrays.hashCode(txId) + Long.hashCode(ix);
    }
  }

  private final ConcurrentSkipListMap<Key, Entry> map = new ConcurrentSkipListMap<>();
  private final AtomicLong approxBytes = new AtomicLong();

  /** Insert/overwrite the present value at {@code (txId, ix)} written at {@code slot}. */
  public void put(byte[] txId, long ix, byte[] value, long slot) {
    Entry prev = map.put(Key.owned(txId, ix), Entry.present(value, slot));
    approxBytes.addAndGet(entryBytes(value.length) - prevBytes(prev));
  }

  /**
   * Mark {@code (txId, ix)} deleted (a tombstone) as of {@code slot} — shadows any value in a run.
   */
  public void delete(byte[] txId, long ix, long slot) {
    Entry prev = map.put(Key.owned(txId, ix), Entry.tombstone(slot));
    approxBytes.addAndGet(entryBytes(0) - prevBytes(prev));
  }

  /**
   * Spend {@code (txId, ix)} at {@code slot}: a present entry written strictly after {@code
   * flushedFrontier} is known never to have reached a run, so it is removed outright; anything else
   * is tombstoned. A single probe key and a single skip-list operation — the same verdict the
   * {@code isPresentWrittenAfter}/{@code remove}/{@code delete} sequence reaches.
   */
  public void spend(byte[] txId, long ix, long slot, long flushedFrontier) {
    Key k = Key.probe(txId, ix);
    Entry existing = map.get(k);
    if (existing != null && !existing.tombstone && existing.slot > flushedFrontier) {
      Entry prev = map.remove(k);
      if (prev != null) {
        approxBytes.addAndGet(-(entryBytes(prev.tombstone ? 0 : prev.value.length)));
      }
    } else {
      Entry prev = map.put(k.toOwned(), Entry.tombstone(slot));
      approxBytes.addAndGet(entryBytes(0) - prevBytes(prev));
    }
  }

  /** Drop {@code (txId, ix)} from the memtable entirely (an unflushed create that is now spent). */
  public void remove(byte[] txId, long ix) {
    Entry prev = map.remove(Key.probe(txId, ix));
    if (prev != null) {
      approxBytes.addAndGet(-(entryBytes(prev.tombstone ? 0 : prev.value.length)));
    }
  }

  /**
   * Drop every entry — a hard reset of the volatile window (used by {@link LsmUtxoStore#truncate}).
   */
  public void clear() {
    map.clear();
    approxBytes.set(0);
  }

  /** The 3-state lookup at {@code (txId, ix)} within this memtable layer. */
  public UtxoLookup get(byte[] txId, long ix) {
    Entry e = map.get(Key.probe(txId, ix));
    if (e == null) {
      return UtxoLookup.ABSENT;
    }
    return e.lookup();
  }

  /**
   * The 3-state presence at {@code (txId, ix)} without allocating: {@code 0} when absent, {@code
   * -1} when tombstoned, {@code 1} when present.
   */
  int probePresence(byte[] txId, long ix) {
    Entry e = map.get(Key.probe(txId, ix));
    if (e == null) {
      return 0;
    }
    return e.tombstone() ? -1 : 1;
  }

  /**
   * Whether {@code (txId, ix)} holds a present value written strictly after {@code slot}. {@link
   * LsmUtxoStore#delete} asks this with the flushed frontier: only such an entry is known never to
   * have reached a run.
   */
  public boolean isPresentWrittenAfter(byte[] txId, long ix, long slot) {
    Entry e = map.get(Key.probe(txId, ix));
    return e != null && !e.tombstone && e.slot > slot;
  }

  /** A 40-byte key paired with its lookup state — the unit of a sorted memtable scan. */
  public record KeyLookup(byte[] key, UtxoLookup value) {}

  /**
   * A snapshot of the memtable as 40-byte keys → lookup, in key order (matching a {@link UtxoRun}'s
   * on-disk order), so it can be the newest source of a full merge scan. The memtable is bounded to
   * the volatile window, so materialising it is cheap.
   */
  public List<KeyLookup> snapshotSorted() {
    List<KeyLookup> out = new ArrayList<>(map.size());
    for (Map.Entry<Key, Entry> e : map.entrySet()) {
      Entry v = e.getValue();
      Key k = e.getKey();
      out.add(new KeyLookup(UtxoRun.key(k.txId(), k.ix()), v.lookup()));
    }
    return out;
  }

  /**
   * The number of live entries (present + tombstones). O(n) for a skiplist — use in
   * tests/diagnostics.
   */
  public long size() {
    return map.size();
  }

  /** Approximate heap footprint in bytes (O(1)) — the figure a budget-driven flush would watch. */
  public long approxBytes() {
    return approxBytes.get();
  }

  /**
   * Collect, in key order, every entry written at or before {@code settledSlot} as run entries —
   * <i>without</i> removing them (the caller builds the run first, then {@link #removeSettled
   * drops} them once the run is durable, so a concurrent reader never sees a gap).
   */
  public List<UtxoRun.Entry> collectSettled(long settledSlot) {
    List<UtxoRun.Entry> out = new ArrayList<>();
    for (Map.Entry<Key, Entry> e : map.entrySet()) {
      Entry v = e.getValue();
      if (v.slot <= settledSlot) {
        Key k = e.getKey();
        out.add(
            v.tombstone
                ? UtxoRun.Entry.tombstone(k.txId(), k.ix())
                : UtxoRun.Entry.of(k.txId(), k.ix(), v.value));
      }
    }
    return out; // skiplist iteration is in Key order == UtxoRun key order
  }

  /**
   * Zero-copy sibling of {@link #collectSettled}: the same settled entries as {@link
   * UtxoRun.RawEntry} sharing the memtable's key/value arrays (no {@code txId}/{@code value}
   * clones). The caller ({@link LsmUtxoStore#flush}) builds the run synchronously — copying every
   * value byte into the run file — before {@link #removeSettled} drops the keys, so the sharing
   * never outlives the memtable entries.
   */
  /**
   * The number of entries at or below {@code watermarkSlot} — the exact {@code count} the streaming
   * {@link #settledRawIterator} sink needs, counted without materialising the entries.
   */
  long countSettled(long watermarkSlot) {
    long count = 0;
    for (Entry v : map.values()) {
      if (v.slot <= watermarkSlot) {
        count++;
      }
    }
    return count;
  }

  /**
   * The settled entries as a lazy {@link UtxoRun.RawEntry} stream in key order (the skiplist's
   * iteration order): the same sharing as {@link #collectSettledRaw} — key/value arrays shared,
   * never cloned — with no intermediate list. The caller builds the run synchronously before {@code
   * removeSettled} drops the keys.
   */
  java.util.Iterator<UtxoRun.RawEntry> settledRawIterator(long watermarkSlot) {
    java.util.Iterator<Map.Entry<Key, Entry>> it = map.entrySet().iterator();
    return new java.util.Iterator<>() {
      private UtxoRun.RawEntry next;

      {
        advance();
      }

      private void advance() {
        next = null;
        while (it.hasNext()) {
          Map.Entry<Key, Entry> e = it.next();
          Entry v = e.getValue();
          if (v.slot <= watermarkSlot) {
            Key k = e.getKey();
            next = new UtxoRun.RawEntry(k.txId(), k.ix(), v.value, v.tombstone);
            return;
          }
        }
      }

      @Override
      public boolean hasNext() {
        return next != null;
      }

      @Override
      public UtxoRun.RawEntry next() {
        if (next == null) {
          throw new java.util.NoSuchElementException();
        }
        UtxoRun.RawEntry out = next;
        advance();
        return out;
      }
    };
  }

  List<UtxoRun.RawEntry> collectSettledRaw(long settledSlot) {
    List<UtxoRun.RawEntry> out = new ArrayList<>();
    for (Map.Entry<Key, Entry> e : map.entrySet()) {
      Entry v = e.getValue();
      if (v.slot <= settledSlot) {
        Key k = e.getKey();
        out.add(new UtxoRun.RawEntry(k.txId(), k.ix(), v.value, v.tombstone));
      }
    }
    return out; // skiplist iteration is in Key order == UtxoRun key order
  }

  /**
   * Remove every entry still written at or before {@code settledSlot}. Re-checks the slot per entry
   * so a key updated past {@code settledSlot} after {@link #collectSettled} is kept. Returns the
   * count removed.
   */
  public int removeSettled(long settledSlot) {
    int n = 0;
    for (Iterator<Map.Entry<Key, Entry>> it = map.entrySet().iterator(); it.hasNext(); ) {
      Entry v = it.next().getValue();
      if (v.slot <= settledSlot) {
        approxBytes.addAndGet(-(entryBytes(v.tombstone ? 0 : v.value.length)));
        it.remove();
        n++;
      }
    }
    return n;
  }

  private static long entryBytes(int valueLen) {
    return ENTRY_OVERHEAD + valueLen;
  }

  private static long prevBytes(Entry prev) {
    return prev == null ? 0 : entryBytes(prev.tombstone ? 0 : prev.value.length);
  }
}
