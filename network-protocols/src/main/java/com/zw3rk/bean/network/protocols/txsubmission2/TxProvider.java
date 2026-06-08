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

import java.util.List;

/**
 * The source a TxSubmission2 <em>provider</em> (initiator/outbound) announces and serves to a peer:
 * our mempool, viewed in arrival order through a monotone index (so "give me the next entries after
 * N" yields fresh transactions in order — dependent txs stay ordered). Implemented in node-app over
 * the ledger {@code Mempool} (keeps the ledger dependency out of network-protocols, like {@link
 * com.zw3rk.bean.network.protocols.ChainReader} for ChainSync).
 */
public interface TxProvider {

  /**
   * A mempool entry to announce: the txid (32-byte Blake2b-256 of the tx body), the transaction's
   * wire size in bytes, and the inner standalone Conway tx CBOR (for {@code MsgReplyTxs}).
   */
  record Entry(byte[] txId, long size, byte[] tx) {}

  /**
   * Up to {@code max} entries at mempool positions {@code [fromIndex, …)}, in arrival order (fewer,
   * or empty, when the mempool has no more). The provider advances {@code fromIndex} as it
   * announces; a static mempool simply runs dry.
   */
  List<Entry> entriesFrom(int fromIndex, int max);
}
