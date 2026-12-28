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

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.ObjLongConsumer;

/**
 * A {@code Credential → long} map in two parallel arrays: an open-addressed {@code Credential[]}
 * of keys and a {@code long[]} of values. A mainnet stake map holds ~1.5 M credentials; as a {@code
 * HashMap<Credential, Long>} each costs a {@code HashMap$Node} (32 B) plus a boxed {@code Long}
 * (16 B) plus its table slot, about 56 B; here it is 12 B per slot (a compressed reference and a
 * {@code long}) at 40-75 % load, about 20 B per entry, with no node and no box.
 *
 * <p>Keys are held by reference and are never copied: callers canonicalise them (see {@link
 * IncrementalStake#canonicalCredential}) so one {@code Credential} instance is shared across every
 * map. A value of {@code 0} is a present entry; absence is only ever the absence of the key.
 * Removal leaves a tombstone that is dropped at the next rebuild. Slots are probed linearly from a
 * mixed hash; the capacity is a power of two.
 *
 * <p><b>Threads.</b> Single-threaded and lock-free until {@link #makeConcurrent}; afterwards every
 * operation takes a {@link ReentrantReadWriteLock}, so another tracker may read while this one
 * folds. The {@link #asMapView() map view} iterates in locked chunks and fails with {@link
 * ConcurrentModificationException} if the arrays were rebuilt between chunks.
 */
final class CredentialLongMap {

  private static final int INITIAL_CAPACITY = 16;
  private static final double MAX_LOAD = 0.75;
  private static final double COMPACT_BELOW = 0.35;
  private static final int ITER_CHUNK = 1024;

  /** Marks a removed slot; never equal to a real key, never handed out. */
  private static final Credential TOMBSTONE = new Credential(false, new byte[28]);

  private Credential[] keys;
  private long[] vals;
  private int size;
  private int tombstones;
  private volatile ReentrantReadWriteLock lock;

  CredentialLongMap() {
    this(0);
  }

  /** An empty map sized to hold {@code expected} entries without a rebuild. */
  CredentialLongMap(int expected) {
    int cap = INITIAL_CAPACITY;
    while (expected > MAX_LOAD * cap) {
      cap = Math.multiplyExact(cap, 2);
    }
    keys = new Credential[cap];
    vals = new long[cap];
  }

  /** A map holding exactly {@code src}'s entries (keys by reference; values unboxed). */
  static CredentialLongMap copyOf(Map<Credential, Long> src) {
    if (src instanceof MapView v) {
      return v.owner().copy();
    }
    CredentialLongMap m = new CredentialLongMap(src.size());
    for (Map.Entry<Credential, Long> e : src.entrySet()) {
      m.put(e.getKey(), e.getValue());
    }
    return m;
  }

  /** From now on every operation is guarded by a read/write lock. */
  synchronized void makeConcurrent() {
    if (lock == null) {
      lock = new ReentrantReadWriteLock();
    }
  }

  private void rlock() {
    ReentrantReadWriteLock l = lock;
    if (l != null) {
      l.readLock().lock();
    }
  }

  private void runlock() {
    ReentrantReadWriteLock l = lock;
    if (l != null) {
      l.readLock().unlock();
    }
  }

  private void wlock() {
    ReentrantReadWriteLock l = lock;
    if (l != null) {
      l.writeLock().lock();
    }
  }

  private void wunlock() {
    ReentrantReadWriteLock l = lock;
    if (l != null) {
      l.writeLock().unlock();
    }
  }

  // ---- probing ---------------------------------------------------------------------------------

  private static int mix(Credential c) {
    int h = c.hashCode() * 0x9E3779B9;
    return h ^ (h >>> 16);
  }

  /** The slot holding {@code c}, or {@code -(insertionPoint) - 1}. Caller holds a lock if needed. */
  private int find(Credential c) {
    Credential[] ks = keys;
    int cap = ks.length;
    int mask = cap - 1;
    int i = mix(c) & mask;
    int firstTomb = -1;
    for (int probes = 0; probes < cap; probes++) {
      Credential k = ks[i];
      if (k == null) {
        return -(firstTomb >= 0 ? firstTomb : i) - 1;
      }
      if (k == TOMBSTONE) {
        if (firstTomb < 0) {
          firstTomb = i;
        }
      } else if (k == c || k.equals(c)) {
        return i;
      }
      i = (i + 1) & mask;
    }
    if (firstTomb >= 0) {
      return -firstTomb - 1;
    }
    throw new IllegalStateException(
        "CredentialLongMap saturated: size=" + size + " tombstones=" + tombstones + " cap=" + cap);
  }

