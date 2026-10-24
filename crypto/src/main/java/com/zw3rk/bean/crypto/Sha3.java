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
import org.bouncycastle.crypto.digests.SHA3Digest;

/**
 * SHA3-256 hashing via BouncyCastle (rule 10 — never hand-rolled). This is FIPS-202 SHA3 (padding
 * {@code 0x06}), <b>not</b> the legacy Keccak-256 ({@code 0x01} padding) that Ethereum uses.
 *
 * <p>The Shelley-based eras and Conway use Blake2b throughout; SHA3-256 appears only in the
 * <b>Byron</b> era, where an address hash is the double hash {@code Blake2b224(SHA3-256(·))} over
 * the CBOR of {@code [addrRoot-spending-data, attrs, addrType]} (see the genesis-sync plan, M8.8).
 * Kept here next to {@link Blake2b}/{@link Blake2s} so all hash primitives share one home.
 */
public final class Sha3 {

  private Sha3() {}

  private static final ThreadLocal<SHA3Digest> DIGEST_256 =
      ThreadLocal.withInitial(() -> new SHA3Digest(256));

  /** SHA3-256 (32-byte) digest. */
  public static byte[] hash256(byte[] data) {
    Objects.requireNonNull(data, "data must not be null");
    SHA3Digest digest = DIGEST_256.get();
    digest.reset();
    digest.update(data, 0, data.length);
    byte[] out = new byte[32];
    digest.doFinal(out, 0);
    return out;
  }
}
