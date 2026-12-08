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

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A bounded, process-wide memo of Ed25519 witness verifications that already passed.
 *
 * <p>Each entry is one exact {@code (vkey, txId, signature)} byte triple whose signature verified.
 * A triple's verdict is a pure mathematical fact — it depends on nothing but the three byte
 * strings — so remembering it is always sound: no ledger state, slot, protocol parameter or UTxO
 * content can change what the same triple verifies to. In particular this cache NEVER covers the
 * state-dependent checks (inputs-exist, double-spend, value conservation, validity intervals,
 * completeness of the witness set); those always run fresh. It only lets a caller skip
 * re-running the Ed25519 crypto for a triple it (or another path) already verified.
 *
 * <p>Keying is collision-safe by construction: the key IS the full triple (32-byte vkey, 32-byte
 * txId, 64-byte signature), compared byte-for-byte, not a truncated hash. A tampered witness
 * (same txId, different signature bytes) is a different key and always misses.
 *
 * <p>Bounded: an access-order LRU holding at most {@link #DEFAULT_CAPACITY} triples (a few MB).
 * Eviction only loses a remembered verdict — the caller re-verifies — so it can never cause a
 * false accept or a false reject.
 *
 * <p>Populated automatically: {@link Witnessing} records every triple whose signature verifies,
 * on every path (mempool admission, block validation, the vote-time pre-verify). Consumers are
 * opt-in: the vote-time EB pre-verify consults it before reaching for Ed25519.
 *
 * <p>Thread safety: all operations are synchronized on this instance; lookups and inserts are
 * O(1) map operations, negligible beside an Ed25519 verify.
 */
public final class WitnessVerificationCache {

  /** Default bound: ~16k triples ≈ a few recent EBs' worth of witnesses. */
  public static final int DEFAULT_CAPACITY = 16_384;

  private static volatile WitnessVerificationCache installed =
      new WitnessVerificationCache(DEFAULT_CAPACITY);

  /** The process-wide cache every path records into and the vote path consults. */
  public static WitnessVerificationCache installed() {
    return installed;
  }

  /**
   * Replace the process-wide cache (tests install a fresh one for isolation; the boot may install
   * a differently-sized one).
   */
  public static void install(WitnessVerificationCache cache) {
    installed = Objects.requireNonNull(cache, "cache");
  }

  /** One remembered triple. Arrays are cloned on insert, so later caller mutation is harmless. */
  private static final class Triple {
    private final byte[] vkey;
    private final byte[] txId;
    private final byte[] signature;
    private final int hash;

    Triple(byte[] vkey, byte[] txId, byte[] signature, boolean copy) {
      this.vkey = copy ? vkey.clone() : vkey;
      this.txId = copy ? txId.clone() : txId;
      this.signature = copy ? signature.clone() : signature;
      int h = Arrays.hashCode(this.vkey);
      h = 31 * h + Arrays.hashCode(this.txId);
      this.hash = 31 * h + Arrays.hashCode(this.signature);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Triple that
          && Arrays.equals(vkey, that.vkey)
          && Arrays.equals(txId, that.txId)
          && Arrays.equals(signature, that.signature);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  private final int capacity;
  private final Map<Triple, Boolean> remembered;

  /** A cache holding at most {@code capacity} verified triples. */
  public WitnessVerificationCache(int capacity) {
    if (capacity <= 0) {
      throw new IllegalArgumentException("capacity must be positive: " + capacity);
    }
    this.capacity = capacity;
    this.remembered =
        new LinkedHashMap<>(capacity, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<Triple, Boolean> eldest) {
            return size() > WitnessVerificationCache.this.capacity;
          }
        };
  }

  /** A cache with {@link #DEFAULT_CAPACITY} entries. */
  public WitnessVerificationCache() {
    this(DEFAULT_CAPACITY);
  }

  /**
   * Whether this exact triple already verified. A {@code true} answer means an Ed25519 verify of
   * these exact bytes already passed; the caller may skip re-running it.
   */
  public synchronized boolean isVerified(byte[] vkey, byte[] txId, byte[] signature) {
    lookups++;
    boolean hit = remembered.containsKey(new Triple(vkey, txId, signature, false));
    if (hit) {
      hits++;
    }
    return hit;
  }

  /** Remember that this exact triple's signature verified. Copies the byte arrays. */
  public synchronized void noteVerified(byte[] vkey, byte[] txId, byte[] signature) {
    remembered.put(new Triple(vkey, txId, signature, true), Boolean.TRUE);
  }

  /** Triples currently remembered (at most the capacity). */
  public synchronized int size() {
    return remembered.size();
  }

  private long lookups;
  private long hits;

  /** Total {@link #isVerified} probes so far. */
  public synchronized long lookupCount() {
    return lookups;
  }

  /** Probes that found a remembered triple. */
  public synchronized long hitCount() {
    return hits;
  }
}