  // ---- operations ------------------------------------------------------------------------------

  /** The value for {@code c}, or {@code dflt} if absent. */
  long getOrDefault(Credential c, long dflt) {
    rlock();
    try {
      int s = find(c);
      return s >= 0 ? vals[s] : dflt;
    } finally {
      runlock();
    }
  }

  boolean containsKey(Credential c) {
    rlock();
    try {
      return find(c) >= 0;
    } finally {
      runlock();
    }
  }

  /** Associate {@code v} with {@code c}; returns whether the key was newly added. */
  boolean put(Credential c, long v) {
    wlock();
    try {
      return putLocked(c, v);
    } finally {
      wunlock();
    }
  }

  /** Add {@code delta} to {@code c}'s value (absent counts as 0); returns the new value. */
  long add(Credential c, long delta) {
    wlock();
    try {
      int s = find(c);
      if (s >= 0) {
        return vals[s] += delta;
      }
      putLocked(c, delta);
      return delta;
    } finally {
      wunlock();
    }
  }

  private boolean putLocked(Credential c, long v) {
    int s = find(c);
    if (s >= 0) {
      vals[s] = v;
      return false;
    }
    int slot = -s - 1;
    boolean reuseTomb = keys[slot] == TOMBSTONE;
    if (!reuseTomb && (size + tombstones + 1) > MAX_LOAD * keys.length) {
      rebuild();
      slot = -find(c) - 1;
    } else if (reuseTomb) {
      tombstones--;
    }
    keys[slot] = c;
    vals[slot] = v;
    size++;
    return true;
  }

  /** Remove {@code c}; returns whether it was present. */
  boolean remove(Credential c) {
    wlock();
    try {
      int s = find(c);
      if (s < 0) {
        return false;
      }
      keys[s] = TOMBSTONE;
      vals[s] = 0;
      size--;
      tombstones++;
      return true;
    } finally {
      wunlock();
    }
  }

  /** Rebuild: double, or compact at the same capacity when mostly tombstones. */
  private void rebuild() {
    int cap = keys.length;
    int newCap = size < COMPACT_BELOW * cap ? cap : Math.multiplyExact(cap, 2);
    Credential[] oldK = keys;
    long[] oldV = vals;
    Credential[] nk = new Credential[newCap];
    long[] nv = new long[newCap];
    int mask = newCap - 1;
    for (int j = 0; j < oldK.length; j++) {
      Credential k = oldK[j];
      if (k != null && k != TOMBSTONE) {
        int i = mix(k) & mask;
        while (nk[i] != null) {
          i = (i + 1) & mask;
        }
        nk[i] = k;
        nv[i] = oldV[j];
      }
    }
    keys = nk;
    vals = nv;
    tombstones = 0;
  }

  int size() {
    rlock();
    try {
      return size;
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
      keys = new Credential[INITIAL_CAPACITY];
      vals = new long[INITIAL_CAPACITY];
      size = 0;
      tombstones = 0;
    } finally {
      wunlock();
    }
  }

  /** Visit every entry (slot order) under the read lock; the consumer must not mutate this map. */
  void forEach(ObjLongConsumer<Credential> action) {
    rlock();
    try {
      Credential[] ks = keys;
      long[] vs = vals;
      for (int i = 0; i < ks.length; i++) {
        Credential k = ks[i];
        if (k != null && k != TOMBSTONE) {
          action.accept(k, vs[i]);
        }
      }
    } finally {
      runlock();
    }
  }

  /** Replace this map's contents with an independent snapshot of {@code other}'s arrays (no re-hashing). */
  void copyFrom(CredentialLongMap other) {
    if (other == this) {
      return;
    }
    Credential[] nk;
    long[] nv;
    int ns;
    int nt;
    other.rlock();
    try {
      nk = other.keys.clone();
      nv = other.vals.clone();
      ns = other.size;
      nt = other.tombstones;
    } finally {
      other.runlock();
    }
    wlock();
    try {
      keys = nk;
      vals = nv;
      size = ns;
      tombstones = nt;
    } finally {
      wunlock();
    }
  }

