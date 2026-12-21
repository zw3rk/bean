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

/**
 * A producer pool's Peras voting credentials (Wave P5): the 28-byte pool-id hash that names the
 * pool's committee seat and the BLS12-381 voting secret key for that seat.
 *
 * <p>The secret key is never rendered: {@link #toString()} shows only the public pool id and a
 * {@code REDACTED} marker, {@link #equals(Object)}/{@link #hashCode()} do not leak it into logs
 * either (equality is for credential identity checks in tests/wiring only; the key itself never
 * leaves the voting loop except into {@link PerasBls} signing calls).
 */
public record PerasVoterCredentials(byte[] poolId, BigInteger blsSecretKey) {

  /** The pool-id hash length (28 bytes, as every ledger pool id). */
  public static final int POOL_ID_LEN = 28;

  public PerasVoterCredentials {
    Objects.requireNonNull(poolId, "poolId");
    Objects.requireNonNull(blsSecretKey, "blsSecretKey");
    if (poolId.length != POOL_ID_LEN) {
      throw new IllegalArgumentException(
          "Peras pool id must be exactly " + POOL_ID_LEN + " bytes, got " + poolId.length);
    }
    if (blsSecretKey.signum() <= 0 || blsSecretKey.compareTo(BlsVote.GROUP_ORDER) >= 0) {
      throw new IllegalArgumentException("Peras BLS secret key out of scalar range");
    }
    poolId = poolId.clone();
    // BigInteger is immutable: no defensive copy needed (and none possible that adds safety).
  }

  @Override
  public byte[] poolId() {
    return poolId.clone();
  }

  /** The public pool id in hex (safe to log: it is the on-chain pool hash, not a secret). */
  public String poolIdHex() {
    return HexFormat.of().formatHex(poolId);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PerasVoterCredentials that
        && Arrays.equals(poolId, that.poolId)
        && blsSecretKey.equals(that.blsSecretKey);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(poolId) + blsSecretKey.hashCode();
  }

  /** Redacted rendering: the secret key never appears, in any form. */
  @Override
  public String toString() {
    return "PerasVoterCredentials[poolId=" + poolIdHex() + ", blsSecretKey=REDACTED]";
  }
}
