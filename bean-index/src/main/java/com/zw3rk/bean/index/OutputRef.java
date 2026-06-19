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

import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * An output reference: the {@code (transaction-id, output-index)} pair that uniquely names a
 * transaction output across all of history (ADR-0011, the index's primary key). This is the same
 * thing a {@link Transaction.Input} points at — {@link #of(Transaction.Input)} bridges the two — but
 * modelled here as a clean, decoupled index key with value semantics and Kupo's textual form.
 *
 * <p>Immutable value: the 32-byte txId is defensively copied, {@code equals}/{@code hashCode} are by
 * value, and {@link #compareTo} gives the sorted-key order the storage segments rely on.
 */
public record OutputRef(byte[] txId, long index) implements Comparable<OutputRef> {

  /** Transaction-id length: Blake2b-256. */
  public static final int TXID_LEN = 32;

  /** Validates the id/index and defensively copies the txId (CLAUDE.md byte[]-copy rule). */
  public OutputRef {
    Objects.requireNonNull(txId, "txId");
    if (txId.length != TXID_LEN) {
      throw new IllegalArgumentException("txId must be " + TXID_LEN + " bytes, got " + txId.length);
    }
    if (index < 0) {
      throw new IllegalArgumentException("output index must be non-negative: " + index);
    }
    txId = txId.clone();
  }

  /** Bridge from a ledger-conway spend reference. */
  public static OutputRef of(Transaction.Input input) {
    return new OutputRef(input.txId(), input.index());
  }

  /** The transaction id. <b>Returns a copy.</b> */
  @Override
  public byte[] txId() {
    return txId.clone();
  }

  /** Lowercase hex of the transaction id. */
  public String txIdHex() {
    return HexFormat.of().formatHex(txId);
  }

  /** True iff {@code candidate} equals this ref's txId, without exposing a copy. */
  public boolean hasTxId(byte[] candidate) {
    return Arrays.equals(txId, candidate);
  }

  /** Sorted-key order: by txId bytes (unsigned), then by output index. */
  @Override
  public int compareTo(OutputRef other) {
    int byTx = Arrays.compareUnsigned(txId, other.txId);
    return byTx != 0 ? byTx : Long.compare(index, other.index);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof OutputRef r && index == r.index && Arrays.equals(txId, r.txId);
  }

  @Override
  public int hashCode() {
    return 31 * Long.hashCode(index) + Arrays.hashCode(txId);
  }

  /** Kupo wire form: {@code output_index@transaction_id}. */
  @Override
  public String toString() {
    return index + "@" + txIdHex();
  }
}
