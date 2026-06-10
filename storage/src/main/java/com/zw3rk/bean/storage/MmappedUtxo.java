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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;

/**
 * UTxO map backed by a memory-mapped sorted index for O(log n) lookups
 * with near-zero heap overhead.
 *
 * <p>Uses {@link MappedByteBuffer} (JDK 1.4+) — no Foreign Function & Memory
 * API needed. Each entry is a fixed-size 80-byte record sorted by (txId,
 * index). A heap-side write buffer collects pending mutations; {@link
 * #compact()} merges them into the mmap'd index.
 */
public final class MmappedUtxo extends AbstractMap<Transaction.Input, UtxoEntry> {

  static final int ENTRY = 80; // 32(txId) + 8(index) + 8(coin) + 28(cred) + 4(pad)
  private final MappedByteBuffer buf;
  private long size;
  private final Map<Transaction.Input, UtxoEntry> pending = new HashMap<>();
  private final Set<Transaction.Input> removals = new HashSet<>();

  public MmappedUtxo(Path file, long preallocate) throws IOException {
    var fc = FileChannel.open(file,
        StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
    long len = Math.max(fc.size(), preallocate * ENTRY);
    if (fc.size() < len) fc.truncate(len);
    this.buf = fc.map(FileChannel.MapMode.READ_WRITE, 0, len);
    this.size = countEntries();
  }

  private long countEntries() {
    for (long i = 0; i < buf.capacity() / ENTRY; i++) {
      if (readTxId(i)[0] == 0 && readIndex(i) == 0) return i;
    }
    return buf.capacity() / ENTRY;
  }

  // ---- Map interface ----
  @Override public int size() { return (int) size + pending.size() - (int)removals.stream().filter(k -> search(k) != null).count(); }
  @Override public boolean isEmpty() { return size == 0 && pending.isEmpty(); }

  @Override public UtxoEntry get(Object key) {
    if (!(key instanceof Transaction.Input k)) return null;
    if (removals.contains(k)) return null;
    var p = pending.get(k);
    return p != null ? p : search(k);
  }

  @Override public UtxoEntry put(Transaction.Input k, UtxoEntry v) { removals.remove(k); return pending.put(k, v); }

  @Override public UtxoEntry remove(Object key) {
    if (!(key instanceof Transaction.Input k)) return null;
    pending.remove(k);
    removals.add(k);
    return null; // old value not tracked
  }

  @Override public boolean containsKey(Object key) { return get(key) != null; }

  @Override public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
    throw new UnsupportedOperationException("entrySet not supported on mmap'd UTxO");
  }

  // ---- Search ----
  private UtxoEntry search(Transaction.Input key) {
    long lo = 0, hi = size - 1;
    while (lo <= hi) {
      long mid = (lo + hi) >>> 1;
      int cmp = compare(mid, key);
      if (cmp < 0) lo = mid + 1;
      else if (cmp > 0) hi = mid - 1;
      else return readUtxo(mid);
    }
    return null;
  }

  private int compare(long i, Transaction.Input key) {
    byte[] id = readTxId(i);
    byte[] kid = key.txId();
    for (int j = 0; j < 32; j++) {
      int c = (id[j] & 0xFF) - (kid[j] & 0xFF);
      if (c != 0) return c;
    }
    return Long.compare(readIndex(i), key.index());
  }

  private byte[] readTxId(long i) { byte[] b = new byte[32]; buf.get((int)(i * ENTRY), b, 0, 32); return b; }
  private long readIndex(long i) { return buf.getLong((int)(i * ENTRY + 32)); }

  private UtxoEntry readUtxo(long i) {
    long base = i * ENTRY;
    long coin = buf.getLong((int)(base + 40));
    byte[] cred = new byte[28];
    buf.get((int)(base + 48), cred, 0, 28);
    return new UtxoEntry(coin, Credential.keyHash(cred), MultiAsset.EMPTY);
  }

  private void writeEntry(long i, Transaction.Input k, UtxoEntry v) {
    long base = i * ENTRY;
    buf.put((int)base, k.txId(), 0, 32);
    buf.putLong((int)(base + 32), k.index());
    buf.putLong((int)(base + 40), v.coin());
    byte[] cred = v.paymentCredential() != null ? v.paymentCredential().hash() : new byte[28];
    buf.put((int)(base + 48), cred, 0, Math.min(28, cred.length));
  }

  // ---- Compaction ----
  public void compact() {
    if (pending.isEmpty() && removals.isEmpty()) return;
    var all = new ArrayList<SortKey>();
    for (long i = 0; i < size; i++) {
      var k = new Transaction.Input(readTxId(i), readIndex(i));
      if (!removals.contains(k) && !pending.containsKey(k))
        all.add(new SortKey(k, readUtxo(i)));
    }
    for (var e : pending.entrySet()) all.add(new SortKey(e.getKey(), e.getValue()));
    Collections.sort(all);
    size = all.size();
    for (int i = 0; i < all.size(); i++) writeEntry(i, all.get(i).key, all.get(i).value);
    pending.clear();
    removals.clear();
  }

  private record SortKey(Transaction.Input key, UtxoEntry value) implements Comparable<SortKey> {
    public int compareTo(SortKey o) {
      int c = Arrays.compare(key.txId(), o.key.txId());
      return c != 0 ? c : Long.compare(key.index(), o.key.index());
    }
  }

  /** Factory: create a mmap-backed LedgerDb (node-app calls this). */
  public static com.zw3rk.bean.ledger.conway.LedgerDb createLedgerDb(
      Path file, long preallocate,
      com.zw3rk.bean.ledger.conway.LedgerPoint start, int k) throws IOException {
    return new com.zw3rk.bean.ledger.conway.LedgerDb(
        new MmappedUtxo(file, preallocate), start, k);
  }
}
