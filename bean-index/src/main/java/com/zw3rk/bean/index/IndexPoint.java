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
package com.zw3rk.bean.index;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * A hash-bearing chain position — the indexer's resume checkpoint and the anchor for rollbacks
 * (ADR-0011, Tier&nbsp;0 ingest). A point is a {@code (slot, block-hash)} pair, mirroring the
 * Ouroboros {@code point = [slot, hash]} arm (the empty {@code []} origin arm is represented at
 * call sites by {@link java.util.Optional#empty()}, never by this type).
 *
 * <p>The block hash is the Blake2b-256 of the original wrapped header bytes — 32 bytes — so a
 * resume can verify it intersects the exact same chain (not just the same slot). The type is an
 * immutable value: the {@code byte[]} is defensively copied on the way in and out, and {@code
 * equals}/{@code hashCode} are by value (the record's array-identity defaults would be wrong).
 */
public record IndexPoint(long slot, byte[] hash) implements Comparable<IndexPoint> {

  /** Block-hash length: Blake2b-256 (StandardCrypto {@code HASH}). */
  public static final int HASH_LEN = 32;

  /** Validates the slot/hash and defensively copies the hash (CLAUDE.md byte[]-copy rule). */
  public IndexPoint {
    Objects.requireNonNull(hash, "hash");
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative: " + slot);
    }
    if (hash.length != HASH_LEN) {
      throw new IllegalArgumentException(
          "block hash must be " + HASH_LEN + " bytes, got " + hash.length);
    }
    hash = hash.clone();
  }

  /**
   * The block hash. <b>Returns a copy</b> — mutating it does not affect this point. Callers that
   * only compare may prefer {@link #hasHash(byte[])} to avoid the copy.
   */
  @Override
  public byte[] hash() {
    return hash.clone();
  }

  /** True iff {@code candidate} equals this point's hash, without exposing a copy. */
  public boolean hasHash(byte[] candidate) {
    return Arrays.equals(hash, candidate);
  }

  /** Lowercase hex of the block hash (for logs/JSON: Kupo's {@code header_hash}). */
  public String hashHex() {
    return HexFormat.of().formatHex(hash);
  }

  /** Chain order: by slot, then by hash bytes (lexicographic) to break same-slot ties. */
  @Override
  public int compareTo(IndexPoint other) {
    int bySlot = Long.compare(slot, other.slot);
    return bySlot != 0 ? bySlot : Arrays.compareUnsigned(hash, other.hash);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof IndexPoint p && slot == p.slot && Arrays.equals(hash, p.hash);
  }

  @Override
  public int hashCode() {
    return 31 * Long.hashCode(slot) + Arrays.hashCode(hash);
  }

  @Override
  public String toString() {
    return "IndexPoint[slot=" + slot + ", hash=" + hashHex() + "]";
  }
}
