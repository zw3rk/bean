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
 * #shareFrom}); {@code 0} marks an empty slot, {@code -1} a tombstone, {@code -2} (delta only) an
 * entry deleted from the shared base.
 *
 * <p><b>Growth.</b> When live + tombstoned slots exceed 80 % of capacity the table is rebuilt at
 * the next capacity step, unless it is mostly tombstones (live below 35 % of capacity), in which
 * case it is compacted at the same capacity. Capacities step through {@code 2^n} and {@code 3·2^n}
 * (16, 24, 32, 48, …), so a 9.5 M-entry mainnet table takes 12.6 M slots (604 MB) rather than the
 * 16.8 M (805 MB) a pure doubling would. Slots are picked by multiply-shift range reduction, so a
 * capacity need not be a power of two.
 *
 * <p><b>Sharing.</b> {@link #shareFrom} does not copy the table. The source's table is frozen as an
 * immutable <em>base</em> that both indexes then read; each index keeps its own small mutable
 * <em>delta</em> table over it (an entry present in the delta shadows the base; a {@code -2} entry
 * hides a base entry). A later {@code put} or {@code remove} touches only that index's delta, so
 * two trackers that differ by a few thousand outputs cost one table plus two small deltas instead
 * of two full tables. When a delta outgrows a quarter of the base, that index folds base and delta
 * into a standalone table of its own and drops the base.
 *
 * <p><b>Threads.</b> Single-threaded (lock-free) until {@link #makeConcurrent}; afterwards every
 * operation takes a {@link ReentrantReadWriteLock}, so another tracker may read while this one
 * folds. The {@link #view} iterator reads in locked chunks and fails with {@link
 * ConcurrentModificationException} if the tables were rebuilt between chunks.
 */
final class CompactStakeIndex {

  private static final int INITIAL_CAPACITY = 16;
  private static final double MAX_LOAD = 0.80;
  private static final double COMPACT_BELOW = 0.35;
  /** A delta is folded into a standalone table once it exceeds this share of the base. */
  private static final int FOLD_DELTA_DIVISOR = 4;

  private static final int FOLD_DELTA_FLOOR = 64;
  private static final int EMPTY = 0;
  private static final int TOMBSTONE = -1;
  /** Delta only: the key is present in the shared base but deleted in this index. */
  private static final int DELETED = -2;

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

    /**
     * The canonical instance equal to {@code c} (registering {@code c} itself when new). A single
     * map lookup: the old {@code byId.get(idOf(c) - 1)} re-entered the monitor and navigated the
     * map twice for the same key.
     */
    synchronized Credential canonical(Credential c) {
      Integer id = ids.get(c);
      if (id == null) {
        byId.add(c);
        int fresh = byId.size();
        ids.put(c, fresh);
        return c;
      }
      return byId.get(id - 1);
    }

    synchronized int size() {
      return byId.size();
    }
  }

  /** One open-addressed table of primitive arrays. Frozen (never written) once it is a base. */
  private static final class Table {
    final long[] k0;
    final long[] k1;
    final long[] k2;
    final long[] k3;
    final int[] kIx;
    final int[] vCred;
    final long[] vCoin;
    /** Slots holding an entry (value {@code > 0} or {@link #DELETED}). */
    int count;

    int tombstones;

    Table(int capacity) {
      k0 = new long[capacity];
      k1 = new long[capacity];
      k2 = new long[capacity];
      k3 = new long[capacity];
      kIx = new int[capacity];
      vCred = new int[capacity];
      vCoin = new long[capacity];
    }

    private Table(Table o) {
      k0 = o.k0.clone();
      k1 = o.k1.clone();
      k2 = o.k2.clone();
      k3 = o.k3.clone();
      kIx = o.kIx.clone();
      vCred = o.vCred.clone();
      vCoin = o.vCoin.clone();
      count = o.count;
      tombstones = o.tombstones;
    }

    Table copy() {
      return new Table(this);
    }

    int capacity() {
      return vCred.length;
    }

    /** The slot holding the key, or {@code -(insertionPoint) - 1}. */
    int find(long a, long b, long c, long d, int ix) {
      int cap = vCred.length;
      int i = slotOf(mix(a, b, c, d, ix), cap);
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
        i = i + 1 == cap ? 0 : i + 1;
      }
    }

    /** Add a key known to be absent into a table with no tombstones. */
    void add(long a, long b, long c, long d, int ix, int cred, long coin) {
      int cap = vCred.length;
      int i = slotOf(mix(a, b, c, d, ix), cap);
      while (vCred[i] != EMPTY) {
        i = i + 1 == cap ? 0 : i + 1;
      }
      k0[i] = a;
      k1[i] = b;
      k2[i] = c;
      k3[i] = d;
      kIx[i] = ix;
      vCred[i] = cred;
      vCoin[i] = coin;
      count++;
    }

    /** A new table of {@code newCap} slots holding every entry of this one, tombstones dropped. */
    Table rebuiltAt(int newCap) {
      Table t = new Table(newCap);
      for (int j = 0; j < vCred.length; j++) {
        if (vCred[j] != EMPTY && vCred[j] != TOMBSTONE) {
          t.add(k0[j], k1[j], k2[j], k3[j], kIx[j], vCred[j], vCoin[j]);
        }
      }
      return t;
    }
  }

  private CredentialDict dict;

  /** Frozen table shared with other indexes, or {@code null} when this index stands alone. */
  private Table base;

  /** The full table when {@link #base} is {@code null}; otherwise this index's delta over it. */
  private Table main;

  /** Live entries in the packed layout (base and delta combined), excluding the overflow map. */
  private int size;

  /** Entries whose key does not fit the packed layout. Lazily created. */
  private Map<Transaction.Input, IncrementalStake.StakeRef> overflow;

  private volatile boolean concurrent;
  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

  CompactStakeIndex() {
    this(new CredentialDict());
  }

  CompactStakeIndex(CredentialDict dict) {
    this.dict = dict;
    this.main = new Table(INITIAL_CAPACITY);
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

  // ---- key packing and capacities --------------------------------------------------------------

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

  /** Multiply-shift range reduction of a well-mixed hash into {@code [0, cap)}. */
  private static int slotOf(int hash, int cap) {
    return (int) (((hash & 0xFFFFFFFFL) * cap) >>> 32);
  }

  /** The next capacity step: {@code 2^n → 3·2^(n-1)}, {@code 3·2^n → 2^(n+2)}. */
  static int nextCapacity(int cap) {
    long next = Integer.bitCount(cap) == 1 ? cap + (cap >> 1) : (cap / 3) * 4L;
    return Math.toIntExact(next);
  }

  /** The smallest capacity step holding {@code n} entries within {@link #MAX_LOAD}. */
  static int capacityFor(int n) {
    int cap = INITIAL_CAPACITY;
    while (n > MAX_LOAD * cap) {
      cap = nextCapacity(cap);
    }
    return cap;
  }

  private static Transaction.Input keyAt(Table t, int i) {
    byte[] id = new byte[32];
    BE_LONG.set(id, 0, t.k0[i]);
    BE_LONG.set(id, 8, t.k1[i]);
    BE_LONG.set(id, 16, t.k2[i]);
    BE_LONG.set(id, 24, t.k3[i]);
    return new Transaction.Input(id, t.kIx[i]);
  }

  private IncrementalStake.StakeRef valueAt(Table t, int i) {
    return new IncrementalStake.StakeRef(dict.get(t.vCred[i]), t.vCoin[i]);
  }

  private static long w(byte[] id, int off) {
    return (long) BE_LONG.get(id, off);
  }

  // ---- operations ------------------------------------------------------------------------------

  /** The packed entry for the key as seen through delta then base, or {@code null}. */
  private IncrementalStake.StakeRef lookup(long a, long b, long c, long d, int ix) {
    int s = main.find(a, b, c, d, ix);
    if (s >= 0) {
      return main.vCred[s] == DELETED ? null : valueAt(main, s);
    }
    if (base != null) {
      int bs = base.find(a, b, c, d, ix);
      if (bs >= 0) {
        return valueAt(base, bs);
      }
    }
    return null;
  }

  IncrementalStake.StakeRef get(Transaction.Input key) {
    rlock();
    try {
      if (!packable(key)) {
        return overflow == null ? null : overflow.get(key);
      }
      byte[] id = key.txIdReadOnly();
      return lookup(w(id, 0), w(id, 8), w(id, 16), w(id, 24), (int) key.index());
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
      int s = main.find(a, b, c, d, ix);
      IncrementalStake.StakeRef prior;
      if (s >= 0) {
        prior = main.vCred[s] == DELETED ? null : valueAt(main, s);
        main.vCred[s] = credId;
        main.vCoin[s] = coin;
      } else {
        int bs = base == null ? -1 : base.find(a, b, c, d, ix);
        prior = bs >= 0 ? valueAt(base, bs) : null;
        insertNew(-s - 1, a, b, c, d, ix, credId, coin);
      }
      if (prior == null) {
        size++;
      }
      foldIfDeltaLarge();
      return prior;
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
      long a = w(id, 0);
      long b = w(id, 8);
      long c = w(id, 16);
      long d = w(id, 24);
      int ix = (int) key.index();
      int s = main.find(a, b, c, d, ix);
      int bs = base == null ? -1 : base.find(a, b, c, d, ix);
      IncrementalStake.StakeRef prior;
      if (s >= 0) {
        if (main.vCred[s] == DELETED) {
          return null;
        }
        prior = valueAt(main, s);
        if (bs >= 0) {
          main.vCred[s] = DELETED; // keep the key: it must keep hiding the base entry
        } else {
          main.vCred[s] = TOMBSTONE;
          main.count--;
          main.tombstones++;
        }
        main.vCoin[s] = 0;
      } else {
        if (bs < 0) {
          return null;
        }
        prior = valueAt(base, bs);
        insertNew(-s - 1, a, b, c, d, ix, DELETED, 0);
      }
      size--;
      foldIfDeltaLarge();
      return prior;
    } finally {
      wunlock();
    }
  }

  /** Put a key known to be absent from {@link #main} at insertion point {@code slot}. */
  private void insertNew(int slot, long a, long b, long c, long d, int ix, int cred, long coin) {
    boolean reuseTomb = main.vCred[slot] == TOMBSTONE;
    if (!reuseTomb && (main.count + main.tombstones + 1) > MAX_LOAD * main.capacity()) {
      rebuildMain();
      slot = -main.find(a, b, c, d, ix) - 1;
    } else if (reuseTomb) {
      main.tombstones--;
    }
    main.k0[slot] = a;
    main.k1[slot] = b;
    main.k2[slot] = c;
    main.k3[slot] = d;
    main.kIx[slot] = ix;
    main.vCred[slot] = cred;
    main.vCoin[slot] = coin;
    main.count++;
  }

  /** Rebuild {@link #main}: next capacity step, or compact at the same capacity if mostly dead. */
  private void rebuildMain() {
    int cap = main.capacity();
    int newCap = main.count < COMPACT_BELOW * cap ? cap : nextCapacity(cap);
    main = main.rebuiltAt(newCap);
  }

  /** Once the delta is a sizeable fraction of the base, stand alone: base and delta in one table. */
  private void foldIfDeltaLarge() {
    if (base != null && main.count > Math.max(FOLD_DELTA_FLOOR, base.count / FOLD_DELTA_DIVISOR)) {
      Table folded = new Table(capacityFor(size));
      for (int j = 0; j < base.vCred.length; j++) {
        if (base.vCred[j] > 0
            && main.find(base.k0[j], base.k1[j], base.k2[j], base.k3[j], base.kIx[j]) < 0) {
          folded.add(
              base.k0[j],
              base.k1[j],
              base.k2[j],
              base.k3[j],
              base.kIx[j],
              base.vCred[j],
              base.vCoin[j]);
        }
      }
      for (int j = 0; j < main.vCred.length; j++) {
        if (main.vCred[j] > 0) {
          folded.add(
              main.k0[j],
              main.k1[j],
              main.k2[j],
              main.k3[j],
              main.kIx[j],
              main.vCred[j],
              main.vCoin[j]);
        }
      }
      base = null;
      main = folded;
    }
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
      base = null;
      main = new Table(INITIAL_CAPACITY);
      size = 0;
      overflow = null;
    } finally {
      wunlock();
    }
  }

  /**
   * Replace this table's contents with {@code other}'s, sharing its dictionary and — without
   * copying it — its table: {@code other}'s table is frozen as the shared base and both indexes
   * continue over it with their own deltas. Costs one copy of {@code other}'s delta (empty on the
   * first call).
   */
  void shareFrom(CompactStakeIndex other) {
    if (other == this) {
      return;
    }
    other.wlock(); // freezing mutates the source: its table becomes the base
    try {
      wlock();
      try {
        if (other.base == null) {
          other.base = other.main;
          other.main = new Table(INITIAL_CAPACITY);
        }
        dict = other.dict;
        base = other.base;
        main = other.main.copy();
        size = other.size;
        overflow = other.overflow == null ? null : new HashMap<>(other.overflow);
      } finally {
        wunlock();
      }
    } finally {
      other.wunlock();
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

  /** Slots reachable from this index, shared base plus delta (diagnostics and footprint tests). */
  int capacity() {
    rlock();
    try {
      return main.capacity() + (base == null ? 0 : base.capacity());
    } finally {
      runlock();
    }
  }

  /** Bytes of the primitive arrays reachable from here (a shared base counted), no dictionary. */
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
    private final Table baseToken;
    private final Table mainToken;
    /** Position over the concatenation of the base's slots and then the delta's. */
    private int cursor;

    private List<Map.Entry<Transaction.Input, IncrementalStake.StakeRef>> buf = List.of();
    private int bufPos;
    private boolean overflowStarted;

    ChunkIterator() {
      rlock();
      try {
        // compared by identity: any rebuild, fold or shareFrom swaps the tables
        baseToken = base;
        mainToken = main;
      } finally {
        runlock();
      }
    }

    private int totalSlots() {
      return mainToken.capacity() + (baseToken == null ? 0 : baseToken.capacity());
    }

    private boolean fill() {
      rlock();
      try {
        if (base != baseToken || main != mainToken) {
          throw new ConcurrentModificationException("stake index rebuilt during iteration");
        }
        List<Map.Entry<Transaction.Input, IncrementalStake.StakeRef>> out = new ArrayList<>();
        int baseCap = baseToken == null ? 0 : baseToken.capacity();
        int total = totalSlots();
        while (cursor < total && out.size() < ITER_CHUNK) {
          int i = cursor++;
          if (i < baseCap) {
            Table t = baseToken;
            // a base entry the delta overrides or deletes is read from the delta instead
            if (t.vCred[i] > 0
                && mainToken.find(t.k0[i], t.k1[i], t.k2[i], t.k3[i], t.kIx[i]) < 0) {
              out.add(Map.entry(keyAt(t, i), valueAt(t, i)));
            }
          } else if (mainToken.vCred[i - baseCap] > 0) {
            out.add(Map.entry(keyAt(mainToken, i - baseCap), valueAt(mainToken, i - baseCap)));
          }
        }
        if (cursor >= total && !overflowStarted) {
          overflowStarted = true;
          if (overflow != null) {
            out.addAll(new ArrayList<>(overflow.entrySet()));
          }
        }
        buf = out;
        bufPos = 0;
        return cursor < total || !out.isEmpty();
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
        return cursor >= totalSlots() && overflowStarted;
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
