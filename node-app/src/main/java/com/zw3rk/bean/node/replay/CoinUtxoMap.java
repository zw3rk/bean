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
package com.zw3rk.bean.node.replay;

/**
 * A primitive open-addressing UTxO map: {@code (txId, index) -> coin}, backed by a single {@code
 * long[]} (genesis-sync goal #5, throughput). It replaces the from-genesis replay's {@code
 * HashMap<Ref(ByteBuffer),Long>}, whose {@code ByteBuffer.hashCode} was 8.7% of CPU on its own
 * (JFR) and whose per-entry {@code Ref}/{@code ByteBuffer}/boxed-{@code Long}/{@code Node}
 * allocations drove GC across the ~11M-entry tip UTxO
 * (lode/research/performance/genesis-sync-profile.md).
 *
 * <p>Each slot is {@value #LONGS_PER_SLOT} longs: the 32-byte tx id as four big-endian longs, the
 * output index, and the coin. The full key is stored (not a hash) so a hash collision can never
 * mis-resolve a UTxO. Linear probing with <b>backward-shift deletion</b> — the replay churns
 * heavily (every tx removes its inputs and produces its outputs), so tombstone-free deletion keeps
 * probe chains short. Capacity is a power of two; it grows at a 0.6 load factor.
 *
 * <p>An empty slot is marked by {@link #EMPTY} in the coin field — a sentinel no real coin takes
 * (coins are non-negative and far below {@code Long.MIN_VALUE}). Not thread-safe: a replay is a
 * single sequential fold.
 */
public final class CoinUtxoMap {

  /** Returned by {@link #remove} when the key is absent (no real coin equals this). */
  public static final long NOT_FOUND = Long.MIN_VALUE;

  private static final int LONGS_PER_SLOT = 6; // txid[0..3], index, coin
  private static final long EMPTY = Long.MIN_VALUE; // coin-field sentinel for an empty slot

  private long[] slots; // capacity * LONGS_PER_SLOT
  private int mask; // capacity - 1 (capacity is a power of two)
  private int size;
  private int growAt; // resize when size reaches this

  public CoinUtxoMap() {
    this(1 << 16);
  }

  /**
   * @param expectedEntries a hint; capacity is the next power of two giving &lt;0.6 load.
   */
  public CoinUtxoMap(int expectedEntries) {
    int cap = 16;
    while (cap * 6L < expectedEntries * 10L) { // keep load < 0.6
      cap <<= 1;
    }
    allocate(cap);
  }

  private void allocate(int capacity) {
    this.slots = new long[capacity * LONGS_PER_SLOT];
    this.mask = capacity - 1;
    this.growAt = (int) (capacity * 0.6);
    // mark every slot empty
    for (int i = 0; i < capacity; i++) {
      slots[i * LONGS_PER_SLOT + 5] = EMPTY;
    }
    this.size = 0;
  }

  /** Insert or update {@code (txId, index) -> coin}. {@code txId} must be 32 bytes. */
  public void put(byte[] txId, long index, long coin) {
    if (size >= growAt) {
      resize();
    }
    insert(k(txId, 0), k(txId, 8), k(txId, 16), k(txId, 24), index, coin);
  }

  private void insert(long k0, long k1, long k2, long k3, long index, long coin) {
    int slot = hash(k0, index) & mask;
    while (true) {
      int b = slot * LONGS_PER_SLOT;
      if (slots[b + 5] == EMPTY) {
        slots[b] = k0;
        slots[b + 1] = k1;
        slots[b + 2] = k2;
        slots[b + 3] = k3;
        slots[b + 4] = index;
        slots[b + 5] = coin;
        size++;
        return;
      }
      if (slots[b] == k0
          && slots[b + 1] == k1
          && slots[b + 2] == k2
          && slots[b + 3] == k3
          && slots[b + 4] == index) {
        slots[b + 5] = coin; // update
        return;
      }
      slot = (slot + 1) & mask;
    }
  }

