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
package com.zw3rk.bean.index.storage;

import com.zw3rk.bean.index.storage.SortedRun.Entry;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;

/**
 * The k-way merge at the heart of LSM compaction (ADR-0025): merge several sorted {@code (key,
 * value)} streams (runs, oldest-to-newest, plus the memtable) into one sorted stream, then reduce
 * the entries sharing a key by a {@link MergePolicy}. The output is itself sorted, so it feeds
 * straight back into {@link SortedRun#build} — sequential read, sequential write, no random I/O,
 * independent of total size. That is what makes the build CPU-bound regardless of RAM.
 *
 * <p>Each input must already be sorted ascending by {@code (key, value)} — a run is (built that
 * way) and the memtable's {@link SortedMemtable#sortedEntries} is. Within a key, values arrive
 * sorted, so {@link MergePolicy.KeepAll} dedups adjacent equals and the reduction is deterministic.
 */
final class SortedMerge {

  private SortedMerge() {}

  private static final Comparator<Cursor> BY_KEY_THEN_VALUE =
      (a, b) -> {
        int c = Arrays.compareUnsigned(a.head.key(), b.head.key());
        return c != 0 ? c : Arrays.compareUnsigned(a.head.value(), b.head.value());
      };

  /** A live input: its iterator and the next (peeked) entry. */
  private record Cursor(Iterator<Entry> it, Entry head) {}

  /** Merge {@code inputs} into one sorted stream, reducing same-key entries by {@code policy}. */
  static Iterator<Entry> merge(List<Iterator<Entry>> inputs, MergePolicy policy) {
    return new GroupingIterator(kwayMerge(inputs), policy);
  }

  /** The raw sorted union of {@code inputs} (no policy) — a min-heap k-way merge. */
  private static Iterator<Entry> kwayMerge(List<Iterator<Entry>> inputs) {
    PriorityQueue<Cursor> pq = new PriorityQueue<>(BY_KEY_THEN_VALUE);
    for (Iterator<Entry> it : inputs) {
      if (it.hasNext()) {
        pq.add(new Cursor(it, it.next()));
      }
    }
    return new Iterator<>() {
      @Override
      public boolean hasNext() {
        return !pq.isEmpty();
      }

      @Override
      public Entry next() {
        Cursor c = pq.poll();
        if (c == null) {
          throw new NoSuchElementException();
        }
        if (c.it.hasNext()) {
          pq.add(new Cursor(c.it, c.it.next()));
        }
        return c.head;
      }
    };
  }

  /** Groups the merged stream by key and applies the policy to each group. */
  private static final class GroupingIterator implements Iterator<Entry> {
    private final Iterator<Entry> src;
    private final MergePolicy policy;
    private Entry lookahead; // next un-grouped entry from src, or null at end
    private final Deque<Entry> pending = new ArrayDeque<>(); // policy outputs for the current group

    GroupingIterator(Iterator<Entry> src, MergePolicy policy) {
      this.src = src;
      this.policy = policy;
      this.lookahead = src.hasNext() ? src.next() : null;
    }

    @Override
    public boolean hasNext() {
      fill();
      return !pending.isEmpty();
    }

    @Override
    public Entry next() {
      fill();
      if (pending.isEmpty()) {
        throw new NoSuchElementException();
      }
      return pending.poll();
    }

    private void fill() {
      if (!pending.isEmpty() || lookahead == null) {
        return;
      }
      byte[] key = lookahead.key();
      List<byte[]> values = new ArrayList<>(); // all values for this key, in sorted order
      while (lookahead != null && Arrays.equals(lookahead.key(), key)) {
        values.add(lookahead.value());
        lookahead = src.hasNext() ? src.next() : null;
      }
      for (byte[] v : reduce(key, values, policy)) {
        pending.add(new Entry(key, v));
      }
    }
  }

  /** Reduce a key's (sorted) values per the policy to the values to emit. */
  private static List<byte[]> reduce(byte[] key, List<byte[]> values, MergePolicy policy) {
    return switch (policy) {
      case MergePolicy.KeepFirst ignored -> List.of(values.get(0)); // collisions are equal anyway
      case MergePolicy.Accumulate(var op) -> {
        byte[] acc = values.get(0);
        for (int i = 1; i < values.size(); i++) {
          acc = op.apply(acc, values.get(i));
        }
        yield List.of(acc);
      }
      case MergePolicy.KeepAll ignored -> {
        List<byte[]> out = new ArrayList<>(values.size());
        byte[] prev = null;
        for (byte[] v : values) { // values are sorted, so exact duplicates are adjacent
          if (prev == null || !Arrays.equals(prev, v)) {
            out.add(v);
          }
          prev = v;
        }
        yield out;
      }
    };
  }
}
