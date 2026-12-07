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

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A primitive open-addressing UTxO map: {@code (txId, index) -> coin}, backed by a single
 * <b>off-heap</b> {@link MemorySegment} of {@code long}s (genesis-sync goal #5). It replaces the
 * from-genesis replay's {@code HashMap<Ref(ByteBuffer),Long>}, whose {@code ByteBuffer.hashCode}
 * was 8.7% of CPU on its own (JFR) and whose per-entry {@code Ref}/{@code ByteBuffer}/boxed-{@code
 * Long}/{@code Node} allocations drove GC across the ~11M-entry tip UTxO
 * (lode/research/performance/genesis-sync-profile.md).
 *
 * <p><b>Off-heap (ADR-0022 / ADR-0010 Stage 5).</b> The live-coin set is ~hundreds of MB to a GB at
 * mainnet scale (≈12M entries × 48 B/slot); holding it off the JVM heap is what lets a from-genesis
 * sync reach tip with the heap bounded by the volatile working set, not the UTxO size. The backing
 * segment is {@link Arena#ofAuto auto}-managed — a table superseded by a resize becomes unreachable
 * and is freed by the GC (the fold churns heap from block decode, so GC runs); the live table is
 * freed when the map itself is collected. No explicit close, so callers are unchanged.
 *
 * <p>Each slot is {@value #COIN_SLOT_LONGS} longs: the 32-byte tx id as four big-endian longs, the
 * output index, and the coin. A map built to keep credentials (C7, the import fold's
 * required-witness rule) has {@value #CREDENTIAL_LONGS} more: the output's payment credential, so
 * that the fold can ask whose signature a spend needs. That layout is 80 bytes a slot instead of
 * 48, and only a caller that asks for it pays for it. The full key is stored (not a hash) so a hash
 * collision can never mis-resolve a UTxO. Linear probing with <b>backward-shift deletion</b> — the
 * replay churns heavily (every tx removes its inputs and produces its outputs), so tombstone-free
 * deletion keeps probe chains short. Capacity is a power of two; it grows at a 0.6 load factor.
 *
 * <p>An empty slot is marked by {@link #EMPTY} in the coin field — a sentinel no stored coin takes:
 * {@link #put} refuses a negative coin (an unsigned amount of 2^63 or more), so stored coins are
 * non-negative. Not thread-safe: a replay is a single sequential fold (one shard per thread for
 * {@link ShardedCoinUtxoMap}).
 */
public final class CoinUtxoMap {

  /** Returned by {@link #remove} when the key is absent (no real coin equals this). */
  public static final long NOT_FOUND = Long.MIN_VALUE;

  private static final int COIN_SLOT_LONGS = 6; // txid[0..3], index, coin
  private static final int CREDENTIAL_LONGS = 4; // the output's payment credential, 29 bytes

  /**
   * The bytes of an output's payment credential as this map keeps it: one kind byte ({@link
   * OutputCredential}) and a 28-byte hash.
   */
  public static final int CREDENTIAL_BYTES = 29;

  private static final long EMPTY = Long.MIN_VALUE; // coin-field sentinel for an empty slot
  private static final ValueLayout.OfLong L = ValueLayout.JAVA_LONG;

  /** The length of a transaction id, the byte part of the key: a Blake2b-256 digest. */
  static final int TX_ID_BYTES = 32;

  // The longs of one slot: 6 (48 bytes) for a map of coins, 10 (80 bytes) for one that also keeps
  // each output's payment credential. Chosen at construction and fixed for the map's life.
  private final int longsPerSlot;

  private MemorySegment slots; // capacity * longsPerSlot longs, off-heap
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
    this(expectedEntries, false);
  }

  /**
   * @param expectedEntries a hint; capacity is the next power of two giving &lt;0.6 load.
   * @param keepCredentials whether each entry also keeps its output's payment credential (C7, the
   *     required-witness rule of the import fold). It widens a slot from 48 to 80 bytes, so a
   *     caller that never asks who may spend an output leaves it off.
   */
  public CoinUtxoMap(int expectedEntries, boolean keepCredentials) {
    this.longsPerSlot = keepCredentials ? COIN_SLOT_LONGS + CREDENTIAL_LONGS : COIN_SLOT_LONGS;
    int cap = 16;
    while (cap * 6L < expectedEntries * 10L) { // keep load < 0.6
      cap <<= 1;
    }
    allocate(cap);
  }

  private void allocate(int capacity) {
    // Off-heap, GC-freed when superseded/unreachable (see class doc). Native allocation is zeroed;
    // we only need to stamp the coin field of each slot with the EMPTY sentinel.
    this.slots = Arena.ofAuto().allocate((long) capacity * longsPerSlot * Long.BYTES);
    this.mask = capacity - 1;
    this.growAt = (int) (capacity * 0.6);
    for (long i = 0; i < capacity; i++) {
      slots.setAtIndex(L, i * longsPerSlot + 5, EMPTY);
    }
    this.size = 0;
  }

  /**
   * Insert or update {@code (txId, index) -> coin}.
   *
   * @throws IllegalArgumentException if {@code txId} is not 32 bytes (see {@link #requireTxId}), or
   *     if {@code coin} is negative, which is how an unsigned 64-bit amount of 2^63 or more reads
   *     (P21). 2^63 itself is {@link #EMPTY}: stored, it would mark its own slot empty, and the
   *     entry would be counted and then never found. No output of a valid block carries such an
   *     amount. A coin is a {@code Word64} on the wire (cardano-ledger {@code a8202cd7f3}, {@code
   *     libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-109}), but the transaction must
   *     conserve value ({@code ValueNotConservedUTxO}, {@code
   *     eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:513-526}) and nothing it
   *     consumes reaches 2^63 lovelace; a Byron output above 45e15 does not decode ({@code
   *     eras/byron/ledger/impl/src/Cardano/Chain/Common/Lovelace.hs:107-112}). The fold that puts
   *     it fails, so the batch is refused before anything of it is stored.
   */
  public void put(byte[] txId, long index, long coin) {
    put(txId, index, coin, null);
  }

  /** Whether this map keeps each output's payment credential (the 80-byte slot). */
  public boolean keepsCredentials() {
    return longsPerSlot != COIN_SLOT_LONGS;
  }

  /**
   * As {@link #put(byte[], long, long)}, with the output's payment credential ({@value
   * #CREDENTIAL_BYTES} bytes, see {@link OutputCredential}). A map that keeps no credentials
   * ignores it; one that does stores {@code null} as {@link OutputCredential#NONE}.
   */
  public void put(byte[] txId, long index, long coin, byte[] credential) {
    requireTxId(txId);
    if (coin < 0) {
      throw new IllegalArgumentException(
          "UTxO coin "
              + Long.toUnsignedString(coin)
              + " is 2^63 or more: no output of a valid block carries it, and the map cannot"
              + " hold it");
    }
    // AD69: refuse a wrong-length credential before anything is stored, so a rejected put leaves
    // no phantom resolvable outpoint behind.
    if (longsPerSlot != COIN_SLOT_LONGS && credential != null && credential.length != CREDENTIAL_BYTES) {
      throw new IllegalArgumentException(
          "an output credential is " + CREDENTIAL_BYTES + " bytes, got " + credential.length);
    }
    if (size >= growAt) {
      resize();
    }
    long b = insert(k(txId, 0), k(txId, 8), k(txId, 16), k(txId, 24), index, coin);
    if (longsPerSlot != COIN_SLOT_LONGS) {
      // The credential sits after the coin: bytes [48, 77) of the slot (the last 3 stay zero).
      long at = (b + COIN_SLOT_LONGS) * Long.BYTES;
      if (credential == null) {
        slots.asSlice(at, (long) CREDENTIAL_LONGS * Long.BYTES).fill((byte) 0);
      } else {
        MemorySegment.copy(credential, 0, slots, ValueLayout.JAVA_BYTE, at, CREDENTIAL_BYTES);
      }
    }
  }

  /** Insert or update the coin of a key; returns the slot's first long index. */
  private long insert(long k0, long k1, long k2, long k3, long index, long coin) {
    int slot = hash(k0, index) & mask;
    while (true) {
      long b = (long) slot * longsPerSlot;
      if (slots.getAtIndex(L, b + 5) == EMPTY) {
        slots.setAtIndex(L, b, k0);
        slots.setAtIndex(L, b + 1, k1);
        slots.setAtIndex(L, b + 2, k2);
        slots.setAtIndex(L, b + 3, k3);
        slots.setAtIndex(L, b + 4, index);
        slots.setAtIndex(L, b + 5, coin);
        size++;
        return b;
      }
      if (slots.getAtIndex(L, b) == k0
          && slots.getAtIndex(L, b + 1) == k1
          && slots.getAtIndex(L, b + 2) == k2
          && slots.getAtIndex(L, b + 3) == k3
          && slots.getAtIndex(L, b + 4) == index) {
        slots.setAtIndex(L, b + 5, coin); // update
        return b;
      }
      slot = (slot + 1) & mask;
    }
  }

  /**
   * Whether {@code (txId, index)} is present, without removing it (CN17: the input-presence probe
   * of the side of a transaction the ledger does not consume).
   *
   * @throws IllegalArgumentException if {@code txId} is not 32 bytes (see {@link #requireTxId})
   */
  public boolean contains(byte[] txId, long index) {
    requireTxId(txId);
    long k0 = k(txId, 0), k1 = k(txId, 8), k2 = k(txId, 16), k3 = k(txId, 24);
    int slot = hash(k0, index) & mask;
    while (true) {
      long b = (long) slot * longsPerSlot;
      if (slots.getAtIndex(L, b + 5) == EMPTY) {
        return false;
      }
      if (slots.getAtIndex(L, b) == k0
          && slots.getAtIndex(L, b + 1) == k1
          && slots.getAtIndex(L, b + 2) == k2
          && slots.getAtIndex(L, b + 3) == k3
          && slots.getAtIndex(L, b + 4) == index) {
        return true;
      }
      slot = (slot + 1) & mask;
    }
  }

  /**
   * Remove {@code (txId, index)} and return its coin, or {@link #NOT_FOUND} if absent.
   *
   * @throws IllegalArgumentException if {@code txId} is not 32 bytes (see {@link #requireTxId})
   */
  public long remove(byte[] txId, long index) {
    return remove(txId, index, null, 0);
  }

  /**
   * As {@link #remove(byte[], long)}, also copying the removed output's payment credential ({@value
   * #CREDENTIAL_BYTES} bytes) into {@code credentialOut} at {@code offset}. Nothing is written when
   * the key is absent, when {@code credentialOut} is {@code null}, or when this map keeps no
   * credentials.
   */
  public long remove(byte[] txId, long index, byte[] credentialOut, int offset) {
    requireTxId(txId);
    long k0 = k(txId, 0), k1 = k(txId, 8), k2 = k(txId, 16), k3 = k(txId, 24);
    int slot = hash(k0, index) & mask;
    while (true) {
      long b = (long) slot * longsPerSlot;
      if (slots.getAtIndex(L, b + 5) == EMPTY) {
        return NOT_FOUND;
      }
      if (slots.getAtIndex(L, b) == k0
          && slots.getAtIndex(L, b + 1) == k1
          && slots.getAtIndex(L, b + 2) == k2
          && slots.getAtIndex(L, b + 3) == k3
          && slots.getAtIndex(L, b + 4) == index) {
        long coin = slots.getAtIndex(L, b + 5);
        if (credentialOut != null && longsPerSlot != COIN_SLOT_LONGS) {
          MemorySegment.copy(
              slots,
              ValueLayout.JAVA_BYTE,
              (b + COIN_SLOT_LONGS) * Long.BYTES,
              credentialOut,
              offset,
              CREDENTIAL_BYTES);
        }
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
      long bj = (long) j * longsPerSlot;
      if (slots.getAtIndex(L, bj + 5) == EMPTY) {
        break;
      }
      int ideal = hash(slots.getAtIndex(L, bj), slots.getAtIndex(L, bj + 4)) & mask;
      // The element at j may move into `hole` iff its ideal slot is NOT cyclically within (hole,
      // j].
      boolean inBracket = (hole <= j) ? (hole < ideal && ideal <= j) : (hole < ideal || ideal <= j);
      if (inBracket) {
        continue; // already well-placed relative to the hole; leave it
      }
      long bh = (long) hole * longsPerSlot;
      // Distinct slots ⇒ the slot regions are disjoint; a straight copy is safe.
      MemorySegment.copy(
          slots, bj * Long.BYTES, slots, bh * Long.BYTES, (long) longsPerSlot * Long.BYTES);
      hole = j;
    }
    slots.setAtIndex(L, (long) hole * longsPerSlot + 5, EMPTY);
  }

  private void resize() {
    MemorySegment old = slots;
    int oldCap = mask + 1;
    allocate(oldCap << 1);
    for (long i = 0; i < oldCap; i++) {
      long b = i * longsPerSlot;
      if (old.getAtIndex(L, b + 5) != EMPTY) {
        long to =
            insert(
                old.getAtIndex(L, b),
                old.getAtIndex(L, b + 1),
                old.getAtIndex(L, b + 2),
                old.getAtIndex(L, b + 3),
                old.getAtIndex(L, b + 4),
                old.getAtIndex(L, b + 5));
        if (longsPerSlot != COIN_SLOT_LONGS) {
          MemorySegment.copy(
              old,
              (b + COIN_SLOT_LONGS) * Long.BYTES,
              slots,
              (to + COIN_SLOT_LONGS) * Long.BYTES,
              (long) CREDENTIAL_LONGS * Long.BYTES);
        }
      }
    }
  }

  public int size() {
    return size;
  }

  /** The off-heap footprint of the backing table in bytes (capacity × 48, or × 80). */
  public long offHeapBytes() {
    return slots.byteSize();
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
    long elems = (long) (mask + 1) * longsPerSlot;
    for (long b = 0; b < elems; b += longsPerSlot) {
      if (slots.getAtIndex(L, b + 5) == EMPTY) {
        continue;
      }
      unpack(slots.getAtIndex(L, b), txId, 0);
      unpack(slots.getAtIndex(L, b + 1), txId, 8);
      unpack(slots.getAtIndex(L, b + 2), txId, 16);
      unpack(slots.getAtIndex(L, b + 3), txId, 24);
      consumer.accept(txId, slots.getAtIndex(L, b + 4), slots.getAtIndex(L, b + 5));
    }
  }

  /** A live UTxO entry with its payment credential — for {@link #forEachWithCredential}. */
  @FunctionalInterface
  public interface CredentialEntryConsumer {
    /** {@code txId} and {@code credential} are reused buffers (copy if retained). */
    void accept(byte[] txId, long index, long coin, byte[] credential);
  }

  /**
   * As {@link #forEach}, with each entry's payment credential ({@value #CREDENTIAL_BYTES} bytes;
   * all zero, which is {@link OutputCredential#NONE}, for a map that keeps none).
   */
  public void forEachWithCredential(CredentialEntryConsumer consumer) {
    byte[] txId = new byte[32];
    byte[] credential = new byte[CREDENTIAL_BYTES];
    long elems = (long) (mask + 1) * longsPerSlot;
    for (long b = 0; b < elems; b += longsPerSlot) {
      if (slots.getAtIndex(L, b + 5) == EMPTY) {
        continue;
      }
      unpack(slots.getAtIndex(L, b), txId, 0);
      unpack(slots.getAtIndex(L, b + 1), txId, 8);
      unpack(slots.getAtIndex(L, b + 2), txId, 16);
      unpack(slots.getAtIndex(L, b + 3), txId, 24);
      if (longsPerSlot != COIN_SLOT_LONGS) {
        MemorySegment.copy(
            slots,
            ValueLayout.JAVA_BYTE,
            (b + COIN_SLOT_LONGS) * Long.BYTES,
            credential,
            0,
            CREDENTIAL_BYTES);
      }
      consumer.accept(txId, slots.getAtIndex(L, b + 4), slots.getAtIndex(L, b + 5), credential);
    }
  }

  /** Inverse of {@link #k}: the big-endian 8 bytes of {@code v} into {@code out} at {@code off}. */
  private static void unpack(long v, byte[] out, int off) {
    for (int i = 0; i < 8; i++) {
      out[off + i] = (byte) (v >>> (56 - 8 * i));
    }
  }

  /**
   * T16: a key's tx id is exactly {@value #TX_ID_BYTES} bytes, and every way into the map checks
   * it. {@link #k} reads the id at fixed offsets: a shorter id ended the fold with an {@code
   * ArrayIndexOutOfBoundsException}, and a longer one was read as its first 32 bytes, which is the
   * key of another outpoint. A transaction id is a Blake2b-256 digest in every era (Byron: {@code
   * Hash Tx}, cardano-ledger {@code a8202cd7f3}, {@code
   * eras/byron/crypto/src/Cardano/Crypto/Hashing.hs:153-167, :260-261}), and the decoders refuse
   * any other length, so this is the map's own precondition and not a rule of the chain.
   *
   * @throws IllegalArgumentException if {@code txId} is not {@value #TX_ID_BYTES} bytes
   */
  static void requireTxId(byte[] txId) {
    if (txId.length != TX_ID_BYTES) {
      throw new IllegalArgumentException(
          "UTxO key: a tx id is " + TX_ID_BYTES + " bytes, got " + txId.length);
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
