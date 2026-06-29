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
package com.zw3rk.bean.index;

import java.util.Arrays;

/**
 * A content-equality wrapper for a {@code byte[]} used as a hash-map key (ADR-0021 #123) — replaces
 * the hex-{@code String} keys the secondary indexes used. A hex {@code String} of a 57-byte address
 * is a {@code String} object plus a ~114-byte Latin-1 backing array; this wraps the original bytes
 * with a cached hash and <b>no copy</b> (the index's {@code byte[]}s are already immutable /
 * defensively copied at their source), so a distinct key costs only this small wrapper, not a
 * separate hex string.
 */
final class ByteKey {

  private final byte[] bytes;
  private final int hash;

  ByteKey(byte[] bytes) {
    this.bytes = bytes; // shared, not copied — the source array is immutable
    this.hash = Arrays.hashCode(bytes);
  }

  /** The wrapped bytes (shared, not copied — the source array is immutable). */
  byte[] bytes() {
    return bytes;
  }

  @Override
  public boolean equals(Object o) {
    return this == o || (o instanceof ByteKey b && hash == b.hash && Arrays.equals(bytes, b.bytes));
  }

  @Override
  public int hashCode() {
    return hash;
  }
}
