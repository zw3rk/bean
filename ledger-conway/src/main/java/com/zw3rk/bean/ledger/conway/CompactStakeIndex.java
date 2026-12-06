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

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;

/**
 * The per-output stake index of {@link IncrementalStake} ({@code outRef → (credential, coin)}) as an
 * open-addressed, linear-probing table over primitive arrays: no {@code Map.Node}, {@code
 * Transaction.Input}, {@code byte[32]} or {@code StakeRef} object per entry. A slot costs 48 bytes
 * ({@code 4 × long} txId + {@code int} output index + {@code int} credential id + {@code long}
 * coin), against roughly 130 bytes and five objects per entry for a {@code HashMap}; on mainnet
 * that is ~57 M fewer live old-generation objects per tracker.
 *
 * <p><b>Keys.</b> A 32-byte txId is packed as four big-endian longs; the output index is an {@code
 * int}. A key that does not fit (a txId of another length, or an index outside the {@code int}
 * range) lives in a small overflow {@code HashMap}, so every {@code Transaction.Input} the map form
 * accepted is still accepted. <b>Values.</b> The credential is an id into a {@link CredentialDict}
 * (each distinct credential stored once; the dictionary may be shared between tables, see {@link
 * #shareFrom}); {@code 0} marks an empty slot, {@code -1} a tombstone.
 *
 * <p><b>Growth.</b> When live + tombstoned slots exceed 72 % of capacity the table is rebuilt:
 * doubled, unless it is mostly tombstones (live below 35 % of capacity), in which case it is
 * compacted at the same capacity.
 *
 * <p><b>Threads.</b> Single-threaded (lock-free) until {@link #makeConcurrent}; afterwards every
 * operation takes a {@link ReentrantReadWriteLock}, so another tracker may read while this one
 * folds. The {@link #view} iterator reads in locked chunks and fails with {@link
 * ConcurrentModificationException} if the table was rebuilt between chunks.
 */
final class CompactStakeIndex {

  private static final int INITIAL_CAPACITY = 16;
  private static final double MAX_LOAD = 0.72;
  private static final double COMPACT_BELOW = 0.35;
  private static final int EMPTY = 0;
  private static final int TOMBSTONE = -1;
  private static final int ITER_CHUNK = 1024;

  private static final VarHandle BE_LONG =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

  /**
   * Append-only credential dictionary: id {@code i ≥ 1} ↔ the one canonical instance. Synchronized
   * so tables sharing it (and readers on other threads) stay safe; ids are never reused.
   */
  static final class CredentialDict {
    private final List<Credential> byId = new ArrayList<>();
    private final Map<Credential, Integer> ids = new HashMap<>();

    synchronized int idOf(Credential c) {
      Integer id = ids.get(c);
      if (id != null) {
        return id;
      }
      byId.add(c);
      int fresh = byId.size();
      ids.put(c, fresh);
      return fresh;
    }

    synchronized Credential get(int id) {
      return byId.get(id - 1);
    }

    /** The canonical instance equal to {@code c} (registering {@code c} itself when new). */
    synchronized Credential canonical(Credential c) {
      return byId.get(idOf(c) - 1);
    }

    synchronized int size() {
      return byId.size();
    }
  }

  private CredentialDict dict;
  private long[] k0;
  private long[] k1;
  private long[] k2;
  private long[] k3;
  private int[] kIx;
  private int[] vCred;
  private long[] vCoin;
  private int size;
  private int tombstones;

  /** Entries whose key does not fit the packed layout. Lazily created. */
  private Map<Transaction.Input, IncrementalStake.StakeRef> overflow;

  private volatile boolean concurrent;
  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

  CompactStakeIndex() {
    this(new CredentialDict());
  }

  CompactStakeIndex(CredentialDict dict) {
    this.dict = dict;
    allocate(INITIAL_CAPACITY);
  }

  private void allocate(int capacity) {
    k0 = new long[capacity];
    k1 = new long[capacity];
    k2 = new long[capacity];
    k3 = new long[capacity];
    kIx = new int[capacity];
    vCred = new int[capacity];
    vCoin = new long[capacity];
    size = 0;
    tombstones = 0;
  }

