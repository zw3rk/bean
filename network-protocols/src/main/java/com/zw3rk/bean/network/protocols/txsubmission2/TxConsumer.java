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
package com.zw3rk.bean.network.protocols.txsubmission2;

/**
 * The sink a TxSubmission2 <em>consumer</em> (responder/inbound) pulls a peer's transactions into:
 * our mempool. {@link #hasTx} lets the consumer skip requesting transactions it already holds (the
 * dedup the protocol expects); {@link #receive} hands over an inner standalone Conway tx CBOR to be
 * decoded and added. Implemented in node-app over the ledger {@code Mempool}.
 */
public interface TxConsumer {

  /** Whether {@code txId} (32-byte tx-body hash) is already in our mempool — if so, don't request it. */
  boolean hasTx(byte[] txId);

  /** Accept a received transaction (inner standalone Conway tx CBOR) for mempool admission. */
  void receive(byte[] tx);
}
