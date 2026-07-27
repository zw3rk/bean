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
import com.zw3rk.bean.storage.StorageException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.BinaryOperator;
import java.util.function.Consumer;

/**
 * One LSM-backed map of the analytics index (ADR-0025): an in-RAM {@link SortedMemtable} that
 * flushes to immutable {@link SortedRun}s, with a {@link MergePolicy} that says how same-key
 * entries combine at compaction. It replaces an earlier off-heap hash map for the from-genesis
 * build — writes are buffered + flushed <b>sequentially</b> (no random page faults ≫ RAM, no
 * rehashes), so the fold stays CPU-bound and the files sit on the big HDD.
 *
 * <p><b>Writes</b> match the policy: {@link #put} (unique-KV), {@link #add} (multimap), {@link
 * #merge} (accumulator). They go only to the memtable; a full memtable {@link #flush}es to a run.
 * The fold writes <i>only</i> — even an accumulator never reads back (the {@code merge} folds in
 * the memtable, finishing at compaction). <b>Reads</b> gather across the memtable and every run:
 * newest match for unique/multimap, the op-combination of all partial values for an accumulator. A
 * final {@link #compact} collapses the runs to one for fast serving.
 *
 * <p>Single-threaded ownership (the fold / the serving reader). The manifest ({@code
 * <name>.manifest} — next sequence then live run names) is rewritten on flush/compact so the store
 * can be reopened.
 */
public final class LsmSortedStore implements AutoCloseable {

  private final Path dir;
  private final String name;
  private final MergePolicy policy;
  private final Optional<BinaryOperator<byte[]>> accumulateOp; // present iff policy is Accumulate
  private final long flushBudgetBytes;
  private final int bloomBits;

  private SortedMemtable memtable = new SortedMemtable();
  private final List<SortedRun> runs = new ArrayList<>(); // oldest-first; the newest is last
  private long nextSeq;

  private LsmSortedStore(
      Path dir, String name, MergePolicy policy, long flushBudgetBytes, int bloomBits) {
    this.dir = dir;
    this.name = name;
    this.policy = policy;
    this.accumulateOp =
        policy instanceof MergePolicy.Accumulate(var op) ? Optional.of(op) : Optional.empty();
    this.flushBudgetBytes = flushBudgetBytes;
    this.bloomBits = bloomBits;
  }

  /** A fresh store (no runs). The fold builds into a clean directory. */
  public static LsmSortedStore create(
      Path dir, String name, MergePolicy policy, long flushBudgetBytes, int bloomBits)
      throws IOException {
    Files.createDirectories(dir);
    return new LsmSortedStore(dir, name, policy, flushBudgetBytes, bloomBits);
  }

  /** Reopen a built store from its manifest (for serving). */
  public static LsmSortedStore open(Path dir, String name, MergePolicy policy, int bloomBits)
      throws IOException {
    LsmSortedStore s = new LsmSortedStore(dir, name, policy, Long.MAX_VALUE, bloomBits);
    Path manifest = dir.resolve(name + ".manifest");
    if (Files.exists(manifest)) {
      List<String> lines = Files.readAllLines(manifest);
      s.nextSeq = Long.parseLong(lines.get(0).trim());
      for (int i = 1; i < lines.size(); i++) {
        s.runs.add(SortedRun.open(dir, lines.get(i).trim()));
      }
    }
    return s;
  }

  // ------------------------------------------------------------------ writes

  // Writes are drop-in (no checked exception): they only touch the in-RAM
  // memtable; the occasional flush's IOException surfaces as an UncheckedIOException (a disk error
  // mid-fold is fatal anyway).

  /** Unique-KV write: replace any value for {@code key}. */
  public void put(byte[] key, byte[] value) {
    memtable.put(key, value);
    maybeFlush();
  }

  /** Multimap write: append {@code value} to {@code key}'s values. */
  public void add(byte[] key, byte[] value) {
    memtable.add(key, value);
    maybeFlush();
  }

  /** Accumulator write: fold {@code value} into {@code key}'s value via the store's op. */
  public void merge(byte[] key, byte[] value) {
    memtable.merge(
        key,
        value,
        accumulateOp.orElseThrow(
            () -> new StorageException("merge() needs an Accumulate policy (" + name + ")")));
    maybeFlush();
  }