  /** From now on every operation is guarded by a read/write lock. */
  void makeConcurrent() {
    if (concurrent) {
      return;
    }
    lock.writeLock().lock();
    try {
      concurrent = true;
    } finally {
      lock.writeLock().unlock();
    }
  }

  // ---- locking helpers -------------------------------------------------------------------------

  private void rlock() {
    if (concurrent) {
      lock.readLock().lock();
    }
  }

  private void runlock() {
    if (concurrent) {
      lock.readLock().unlock();
    }
  }

  private void wlock() {
    if (concurrent) {
      lock.writeLock().lock();
    }
  }

  private void wunlock() {
    if (concurrent) {
      lock.writeLock().unlock();
    }
  }

  // ---- key packing -----------------------------------------------------------------------------

  private static boolean packable(Transaction.Input in) {
    return in.txIdReadOnly().length == 32 && (int) in.index() == in.index();
  }

  private static int mix(long a, long b, long c, long d, int ix) {
    long h = a * 0x9E3779B97F4A7C15L;
    h = (h ^ (h >>> 32)) + b * 0xC2B2AE3D27D4EB4FL;
    h = (h ^ (h >>> 29)) + c * 0x165667B19E3779F9L;
    h = (h ^ (h >>> 31)) + d * 0x27D4EB2F165667C5L;
    h = (h ^ (h >>> 30)) + ix * 0x9E3779B97F4A7C15L;
    h ^= h >>> 32;
    h *= 0xD6E8FEB86659FD93L;
    return (int) (h ^ (h >>> 32));
  }

  /** The slot holding the key, or {@code -(insertionPoint) - 1}. Caller holds a lock if needed. */
  private int find(long a, long b, long c, long d, int ix) {
    int mask = vCred.length - 1;
    int i = mix(a, b, c, d, ix) & mask;
    int firstTomb = -1;
    while (true) {
      int v = vCred[i];
      if (v == EMPTY) {
        return -((firstTomb >= 0 ? firstTomb : i)) - 1;
      }
      if (v == TOMBSTONE) {
        if (firstTomb < 0) {
          firstTomb = i;
        }
      } else if (k0[i] == a && k1[i] == b && k2[i] == c && k3[i] == d && kIx[i] == ix) {
        return i;
      }
      i = (i + 1) & mask;
    }
  }

  private Transaction.Input keyAt(int i) {
    byte[] id = new byte[32];
    BE_LONG.set(id, 0, k0[i]);
    BE_LONG.set(id, 8, k1[i]);
    BE_LONG.set(id, 16, k2[i]);
    BE_LONG.set(id, 24, k3[i]);
    return new Transaction.Input(id, kIx[i]);
  }

  private IncrementalStake.StakeRef valueAt(int i) {
    return new IncrementalStake.StakeRef(dict.get(vCred[i]), vCoin[i]);
  }

  private static long w(byte[] id, int off) {
    return (long) BE_LONG.get(id, off);
  }

  // ---- operations ------------------------------------------------------------------------------

  IncrementalStake.StakeRef get(Transaction.Input key) {
    rlock();
    try {
      if (!packable(key)) {
        return overflow == null ? null : overflow.get(key);
      }
      byte[] id = key.txIdReadOnly();
      int s = find(w(id, 0), w(id, 8), w(id, 16), w(id, 24), (int) key.index());
      return s >= 0 ? valueAt(s) : null;
    } finally {
      runlock();
    }
  }

  /** The credential and coin stored for {@code key} as a whole; {@code false} if absent. */
  boolean containsKey(Transaction.Input key) {
    return get(key) != null;
  }

  /** Insert or overwrite; returns the previous entry or {@code null}. */
  IncrementalStake.StakeRef put(Transaction.Input key, Credential credential, long coin) {
    wlock();
    try {
      if (!packable(key)) {
        if (overflow == null) {
          overflow = new HashMap<>();
        }
        return overflow.put(key, new IncrementalStake.StakeRef(dict.canonical(credential), coin));
      }
      int credId = dict.idOf(credential);
      byte[] id = key.txIdReadOnly();
      long a = w(id, 0);
      long b = w(id, 8);
      long c = w(id, 16);
      long d = w(id, 24);
      int ix = (int) key.index();
      int s = find(a, b, c, d, ix);
      if (s >= 0) {
        IncrementalStake.StakeRef prior = valueAt(s);
        vCred[s] = credId;
        vCoin[s] = coin;
        return prior;
      }
      int slot = -s - 1;
      boolean reuseTomb = vCred[slot] == TOMBSTONE;
      if (!reuseTomb && (size + tombstones + 1) > MAX_LOAD * vCred.length) {
        rebuild();
        slot = -find(a, b, c, d, ix) - 1;
      } else if (reuseTomb) {
        tombstones--;
      }
      k0[slot] = a;
      k1[slot] = b;
      k2[slot] = c;
      k3[slot] = d;
      kIx[slot] = ix;
      vCred[slot] = credId;
      vCoin[slot] = coin;
      size++;
      return null;
    } finally {
      wunlock();
    }
  }

