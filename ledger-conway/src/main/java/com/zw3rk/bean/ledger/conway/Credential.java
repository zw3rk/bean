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
 *
 * <p>A final class (not a record) so the {@link #hashCode} is computed once at construction and
 * cached: on a mainnet snapshot every one of the ~1.5 M credentials is hashed on every map probe
 * ({@code CredentialLongMap.find}, the delegation lookups of the reward calculation and the
 * per-output fold's canonicalisation), and recomputing the 28-byte {@link Arrays#hashCode} on each
 * probe dominated those paths. The cached value is exactly what the record's {@code hashCode}
 * computed, so the {@code equals}/{@code hashCode} contract is unchanged; the accessors keep the
 * record's names and shapes ({@link #isScript()}, {@link #hash()}) so call sites are untouched.
 *
 * <p>No reflective record use depends on this being a record: the forensics JSON writer's {@code
 * Record} branch only ever sees the error decoder's own {@code Cred} values, and the test helpers
 * that branch on {@code isRecord()} fall back to {@code equals}/{@code toString} for anything else.
 */
public final class Credential {

  private final boolean isScript;
  private final byte[] hash;
  /** {@code 31 * Boolean.hashCode(isScript) + Arrays.hashCode(hash)} — computed once. */
  private final int hashCode;

  public Credential(boolean isScript, byte[] hash) {
    if (hash.length != 28) {
      throw new IllegalArgumentException("credential hash must be 28 bytes, was " + hash.length);
    }
    this.isScript = isScript;
    this.hash = hash.clone();
    this.hashCode = 31 * Boolean.hashCode(isScript) + Arrays.hashCode(this.hash);
  }

  public static Credential keyHash(byte[] hash) {
    return new Credential(false, hash);
  }

  public static Credential scriptHash(byte[] hash) {
    return new Credential(true, hash);
  }

  public boolean isScript() {
    return isScript;
  }

  public byte[] hash() {
    return hash.clone();
  }

  /**
   * The credential hash <b>without</b> the defensive copy — for read-only encode/compare call sites
   * that never retain the array. The credential stays immutable: treat the result as read-only.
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
    if (o == this) {
      return true;
    }
    if (!(o instanceof Credential c)) {
      return false;
    }
    // The cached hashes reject a mismatch without touching the 28-byte arrays; equal hashes still
    // fall through to the content comparison, so the contract is exactly the record's.
    return c.isScript == isScript && c.hashCode == hashCode && Arrays.equals(c.hash, hash);
  }

  @Override
  public int hashCode() {
    return hashCode;
  }

  @Override
  public String toString() {
    return (isScript ? "script:" : "key:") + HexFormat.of().formatHex(hash);
  }
}
