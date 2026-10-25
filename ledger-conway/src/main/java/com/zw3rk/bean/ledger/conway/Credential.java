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
import java.util.Comparator;
import java.util.HexFormat;

/**
 * A Cardano credential: a 28-byte Blake2b-224 hash that is either a key hash (the hash of an
 * Ed25519 verification key) or a script hash. Used as the payment credential of an address and as
 * the subject of certificates and required signers.
 */
public record Credential(boolean isScript, byte[] hash) {

  public Credential {
    if (hash.length != 28) {
      throw new IllegalArgumentException("credential hash must be 28 bytes, was " + hash.length);
    }
    hash = hash.clone();
  }

  public static Credential keyHash(byte[] hash) {
    return new Credential(false, hash);
  }

  public static Credential scriptHash(byte[] hash) {
    return new Credential(true, hash);
  }

  @Override
  public byte[] hash() {
    return hash.clone();
  }

  /**
   * The credential hash <b>without</b> the defensive copy — for read-only encode/compare call sites
   * that never retain the array. The record stays immutable: treat the result as read-only.
   */
  public byte[] hashReadOnly() {
    return hash;
  }

  /**
   * Unsigned lexicographic comparison of the 28-byte hashes (a zero-clone {@link
   * Arrays#compareUnsigned} over the internal arrays). Returns 0 if and only if the hashes are
   * content-equal, consistent with {@link #equals}.
   */
  public int compareHashUnsigned(Credential other) {
    return Arrays.compareUnsigned(this.hash, other.hash);
  }

  /**
   * The ledger's derived {@code Ord Credential}: a {@code ScriptHashObj} before a {@code
   * KeyHashObj}, then the hash bytes ascending — the order of a {@code Set} or {@code Map} of
   * credentials. Zero-clone: compares the internal arrays directly, never {@link #hash()}.
   */
  public int compareTo(Credential other) {
    int script = Integer.compare(isScript ? 0 : 1, other.isScript ? 0 : 1);
    return script != 0 ? script : Arrays.compareUnsigned(hash, other.hash);
  }

  /** {@link #compareTo} as a comparator: the shared ledger credential order. */
  public static final Comparator<Credential> LEDGER_ORDER = Credential::compareTo;

  @Override
  public boolean equals(Object o) {
    return o instanceof Credential c && c.isScript == isScript && Arrays.equals(c.hash, hash);
  }

  @Override
  public int hashCode() {
    return 31 * Boolean.hashCode(isScript) + Arrays.hashCode(hash);
  }

  @Override
  public String toString() {
    return (isScript ? "script:" : "key:") + HexFormat.of().formatHex(hash);
  }
}