  IncrementalStake.StakeRef put(Transaction.Input key, IncrementalStake.StakeRef ref) {
    return put(key, ref.credential(), ref.coin());
  }

  IncrementalStake.StakeRef remove(Transaction.Input key) {
    wlock();
    try {
      if (!packable(key)) {
        return overflow == null ? null : overflow.remove(key);
      }
      byte[] id = key.txIdReadOnly();
      int s = find(w(id, 0), w(id, 8), w(id, 16), w(id, 24), (int) key.index());
      if (s < 0) {
        return null;
      }
      IncrementalStake.StakeRef prior = valueAt(s);
      vCred[s] = TOMBSTONE;
      vCoin[s] = 0;
      size--;
      tombstones++;
      return prior;
    } finally {
      wunlock();
    }
  }

  /** Rebuild: double, or compact at the same capacity when mostly tombstones. */
  private void rebuild() {
    int cap = vCred.length;
    int newCap = size < COMPACT_BELOW * cap ? cap : Math.multiplyExact(cap, 2);
    long[] o0 = k0;
    long[] o1 = k1;
    long[] o2 = k2;
    long[] o3 = k3;
    int[] oIx = kIx;
    int[] oCred = vCred;
    long[] oCoin = vCoin;
    int live = size;
    allocate(newCap);
    int mask = newCap - 1;
    for (int j = 0; j < oCred.length; j++) {
      if (oCred[j] > 0) {
        int i = mix(o0[j], o1[j], o2[j], o3[j], oIx[j]) & mask;
        while (vCred[i] != EMPTY) {
          i = (i + 1) & mask;
        }
        k0[i] = o0[j];
        k1[i] = o1[j];
        k2[i] = o2[j];
        k3[i] = o3[j];
        kIx[i] = oIx[j];
        vCred[i] = oCred[j];
        vCoin[i] = oCoin[j];
      }
    }
    size = live;
  }

  int size() {
    rlock();
    try {
      return size + (overflow == null ? 0 : overflow.size());
    } finally {
      runlock();
    }
  }

  boolean isEmpty() {
    return size() == 0;
  }

  void clear() {
    wlock();
    try {
      allocate(INITIAL_CAPACITY);
      overflow = null;
    } finally {
      wunlock();
    }
  }

  /** Replace this table's contents with a copy of {@code other}'s, sharing its dictionary. */
  void shareFrom(CompactStakeIndex other) {
    if (other == this) {
      return;
    }
    other.rlock();
    try {
      wlock();
      try {
        dict = other.dict;
        k0 = other.k0.clone();
        k1 = other.k1.clone();
        k2 = other.k2.clone();
        k3 = other.k3.clone();
        kIx = other.kIx.clone();
        vCred = other.vCred.clone();
        vCoin = other.vCoin.clone();
        size = other.size;
        tombstones = other.tombstones;
        overflow = other.overflow == null ? null : new HashMap<>(other.overflow);
      } finally {
        wunlock();
      }
    } finally {
      other.runlock();
    }
  }

  /** The number of entries {@code other} also holds with the same credential and coin. */
  long sharedEntriesWith(CompactStakeIndex other) {
    long shared = 0;
    for (Map.Entry<Transaction.Input, IncrementalStake.StakeRef> e : view().entrySet()) {
      IncrementalStake.StakeRef theirs = other.get(e.getKey());
      if (theirs != null
          && theirs.coin() == e.getValue().coin()
          && theirs.credential() == e.getValue().credential()) {
        shared++;
      }
    }
    return shared;
  }

