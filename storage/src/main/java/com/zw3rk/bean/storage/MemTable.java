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
 * UtxoRun}, keyed and kept sorted by {@link UtxoKey} so a flush feeds the run builder a sorted
 * stream and (later) range scans are cheap.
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

  /**
   * Rough per-entry heap cost (UtxoKey + 32B txId + Entry + skiplist node) for the budget figure.
   */
  private static final long ENTRY_OVERHEAD = 96;

  /** A stored value: present bytes or a tombstone, tagged with the writing slot. */
  private record Entry(byte[] value, boolean tombstone, long slot) {}

  private final ConcurrentSkipListMap<UtxoKey, Entry> map = new ConcurrentSkipListMap<>();
  private final AtomicLong approxBytes = new AtomicLong();

  /** Insert/overwrite the present value at {@code (txId, ix)} written at {@code slot}. */
  public void put(byte[] txId, long ix, byte[] value, long slot) {
    Entry prev = map.put(new UtxoKey(txId, ix), new Entry(value, false, slot));
    approxBytes.addAndGet(entryBytes(value.length) - prevBytes(prev));
  }

  /**
   * Mark {@code (txId, ix)} deleted (a tombstone) as of {@code slot} — shadows any value in a run.
   */
  public void delete(byte[] txId, long ix, long slot) {
    Entry prev = map.put(new UtxoKey(txId, ix), new Entry(EMPTY, true, slot));
    approxBytes.addAndGet(entryBytes(0) - prevBytes(prev));
  }

  /**
   * Spend {@code (txId, ix)} at {@code slot}: a present entry written strictly after {@code
   * flushedFrontier} is known never to have reached a run, so it is removed outright; anything else
   * is tombstoned. A single {@link UtxoKey} and a single skip-list operation — the same verdict the
   * {@code isPresentWrittenAfter}/{@code remove}/{@code delete} sequence reaches.
   */
  public void spend(byte[] txId, long ix, long slot, long flushedFrontier) {
    UtxoKey k = new UtxoKey(txId, ix);
    Entry existing = map.get(k);
    if (existing != null && !existing.tombstone && existing.slot > flushedFrontier) {
      Entry prev = map.remove(k);
      if (prev != null) {
        approxBytes.addAndGet(-(entryBytes(prev.tombstone ? 0 : prev.value.length)));
      }
    } else {
      Entry prev = map.put(k, new Entry(EMPTY, true, slot));
      approxBytes.addAndGet(entryBytes(0) - prevBytes(prev));
    }
  }

  /** Drop {@code (txId, ix)} from the memtable entirely (an unflushed create that is now spent). */
  public void remove(byte[] txId, long ix) {
    Entry prev = map.remove(new UtxoKey(txId, ix));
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
    Entry e = map.get(new UtxoKey(txId, ix));
    if (e == null) {
      return UtxoLookup.ABSENT;
    }
    return e.tombstone ? UtxoLookup.TOMBSTONE : new UtxoLookup.Present(e.value);
  }

  /**
   * Whether {@code (txId, ix)} holds a present value written strictly after {@code slot}. {@link
   * LsmUtxoStore#delete} asks this with the flushed frontier: only such an entry is known never to
   * have reached a run.
   */
  public boolean isPresentWrittenAfter(byte[] txId, long ix, long slot) {
    Entry e = map.get(new UtxoKey(txId, ix));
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
    for (Map.Entry<UtxoKey, Entry> e : map.entrySet()) {
      Entry v = e.getValue();
      UtxoKey k = e.getKey();
      out.add(
          new KeyLookup(
              UtxoRun.key(k.txId(), k.ix()),
              v.tombstone ? UtxoLookup.TOMBSTONE : new UtxoLookup.Present(v.value)));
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
    for (Map.Entry<UtxoKey, Entry> e : map.entrySet()) {
      Entry v = e.getValue();
      if (v.slot <= settledSlot) {
        UtxoKey k = e.getKey();
        out.add(
            v.tombstone
                ? UtxoRun.Entry.tombstone(k.txId(), k.ix())
                : UtxoRun.Entry.of(k.txId(), k.ix(), v.value));
      }
    }
    return out; // skiplist iteration is in UtxoKey order == UtxoRun key order
  }

  /**
   * Remove every entry still written at or before {@code settledSlot}. Re-checks the slot per entry
   * so a key updated past {@code settledSlot} after {@link #collectSettled} is kept. Returns the
   * count removed.
   */
  public int removeSettled(long settledSlot) {
    int n = 0;
    for (Iterator<Map.Entry<UtxoKey, Entry>> it = map.entrySet().iterator(); it.hasNext(); ) {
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