  /** Remove {@code (txId, index)} and return its coin, or {@link #NOT_FOUND} if absent. */
  public long remove(byte[] txId, long index) {
    long k0 = k(txId, 0), k1 = k(txId, 8), k2 = k(txId, 16), k3 = k(txId, 24);
    int slot = hash(k0, index) & mask;
    while (true) {
      int b = slot * LONGS_PER_SLOT;
      if (slots[b + 5] == EMPTY) {
        return NOT_FOUND;
      }
      if (slots[b] == k0
          && slots[b + 1] == k1
          && slots[b + 2] == k2
          && slots[b + 3] == k3
          && slots[b + 4] == index) {
        long coin = slots[b + 5];
        backshift(slot);
        size--;
        return coin;
      }
      slot = (slot + 1) & mask;
    }
  }

  /** Backward-shift deletion (Knuth 6.4 algorithm R): fill the hole without tombstones. */
  private void backshift(int hole) {
    int j = hole;
    while (true) {
      j = (j + 1) & mask;
      int bj = j * LONGS_PER_SLOT;
      if (slots[bj + 5] == EMPTY) {
        break;
      }
      int ideal = hash(slots[bj], slots[bj + 4]) & mask;
      // The element at j may move into `hole` iff its ideal slot is NOT cyclically within (hole,
      // j].
      boolean inBracket = (hole <= j) ? (hole < ideal && ideal <= j) : (hole < ideal || ideal <= j);
      if (inBracket) {
        continue; // already well-placed relative to the hole; leave it
      }
      int bh = hole * LONGS_PER_SLOT;
      System.arraycopy(slots, bj, slots, bh, LONGS_PER_SLOT);
      hole = j;
    }
    slots[hole * LONGS_PER_SLOT + 5] = EMPTY;
  }

  private void resize() {
    long[] old = slots;
    int oldCap = mask + 1;
    allocate(oldCap << 1);
    for (int i = 0; i < oldCap; i++) {
      int b = i * LONGS_PER_SLOT;
      if (old[b + 5] != EMPTY) {
        insert(old[b], old[b + 1], old[b + 2], old[b + 3], old[b + 4], old[b + 5]);
      }
    }
  }

  public int size() {
    return size;
  }

  /** A live UTxO entry — for {@link #forEach} (dumps / cross-checks). */
  @FunctionalInterface
  public interface EntryConsumer {
    /**
     * {@code txId} is a reused 32-byte buffer (copy if retained); {@code index}/{@code coin} by
     * value.
     */
    void accept(byte[] txId, long index, long coin);
  }

  /**
   * Visit every live {@code (txId, index) -> coin} entry. {@code txId} is reconstructed from the
   * stored key into a reused buffer, so a consumer that keeps it must copy. Order is unspecified.
   */
  public void forEach(EntryConsumer consumer) {
    byte[] txId = new byte[32];
    for (int b = 0; b < slots.length; b += LONGS_PER_SLOT) {
      if (slots[b + 5] == EMPTY) {
        continue;
      }
      unpack(slots[b], txId, 0);
      unpack(slots[b + 1], txId, 8);
      unpack(slots[b + 2], txId, 16);
      unpack(slots[b + 3], txId, 24);
      consumer.accept(txId, slots[b + 4], slots[b + 5]);
    }
  }

  /** Inverse of {@link #k}: the big-endian 8 bytes of {@code v} into {@code out} at {@code off}. */
  private static void unpack(long v, byte[] out, int off) {
    for (int i = 0; i < 8; i++) {
      out[off + i] = (byte) (v >>> (56 - 8 * i));
    }
  }

  /**
   * Big-endian 8 bytes of {@code txId} at {@code off} as a long (the key is the full 32-byte id).
   */
  private static long k(byte[] txId, int off) {
    return ((long) (txId[off] & 0xff) << 56)
        | ((long) (txId[off + 1] & 0xff) << 48)
        | ((long) (txId[off + 2] & 0xff) << 40)
        | ((long) (txId[off + 3] & 0xff) << 32)
        | ((long) (txId[off + 4] & 0xff) << 24)
        | ((long) (txId[off + 5] & 0xff) << 16)
        | ((long) (txId[off + 6] & 0xff) << 8)
        | (txId[off + 7] & 0xff);
  }

  /** Mix the (uniform) tx-id high long with the index so a tx's outputs don't all collide. */
  private static int hash(long k0, long index) {
    long h = (k0 ^ (index * 0x9E3779B97F4A7C15L));
    h *= 0xff51afd7ed558ccdL;
    h ^= h >>> 33;
    return (int) h;
  }
}