  private void maybeFlush() {
    if (memtable.byteSize() >= flushBudgetBytes) {
      try {
        flush();
      } catch (IOException e) {
        throw new UncheckedIOException("flush failed (" + name + ")", e);
      }
    }
  }

  // ------------------------------------------------------------------- reads

  /** The value for {@code key}: the op-combination across runs for an accumulator, else newest. */
  public Optional<byte[]> get(byte[] key) {
    if (accumulateOp.isPresent()) {
      BinaryOperator<byte[]> op = accumulateOp.get();
      byte[] acc = memtable.get(key).orElse(null);
      for (SortedRun run : runs) { // each run holds ≤1 partial value for the key
        Optional<byte[]> r = run.get(key);
        if (r.isPresent()) {
          acc = (acc == null) ? r.get() : op.apply(acc, r.get());
        }
      }
      return Optional.ofNullable(acc);
    }
    Optional<byte[]> m = memtable.get(key); // memtable is newest
    if (m.isPresent()) {
      return m;
    }
    for (int i = runs.size() - 1; i >= 0; i--) { // runs newest-first
      Optional<byte[]> r = runs.get(i).get(key);
      if (r.isPresent()) {
        return r;
      }
    }
    return Optional.empty();
  }

  /** Every distinct value for {@code key} across the memtable and all runs (a multimap query). */
  public List<byte[]> getAll(byte[] key) {
    TreeSet<byte[]> distinct = new TreeSet<>(Arrays::compareUnsigned);
    distinct.addAll(memtable.getAll(key));
    for (SortedRun run : runs) {
      distinct.addAll(run.getAll(key));
    }
    return new ArrayList<>(distinct);
  }

  /**
   * Stream values stored exactly under {@code key}.
   *
   * <p>This avoids materializing high-fan-out multimap queries such as a DEX pool policy audit. It
   * does not perform cross-run distinct de-duplication; compacted read-only stores have already
   * applied the store's merge policy. Use {@link #getAll(byte[])} when exact de-duplicated list
   * semantics are required on an un-compacted store.
   */
  public void forEachValue(byte[] key, Consumer<byte[]> consumer) {
    memtable.values(key).forEachRemaining(consumer);
    for (SortedRun run : runs) {
      run.values(key).forEachRemaining(consumer);
    }
  }

  /**
   * Stream entries whose key starts with {@code prefix}.
   *
   * <p>This is for compacted read-only high-fan-out secondary indexes where the caller needs a
   * narrower range than an exact key, for example an asset-name label under one policy. Like
   * {@link #forEachValue(byte[], Consumer)}, it does not de-duplicate across un-compacted runs.
   */
  public void forEachEntryWithKeyPrefix(byte[] prefix, BiConsumer<byte[], byte[]> consumer) {
    memtable.scan(prefix).forEachRemaining(e -> consumer.accept(e.key(), e.value()));
    for (SortedRun run : runs) {
      run.scan(prefix).forEachRemaining(e -> consumer.accept(e.key(), e.value()));
    }
  }

  /**
   * Stream values for exact keys after sorting and de-duplicating the requested keys.
   *
   * <p>For compacted read-only stores this turns many random exact lookups into one monotonic pass per
   * run. It is intended for unique-key side tables such as {@code matches}; for un-compacted stores
   * duplicate key appearances across runs can still be emitted.
   */
  public void forEachValueBySortedKeys(List<byte[]> keys, BiConsumer<byte[], byte[]> consumer) {
    if (keys.isEmpty()) {
      return;
    }
    TreeSet<byte[]> sorted = new TreeSet<>(Arrays::compareUnsigned);
    sorted.addAll(keys);
    List<byte[]> unique = new ArrayList<>(sorted);
    memtable.forEachValueBySortedKeys(unique, consumer);
    for (SortedRun run : runs) {
      run.forEachValueBySortedKeys(unique, consumer);
    }
  }

  /** Whether {@code key} has any value (across the memtable and runs). */
  public boolean containsKey(byte[] key) {
    if (memtable.get(key).isPresent()) {
      return true;
    }
    for (SortedRun run : runs) {
      if (run.get(key).isPresent()) {
        return true;
      }
    }
    return false;
  }

