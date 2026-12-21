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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.security.MessageDigest;

/**
 * A producer pool's Peras voting credentials (Wave P5): the 28-byte pool-id hash that names the
 * pool's committee seat and the BLS12-381 voting secret key for that seat.
 *
 * <p>The secret key is never rendered: {@link #toString()} shows only the public pool id and a
 * {@code REDACTED} marker, {@link #equals(Object)}/{@link #hashCode()} do not leak it into logs
 * either (equality is for credential identity checks in tests/wiring only; the key itself never
 * leaves the voting loop except into {@link PerasBls} signing calls ({@code blsSecretKey()}
 * is package-private, L-1)).
 */
public final class PerasVoterCredentials {

  /** The pool-id hash length (28 bytes, as every ledger pool id). */
  public static final int POOL_ID_LEN = 28;

  private final byte[] poolId;
  private final BigInteger blsSecretKey;

  public PerasVoterCredentials(byte[] poolId, BigInteger blsSecretKey) {
    Objects.requireNonNull(poolId, "poolId");
    Objects.requireNonNull(blsSecretKey, "blsSecretKey");
    if (poolId.length != POOL_ID_LEN) {
      throw new IllegalArgumentException(
          "Peras pool id must be exactly " + POOL_ID_LEN + " bytes, got " + poolId.length);
    }
    if (blsSecretKey.signum() <= 0 || blsSecretKey.compareTo(BlsVote.GROUP_ORDER) >= 0) {
      throw new IllegalArgumentException("Peras BLS secret key out of scalar range");
    }
    this.poolId = poolId.clone();
    // BigInteger is immutable: no defensive copy needed (and none possible that adds safety).
    this.blsSecretKey = blsSecretKey;
  }

  /** The public pool id (defensive copy). */
  public byte[] poolId() {
    return poolId.clone();
  }

  // L-1: package-private only — the voting loop (same package) signs with it; no public
  // accessor may hand raw secret material to arbitrary holders of a loop reference.
  BigInteger blsSecretKey() {
    return blsSecretKey;
  }

  /** Constant-time 32-byte big-endian scalar encoding for {@link #equals}. */
  private byte[] scalarBytes32() {
    byte[] raw = blsSecretKey.toByteArray();
    byte[] out = new byte[32];
    int src = Math.max(0, raw.length - 32);
    int len = Math.min(32, raw.length);
    System.arraycopy(raw, src, out, 32 - len, len);
    return out;
  }

  /** The public pool id in hex (safe to log: it is the on-chain pool hash, not a secret). */
  public String poolIdHex() {
    return HexFormat.of().formatHex(poolId);
  }

  @Override
  public boolean equals(Object other) {
    // L-1: constant-time secret comparison (fixed-width 32-byte scalars, MessageDigest.isEqual).
    return other instanceof PerasVoterCredentials that
        && Arrays.equals(poolId, that.poolId)
        && MessageDigest.isEqual(scalarBytes32(), that.scalarBytes32());
  }

  @Override
  public int hashCode() {
    // L-1: derived from the PUBLIC pool id only — never secret material.
    return Arrays.hashCode(poolId);
  }

  /** Redacted rendering: the secret key never appears, in any form. */
  @Override
  public String toString() {
    return "PerasVoterCredentials[poolId=" + poolIdHex() + ", blsSecretKey=REDACTED]";
  }
}
