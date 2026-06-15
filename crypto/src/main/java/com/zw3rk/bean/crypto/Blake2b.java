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

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Objects;
import org.bouncycastle.crypto.digests.Blake2bDigest;

/**
 * Blake2b hashing via BouncyCastle (rule 10 — never hand-rolled). Cardano uses Blake2b-256 ({@code
 * HASH}: block/header/tx ids) and Blake2b-224 ({@code ADDRHASH}: key/script hashes).
 */
public final class Blake2b {

  private Blake2b() {}

  /** Blake2b-256 (32-byte) digest. */
  public static byte[] hash256(byte[] data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, 256);
  }

  /** Blake2b-224 (28-byte) digest. */
  public static byte[] hash224(byte[] data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, 224);
  }

  /** Blake2b-512 (64-byte) digest (e.g. the Mithril STM lottery eval). */
  public static byte[] hash512(byte[] data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, 512);
  }

  /** Blake2b-128 (16-byte) digest (e.g. the Mithril STM aggregate-signature scalars). */
  public static byte[] hash128(byte[] data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash(data, 128);
  }

  /** Blake2b-256 over a memory segment (copies into a byte[] for the digest). */
  public static byte[] hash256(MemorySegment data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash256(data.toArray(ValueLayout.JAVA_BYTE));
  }

  /** Blake2b-224 over a memory segment (copies into a byte[] for the digest). */
  public static byte[] hash224(MemorySegment data) {
    Objects.requireNonNull(data, "data must not be null");
    return hash224(data.toArray(ValueLayout.JAVA_BYTE));
  }

  private static byte[] hash(byte[] data, int bits) {
    Blake2bDigest digest = new Blake2bDigest(bits);
    digest.update(data, 0, data.length);
    byte[] out = new byte[bits / 8];
    digest.doFinal(out, 0);
    return out;
  }
}