  boolean contentEquals(CompactStakeIndex other) {
    if (other == this) {
      return true;
    }
    if (size() != other.size()) {
      return false;
    }
    for (Map.Entry<Transaction.Input, IncrementalStake.StakeRef> e : view().entrySet()) {
      if (!e.getValue().equals(other.get(e.getKey()))) {
        return false;
      }
    }
    return true;
  }

  void forEach(BiConsumer<Transaction.Input, IncrementalStake.StakeRef> action) {
    for (Map.Entry<Transaction.Input, IncrementalStake.StakeRef> e : view().entrySet()) {
      action.accept(e.getKey(), e.getValue());
    }
  }

  /** Table capacity in slots (diagnostics and footprint tests). */
  int capacity() {
    rlock();
    try {
      return vCred.length;
    } finally {
      runlock();
    }
  }

  /** Live bytes of the primitive arrays, excluding the shared dictionary. */
  long arrayBytes() {
    return (long) capacity() * 48L;
  }

  int distinctCredentials() {
    return dict.size();
  }

  CredentialDict dict() {
    return dict;
  }

  // ---- map view --------------------------------------------------------------------------------

  /**
   * A read-only {@code Map} view over this table, content-equal to a {@code HashMap} of the same
   * entries. Entries are materialised on demand.
   */
  Map<Transaction.Input, IncrementalStake.StakeRef> view() {
    return new AbstractMap<>() {
      @Override
      public IncrementalStake.StakeRef get(Object key) {
        return key instanceof Transaction.Input in ? CompactStakeIndex.this.get(in) : null;
      }

      @Override
      public boolean containsKey(Object key) {
        return get(key) != null;
      }

      @Override
      public int size() {
        return CompactStakeIndex.this.size();
      }

      @Override
      public Set<Entry<Transaction.Input, IncrementalStake.StakeRef>> entrySet() {
        return new AbstractSet<>() {
          @Override
          public int size() {
            return CompactStakeIndex.this.size();
          }

          @Override
          public Iterator<Entry<Transaction.Input, IncrementalStake.StakeRef>> iterator() {
            return new ChunkIterator();
          }
        };
      }
    };
  }

  /** Iterates in locked chunks; a rebuild between chunks is a {@link ConcurrentModificationException}. */
  private final class ChunkIterator
      implements Iterator<Map.Entry<Transaction.Input, IncrementalStake.StakeRef>> {
    private final long[] tableToken;
    private int cursor;
    private List<Map.Entry<Transaction.Input, IncrementalStake.StakeRef>> buf = List.of();
    private int bufPos;
    private boolean overflowStarted;

    ChunkIterator() {
      rlock();
      try {
        tableToken = k0; // compared by identity: any rebuild or shareFrom swaps the arrays
      } finally {
        runlock();
      }
    }

    private boolean fill() {
      rlock();
      try {
        if (k0 != tableToken) {
          throw new ConcurrentModificationException("stake index rebuilt during iteration");
        }
        List<Map.Entry<Transaction.Input, IncrementalStake.StakeRef>> out = new ArrayList<>();
        int cap = vCred.length;
        while (cursor < cap && out.size() < ITER_CHUNK) {
          int i = cursor++;
          if (vCred[i] > 0) {
            out.add(Map.entry(keyAt(i), valueAt(i)));
          }
        }
        if (cursor >= cap && !overflowStarted) {
          overflowStarted = true;
          if (overflow != null) {
            out.addAll(new ArrayList<>(overflow.entrySet()));
          }
        }
        buf = out;
        bufPos = 0;
        return cursor < cap || !out.isEmpty();
      } finally {
        runlock();
      }
    }

    @Override
    public boolean hasNext() {
      while (bufPos >= buf.size()) {
        if (cursorDone()) {
          return false;
        }
        fill();
      }
      return true;
    }

    private boolean cursorDone() {
      rlock();
      try {
        return cursor >= vCred.length && overflowStarted;
      } finally {
        runlock();
      }
    }

    @Override
    public Map.Entry<Transaction.Input, IncrementalStake.StakeRef> next() {
      if (!hasNext()) {
        throw new NoSuchElementException();
      }
      return buf.get(bufPos++);
    }
  }

  @Override
  public String toString() {
    return "CompactStakeIndex[size=" + size() + ", capacity=" + capacity() + "]";
  }
}