  /** An independent copy (same key instances, own arrays; not concurrent). */
  CredentialLongMap copy() {
    rlock();
    try {
      CredentialLongMap c = new CredentialLongMap(0);
      c.keys = keys.clone();
      c.vals = vals.clone();
      c.size = size;
      c.tombstones = tombstones;
      return c;
    } finally {
      runlock();
    }
  }

  /** Slots allocated (diagnostics and footprint tests). */
  int capacity() {
    rlock();
    try {
      return keys.length;
    } finally {
      runlock();
    }
  }

  // ---- Map view --------------------------------------------------------------------------------

  /**
   * A live, unmodifiable {@code Map<Credential, Long>} over this map: reads go straight to the
   * arrays and a {@code Long} is boxed only for the entry a caller actually asks for.
   */
  Map<Credential, Long> asMapView() {
    return new MapView(this);
  }

  /** The map behind a view produced by {@link #asMapView}, or {@code null} for any other map. */
  static CredentialLongMap ownerOf(Map<Credential, Long> m) {
    return m instanceof MapView v ? v.owner() : null;
  }

  private static final class MapView extends AbstractMap<Credential, Long> {
    private final CredentialLongMap owner;

    MapView(CredentialLongMap owner) {
      this.owner = owner;
    }

    CredentialLongMap owner() {
      return owner;
    }

    @Override
    public int size() {
      return owner.size();
    }

    @Override
    public boolean isEmpty() {
      return owner.isEmpty();
    }

    @Override
    public boolean containsKey(Object key) {
      return key instanceof Credential c && owner.containsKey(c);
    }

    @Override
    public Long get(Object key) {
      if (!(key instanceof Credential c)) {
        return null;
      }
      owner.rlock();
      try {
        int s = owner.find(c);
        return s >= 0 ? owner.vals[s] : null;
      } finally {
        owner.runlock();
      }
    }

    @Override
    public Long getOrDefault(Object key, Long dflt) {
      Long v = get(key);
      return v != null ? v : dflt;
    }

    @Override
    public void forEach(java.util.function.BiConsumer<? super Credential, ? super Long> action) {
      owner.forEach((k, v) -> action.accept(k, v));
    }

    @Override
    public Set<Entry<Credential, Long>> entrySet() {
      return new AbstractSet<>() {
        @Override
        public int size() {
          return owner.size();
        }

        @Override
        public Iterator<Entry<Credential, Long>> iterator() {
          return new ChunkIterator(owner);
        }
      };
    }
  }

  /** Iterates in locked chunks; a rebuild between chunks is a {@link ConcurrentModificationException}. */
  private static final class ChunkIterator implements Iterator<Map.Entry<Credential, Long>> {
    private final CredentialLongMap owner;
    private final Credential[] token;
    private int cursor;
    private Map.Entry<Credential, Long>[] buf;
    private int bufLen;
    private int bufPos;

    @SuppressWarnings("unchecked")
    ChunkIterator(CredentialLongMap owner) {
      this.owner = owner;
      owner.rlock();
      try {
        this.token = owner.keys; // compared by identity: a rebuild or clear swaps the arrays
      } finally {
        owner.runlock();
      }
      this.buf = (Map.Entry<Credential, Long>[]) new Map.Entry<?, ?>[ITER_CHUNK];
    }

    private void fill() {
      owner.rlock();
      try {
        if (owner.keys != token) {
          throw new ConcurrentModificationException("credential map rebuilt during iteration");
        }
        bufLen = 0;
        bufPos = 0;
        int cap = token.length;
        while (cursor < cap && bufLen < ITER_CHUNK) {
          int i = cursor++;
          Credential k = token[i];
          if (k != null && k != TOMBSTONE) {
            buf[bufLen++] = new AbstractMap.SimpleImmutableEntry<>(k, owner.vals[i]);
          }
        }
      } finally {
        owner.runlock();
      }
    }

    @Override
    public boolean hasNext() {
      while (bufPos >= bufLen) {
        if (cursor >= token.length) {
          return false;
        }
        fill();
      }
      return true;
    }

    @Override
    public Map.Entry<Credential, Long> next() {
      if (!hasNext()) {
        throw new NoSuchElementException();
      }
      return buf[bufPos++];
    }
  }
}
