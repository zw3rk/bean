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
import java.util.Objects;

/**
 * Where a transaction landed and its raw body bytes (ADR-0011, Tier&nbsp;1 {@code tx-id -> &#123;slot,
 * blockNo, bytes&#125;}). Backs tx-by-id lookups and UtxoRPC {@code ReadTx}; the bytes are the
 * transaction body CBOR exactly as decoded (never a re-encoding), so a hash over them is stable.
 */
public record TxRecord(IndexPoint point, long blockNo, int blockIndex, byte[] bytes) {

  public TxRecord {
    Objects.requireNonNull(point, "point");
    Objects.requireNonNull(bytes, "bytes");
    if (blockNo < 0 || blockIndex < 0) {
      throw new IllegalArgumentException("blockNo/blockIndex must be non-negative");
    }
    bytes = bytes.clone();
  }

  public long slot() {
    return point.slot();
  }

  /** The raw transaction body CBOR. <b>Returns a copy.</b> */
  @Override
  public byte[] bytes() {
    return bytes.clone();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof TxRecord t
        && point.equals(t.point)
        && blockNo == t.blockNo
        && blockIndex == t.blockIndex
        && Arrays.equals(bytes, t.bytes);
  }

  @Override
  public int hashCode() {
    int h = point.hashCode();
    h = 31 * h + Long.hashCode(blockNo);
    h = 31 * h + blockIndex;
    h = 31 * h + Arrays.hashCode(bytes);
    return h;
  }
}
