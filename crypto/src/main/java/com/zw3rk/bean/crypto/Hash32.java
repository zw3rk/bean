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

import java.util.HexFormat;

/**
 * A 32-byte content-identity value — the {@code HASH} width (Blake2b-256): tx ids, block/header
 * hashes, datum hashes, auxiliary-data hashes. A safe map key with value semantics (defensive copy
 * in/out, content equality, cached hash); see {@link ContentBytes}. This is the general 32-byte
 * wrapper; the domain-typed {@link TxId} / {@link BlockId} carry the same width but are distinct
 * types (a {@link TxId} never equals a {@code Hash32} with identical bytes).
 */
public final class Hash32 extends ContentBytes {

  /** The Blake2b-256 / HASH width in bytes. */
  public static final int LENGTH = 32;

  private Hash32(byte[] bytes) {
    super(bytes, LENGTH, "Hash32");
  }

  /** Wrap exactly 32 bytes (defensively copied). */
  public static Hash32 of(byte[] bytes) {
    return new Hash32(bytes);
  }

  /** Wrap a 64-char hex string (32 bytes). */
  public static Hash32 fromHex(String hex) {
    return new Hash32(HexFormat.of().parseHex(hex));
  }
}
