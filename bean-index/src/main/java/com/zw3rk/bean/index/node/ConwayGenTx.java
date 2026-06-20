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
package com.zw3rk.bean.index.node;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import java.util.List;

/**
 * The HardFork {@code GenTx} envelope LocalTxSubmission carries, for a standalone Conway
 * transaction (ADR-0011 — the submit proxy). ouroboros-consensus encodes a HardFork GenTx as {@code
 * [eraIndex, innerGenTx]}; for Conway the inner GenTx is the transaction wrapped CBOR-in-CBOR, so
 * the wire form is {@code [6, #6.24(bstr .cbor tx)]} (mirrors {@code node-app}'s GenTx, which
 * bean-index cannot depend on as it is at the same module rank).
 */
public final class ConwayGenTx {

  /** Conway's HardFork era index (the {@code ns8}/telescope arm). */
  private static final int CONWAY_ERA_INDEX = 6;

  private ConwayGenTx() {}

  /**
   * Wrap a standalone Conway transaction as a Conway HardFork GenTx: {@code [6, #6.24(bstr tx)]}.
   */
  public static byte[] wrap(byte[] txCbor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(CONWAY_ERA_INDEX)
        .writeTag(24)
        .writeBytes(txCbor)
        .toByteArray();
  }

  /**
   * The transaction id (Blake2b-256 of the transaction body) of a standalone Conway transaction
   * {@code [body, witness_set, is_valid, auxiliary_data]} — the body is its first element.
   */
  public static byte[] txId(byte[] txCbor) {
    List<byte[]> items = ConwayTx.rawItems(txCbor);
    if (items.isEmpty()) {
      throw new IllegalArgumentException("not a transaction array");
    }
    return ConwayTx.txId(items.get(0));
  }
}
