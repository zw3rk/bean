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

import java.util.Arrays;
import java.util.HexFormat;

/**
 * A content-addressed map key over a raw hash {@code byte[]} — the allocation-free replacement for
 * {@code HexFormat.formatHex(hash)} on hot lookup paths (2026-07-13 deep review, PERF-11).
 *
 * <p>Keying the block/body indices by a 64-char hex {@link String} allocated a fresh String on
 * every probe — several per adopted block, two-to-four per served header/body per peer — one of the
 * steadiest small-allocation streams in the process. A {@code HashKey} instead wraps the 32-byte
 * hash directly: {@link #equals} compares by content ({@link Arrays#equals}) and {@link #hashCode}
 * returns a value cached at construction ({@link Arrays#hashCode}), so a lookup allocates only this
 * tiny wrapper (a reference + an int) instead of a 64-char String, and hex is computed only for
 * logs ({@link #toHex}).
 *
 * <p><b>Why a class, not a record:</b> a record cannot hold the cached-hash field — every
 * construction would otherwise recompute {@link Arrays#hashCode} over the bytes — so this is a
 * minimal final class with an explicit content-based {@code equals}/{@code hashCode} (a {@code
 * byte[]} record component would default to identity semantics anyway, which is wrong for a map
 * key).
 *
 * <p><b>Owned-array borrow (PERF-4/5 convention):</b> the constructor <em>borrows</em> the hash
 * array — it is not defensively cloned. Every hash used as a key in this codebase is immutable for
 * its lifetime (a settled index {@code Entry.hash()}, a {@code StoredBlock.hash()}, a {@code
 * DiskBodyStore} body hash), so the key's identity is stable. Callers MUST NOT mutate an array
 * after handing it to a {@code HashKey} that is (or may become) a live map key.
 */
public final class HashKey {

  private static final HexFormat HEX = HexFormat.of();

  private final byte[] hash; // borrowed — see class doc; never mutated by this class
  private final int hashCode; // cached Arrays.hashCode, the whole point (see class doc)

  /** Wrap {@code hash} as a content-addressed key, borrowing (not cloning) the array. */
  public HashKey(byte[] hash) {
    this.hash = hash;
    this.hashCode = Arrays.hashCode(hash);
  }

  private HashKey(byte[] hash, int hashCode) {
    this.hash = hash;
    this.hashCode = hashCode;
  }

  /**
   * Wrap {@code bytes} as a content-addressed key, borrowing (not cloning) the array — the
   * allocation-free lookup probe (no hex string, no defensive copy).
   */
  static HashKey wrap(byte[] bytes) {
    return new HashKey(bytes, Arrays.hashCode(bytes));
  }

  @Override
  public boolean equals(Object o) {
    return this == o || (o instanceof HashKey other && Arrays.equals(hash, other.hash));
  }

  @Override
  public int hashCode() {
    return hashCode;
  }

  /** The lowercase hex of the wrapped hash — for logs/diagnostics only, never on a hot path. */
  public String toHex() {
    return HEX.formatHex(hash);
  }

  @Override
  public String toString() {
    return "HashKey(" + toHex() + ")";
  }
}
