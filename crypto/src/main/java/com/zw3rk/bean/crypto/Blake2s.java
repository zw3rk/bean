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
package com.zw3rk.bean.crypto;

import java.util.Objects;
import org.bouncycastle.crypto.digests.Blake2sDigest;

/**
 * Blake2s hashing via BouncyCastle (rule 10 — never hand-rolled). Distinct from {@link Blake2b}:
 * Blake2s is the 32-bit-word variant with a 256-bit maximum output. Cardano consensus/ledger use
 * Blake2b, but Mithril's Merkle-tree-backed structures (the cardano-database Merkle Mountain Range
 * over immutable-file digests) combine nodes with <b>Blake2s-256</b> — see the {@code
 * mithril-merkle-tree} crate's {@code MergeMKTreeNode} ({@code blake2::Blake2s256}).
 */
public final class Blake2s {

  private Blake2s() {}

  private static final ThreadLocal<Blake2sDigest> DIGEST_256 =
      ThreadLocal.withInitial(() -> new Blake2sDigest(256));

  /** Blake2s-256 (32-byte) digest. */
  public static byte[] hash256(byte[] data) {
    Objects.requireNonNull(data, "data must not be null");
    Blake2sDigest digest = DIGEST_256.get();
    digest.reset();
    digest.update(data, 0, data.length);
    byte[] out = new byte[32];
    digest.doFinal(out, 0);
    return out;
  }

  /** Blake2s-256 over the concatenation {@code left ‖ right} (the Merkle-node combine). */
  public static byte[] hash256(byte[] left, byte[] right) {
    Objects.requireNonNull(left, "left must not be null");
    Objects.requireNonNull(right, "right must not be null");
    Blake2sDigest digest = DIGEST_256.get();
    digest.reset();
    digest.update(left, 0, left.length);
    digest.update(right, 0, right.length);
    byte[] out = new byte[32];
    digest.doFinal(out, 0);
    return out;
  }
}
