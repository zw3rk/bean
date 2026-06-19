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
package com.zw3rk.bean.index.utxorpc;

import com.zw3rk.bean.index.OutputRef;
import java.util.Arrays;
import java.util.Objects;

/**
 * The UtxoRPC {@code TxoRef} ({@code hash} ‖ {@code index}) — the U5C query vocabulary's reference
 * to a transaction output (ADR-0011, the UtxoRPC surface). Bridges to the index's {@link OutputRef}.
 */
public record U5cTxoRef(byte[] hash, long index) {

  public U5cTxoRef {
    Objects.requireNonNull(hash, "hash");
    if (index < 0) {
      throw new IllegalArgumentException("index must be non-negative");
    }
    hash = hash.clone();
  }

  @Override
  public byte[] hash() {
    return hash.clone();
  }

  /** The index's output reference for this TxoRef (validates the 32-byte transaction hash). */
  public OutputRef toOutputRef() {
    return new OutputRef(hash, index);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof U5cTxoRef r && index == r.index && Arrays.equals(hash, r.hash);
  }

  @Override
  public int hashCode() {
    return 31 * Long.hashCode(index) + Arrays.hashCode(hash);
  }
}
