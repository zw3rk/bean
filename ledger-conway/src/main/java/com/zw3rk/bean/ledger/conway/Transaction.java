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
import java.util.HexFormat;
import java.util.List;

/**
 * A Conway transaction, decoded to the fields M2 phase-1 validation needs: its
 * id (Blake2b-256 of the canonical body CBOR), inputs, outputs, fee, total
 * withdrawals, treasury donation, and whether it carries certificates (which
 * imply deposit movements not yet accounted in value conservation). Mint,
 * datums and scripts are not yet modelled.
 */
public record Transaction(
    byte[] txId,
    List<Input> inputs,
    List<Output> outputs,
    long fee,
    long withdrawals,
    long donation,
    Certificates certificates) {

  /** Convenience for tests: a transaction with no withdrawals/donation/certs. */
  public Transaction(byte[] txId, List<Input> inputs, List<Output> outputs, long fee) {
    this(txId, inputs, outputs, fee, 0, 0, Certificates.NONE);
  }

  /** A transaction input: a reference to a prior output {@code (txId, index)}. */
  public record Input(byte[] txId, long index) {
    @Override
    public boolean equals(Object o) {
      return o instanceof Input i && i.index == index && Arrays.equals(i.txId, txId);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(index) + Arrays.hashCode(txId);
    }

    @Override
    public String toString() {
      return HexFormat.of().formatHex(txId) + "#" + index;
    }
  }

  /** A transaction output: an address and a value. */
  public record Output(byte[] address, Value value) {}

  /** A value: lovelace plus a flag for whether native assets are attached. */
  public record Value(long coin, boolean hasMultiAsset) {
    public static Value ada(long coin) {
      return new Value(coin, false);
    }
  }
}