  /**
   * Total records across the memtable + runs (key,value pairs — for a multimap, &gt; distinct
   * keys).
   */
  public long size() {
    long n = memtable.pairCount();
    for (SortedRun run : runs) {
      n += run.size();
    }
    return n;
  }

  /** Distinct keys across the memtable + runs (a merged scan — for memory/diagnostic reports). */
  public long distinctKeyCount() {
    List<Iterator<Entry>> inputs = new ArrayList<>(runs.size() + 1);
    inputs.add(memtable.sortedEntries());
    for (SortedRun run : runs) {
      inputs.add(run.all());
    }
    Iterator<Entry> it = SortedMerge.merge(inputs, policy);
    long count = 0;
    byte[] prev = null;
    while (it.hasNext()) {
      byte[] k = it.next().key();
      if (prev == null || !Arrays.equals(prev, k)) {
        count++;
        prev = k;
      }
    }
    return count;
  }

  /** Approximate off-heap bytes (run data + index segments, plus the buffered memtable). */
  public long bytesUsed() {
    long n = memtable.byteSize();
    for (SortedRun run : runs) {
      n += run.byteSize();
    }
    return n;
  }

  /** Every policy-reduced entry in sorted order — a full scan for exports / cross-checks. */
  public Iterator<Entry> entries() {
    List<Iterator<Entry>> inputs = new ArrayList<>(runs.size() + 1);
    inputs.add(memtable.sortedEntries());
    for (SortedRun run : runs) {
      inputs.add(run.all());
    }
    return SortedMerge.merge(inputs, policy);
  }

  /** Visit every policy-reduced entry — a full scan for snapshots / oracle cross-checks. */
  public void forEach(BiConsumer<byte[], byte[]> consumer) {
    entries().forEachRemaining(e -> consumer.accept(e.key(), e.value()));
  }

  // --------------------------------------------------------------- lifecycle

  /** Flush the memtable to a new run (no-op if empty). */
  public void flush() throws IOException {
    if (memtable.isEmpty()) {
      return;
    }
    String runName = name + "-" + (nextSeq++);
    SortedRun run =
        SortedRun.build(dir, runName, memtable.sortedEntries(), memtable.pairCount(), bloomBits);
    runs.add(run);
    memtable = new SortedMemtable();
    writeManifest();
  }

  /** Merge every run (and the memtable) into one run — for fast serving after the build. */
  public void compact() throws IOException {
    flush();
    if (runs.size() <= 1) {
      return;
    }
    List<java.util.Iterator<Entry>> inputs = new ArrayList<>(runs.size());
    long total = 0;
    for (SortedRun r : runs) {
      inputs.add(r.all());
      total += r.size();
    }
    String mergedName = name + "-" + (nextSeq++);
    SortedRun merged =
        SortedRun.build(dir, mergedName, SortedMerge.merge(inputs, policy), total, bloomBits);
    List<SortedRun> old = new ArrayList<>(runs);
    runs.clear();
    runs.add(merged);
    writeManifest();
    for (SortedRun r : old) { // close + delete only after the manifest points at the merged run
      r.close();
      deleteRunFiles(r.name());
    }
  }

  /** Live run count (1 after {@link #compact}) — for tests / diagnostics. */
  public int runCount() {
    return runs.size();
  }

  private void writeManifest() throws IOException {
    List<String> lines = new ArrayList<>(runs.size() + 1);
    lines.add(Long.toString(nextSeq));
    for (SortedRun r : runs) {
      lines.add(r.name());
    }
    Path tmp = dir.resolve(name + ".manifest.tmp");
    Files.write(tmp, lines);
    Files.move(
        tmp,
        dir.resolve(name + ".manifest"),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
  }

  private void deleteRunFiles(String runName) throws IOException {
    Files.deleteIfExists(dir.resolve(runName + ".sdat"));
    Files.deleteIfExists(dir.resolve(runName + ".sidx"));
    Files.deleteIfExists(dir.resolve(runName + ".sbloom"));
  }

  @Override
  public void close() {
    try {
      flush();
    } catch (IOException e) {
      throw new UncheckedIOException("close flush failed (" + name + ")", e);
    }
    for (SortedRun r : runs) {
      r.close();
    }
  }
}
