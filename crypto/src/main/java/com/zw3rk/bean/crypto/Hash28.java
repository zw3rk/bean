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
 * A 28-byte content-identity value — the {@code ADDRHASH} width (Blake2b-224): payment/stake key
 * hashes, script hashes, pool ids. A safe map key with value semantics (defensive copy in/out,
 * content equality, cached hash); see {@link ContentBytes}. This type only asserts the
 * <em>width</em> (28 bytes) — it does not itself hash; use {@link Blake2b#hash224} to produce the
 * bytes.
 */
public final class Hash28 extends ContentBytes {

  /** The Blake2b-224 / ADDRHASH width in bytes. */
  public static final int LENGTH = 28;

  private Hash28(byte[] bytes) {
    super(bytes, LENGTH, "Hash28");
  }

  /** Wrap exactly 28 bytes (defensively copied). */
  public static Hash28 of(byte[] bytes) {
    return new Hash28(bytes);
  }

  /** Wrap a 56-char hex string (28 bytes). */
  public static Hash28 fromHex(String hex) {
    return new Hash28(HexFormat.of().parseHex(hex));
  }
}
