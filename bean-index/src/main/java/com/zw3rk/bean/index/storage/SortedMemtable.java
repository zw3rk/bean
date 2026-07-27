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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.BinaryOperator;

/**
 * The in-RAM write buffer of the analytics-index LSM (ADR-0025): a sorted multimap of {@code
 * byte[]} keys → values that the fold writes into, flushed to an immutable {@link SortedRun} once
 * it reaches a size budget. Buffering + sorting in RAM is what turns the index's random writes into
 * the run's <b>sequential</b> write — the whole point of the LSM.
 *
 * <p>Three write modes, one per map kind (the store picks):
 *
 * <ul>
 *   <li>{@link #put} — unique-KV maps ({@code matches}, {@code txById}, …): replace any buffered
 *       value (last-write-wins within the buffer).
 *   <li>{@link #add} — multimaps ({@code byAddress}, …): append; a key keeps <b>all</b> its values.
 *   <li>{@link #merge} — accumulators ({@code assetSupply} sum, {@code assetFirstMint} min):
 *       combine with the buffered value via a {@link BinaryOperator} so the fold never reads back
 *       (no random read — the merge finishes at compaction).
 * </ul>
 *
 * <p><b>Ownership:</b> takes the key/value arrays as-is (no defensive copy — the fold hands fresh
 * decoded arrays); callers must not mutate them afterwards. <b>Single-threaded</b> — the fold owns
 * it; not safe for concurrent use.
 */
final class SortedMemtable {

  // Sorted by unsigned-lexicographic key (== the run's order). A key maps to its value list:
  // one element for put/merge, several for a multimap add.
  private final NavigableMap<byte[], List<byte[]>> map = new TreeMap<>(Arrays::compareUnsigned);
  private long bytes; // Σ (keyLen + valLen) over all (key,value) pairs — the flush budget
  private long pairs; // number of (key,value) pairs == records a flush will emit

  /** Replace any buffered value for {@code key} (unique-KV maps). */
  void put(byte[] key, byte[] value) {
    List<byte[]> prev = map.get(key);
    if (prev != null) {
      for (byte[] v : prev) {
        bytes -= (long) key.length + v.length;
        pairs--;
      }
    }
    List<byte[]> one = new ArrayList<>(1);
    one.add(value);
    map.put(key, one);
    bytes += (long) key.length + value.length;
    pairs++;
  }

  /** Append a value to {@code key} (multimaps — a key keeps every value). */
  void add(byte[] key, byte[] value) {
    map.computeIfAbsent(key, k -> new ArrayList<>(2)).add(value);
    bytes += (long) key.length + value.length;
    pairs++;
  }

  /**
   * Combine {@code value} into the buffered value for {@code key} via {@code op} (accumulators).
   */
  void merge(byte[] key, byte[] value, BinaryOperator<byte[]> op) {
    List<byte[]> prev = map.get(key);
    if (prev == null || prev.isEmpty()) {
      List<byte[]> one = new ArrayList<>(1);
      one.add(value);
      map.put(key, one);
      bytes += (long) key.length + value.length;
      pairs++;
    } else {
      byte[] old = prev.get(0);
      byte[] combined = op.apply(old, value);
      prev.set(0, combined);
      bytes += (long) combined.length - old.length;
    }
  }

  /** The newest buffered value for {@code key} (for single-valued maps), or empty. */
  Optional<byte[]> get(byte[] key) {
    List<byte[]> l = map.get(key);
    return (l == null || l.isEmpty()) ? Optional.empty() : Optional.of(l.get(l.size() - 1));
  }

  /** Every buffered value for {@code key} (multimaps). */
  List<byte[]> getAll(byte[] key) {
    List<byte[]> l = map.get(key);
    return l == null ? List.of() : List.copyOf(l);
  }

  /** Buffered values for {@code key}, streamed from a small snapshot of that one key's value list. */
  Iterator<byte[]> values(byte[] key) {
    return getAll(key).iterator();
  }

  /** Buffered entries whose key starts with {@code prefix}, in sorted key order. */
  Iterator<SortedRun.Entry> scan(byte[] prefix) {
    return map.tailMap(prefix, true).entrySet().stream()
        .takeWhile(e -> startsWith(e.getKey(), prefix))
        .flatMap(
            e -> {
              byte[] key = e.getKey();
              List<byte[]> vals = new ArrayList<>(e.getValue());
              vals.sort(Arrays::compareUnsigned);
              return vals.stream().map(v -> new SortedRun.Entry(key, v));
            })
        .iterator();
  }

  void forEachValueBySortedKeys(List<byte[]> sortedKeys, BiConsumer<byte[], byte[]> consumer) {
    for (byte[] key : sortedKeys) {
      get(key).ifPresent(value -> consumer.accept(key, value));
    }
  }

  /** Approximate bytes the buffered entries occupy (drives the flush budget). */
  long byteSize() {
    return bytes;
  }

  /** Number of (key,value) records a flush will emit (sizes the run's bloom filter). */
  long pairCount() {
    return pairs;
  }

  boolean isEmpty() {
    return map.isEmpty();
  }

  /**
   * A sorted iterator over every buffered {@code (key, value)} — ascending by key, then by value —
   * suitable for {@link SortedRun#build}. Snapshots the buffer; safe to {@link #clear} after.
   */
  Iterator<SortedRun.Entry> sortedEntries() {
    return map.entrySet().stream()
        .flatMap(
            e -> {
              byte[] key = e.getKey();
              List<byte[]> vals = new ArrayList<>(e.getValue());
              vals.sort(Arrays::compareUnsigned); // values contiguous + deterministic within a key
              return vals.stream().map(v -> new SortedRun.Entry(key, v));
            })
        .iterator();
  }

  void clear() {
    map.clear();
    bytes = 0;
    pairs = 0;
  }

  private static boolean startsWith(byte[] key, byte[] prefix) {
    if (key.length < prefix.length) {
      return false;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (key[i] != prefix[i]) {
        return false;
      }
    }
    return true;
  }
}
