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
 * An any-length content-identity value — the general-purpose safe dedup/map key for raw {@code
 * byte[]} content of no fixed width (a composite asset id, a raw address, a serialized structure).
 * The direct fix for the 2026-07-15 IMM-01/E2 finding: {@code byte[]}-keyed maps that used
 * reference equality (so a byte-identical lookup missed) or exposed a mutable backing array (so a
 * live key could be silently corrupted). Value semantics — defensive copy in/out, content equality,
 * cached hash — come from {@link ContentBytes}; any length (including empty) is accepted.
 */
public final class BytesKey extends ContentBytes {

  private BytesKey(byte[] bytes) {
    super(bytes, "BytesKey");
  }

  /** Wrap arbitrary bytes as a content-addressed key (defensively copied). */
  public static BytesKey of(byte[] bytes) {
    return new BytesKey(bytes);
  }

  /** Wrap the bytes decoded from an even-length hex string. */
  public static BytesKey fromHex(String hex) {
    return new BytesKey(HexFormat.of().parseHex(hex));
  }
}
