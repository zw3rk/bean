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
package com.zw3rk.bean.ledger.conway;

import java.util.Arrays;
import java.util.Objects;

/**
 * A wire-neutral reference to a serialized transaction.
 *
 * <p>The transaction id is the 32-byte Blake2b-256 hash of the transaction body. The size is the
 * serialized standalone transaction size used for forge byte-budget accounting. The id is copied at
 * construction and exposure, so this value is immutable and safe to pass across module boundaries.
 */
public record TransactionRef(byte[] txId, long size) {

  public TransactionRef {
    txId = Objects.requireNonNull(txId, "txId must not be null").clone();
    if (txId.length != 32) {
      throw new IllegalArgumentException("txId must be 32 bytes: " + txId.length);
    }
    if (size < 0) {
      throw new IllegalArgumentException("transaction size must be non-negative: " + size);
    }
  }

  /** Return a defensive copy of the transaction id. */
  @Override
  public byte[] txId() {
    return txId.clone();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof TransactionRef ref && ref.size == size && Arrays.equals(ref.txId, txId);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(txId) + Long.hashCode(size);
  }
}
