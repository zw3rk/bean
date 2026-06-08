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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;

/**
 * The TxSubmission2 consumer (responder) sink backed by the node's {@link Mempool}: peers' pulled
 * transactions are admitted to the same mempool that N2C submissions feed and the forge draws from,
 * so a transaction reaching the node by any route is validated once and then forged/diffused.
 * {@link #hasTx} lets the consumer skip requesting transactions already held (the protocol's dedup).
 */
public final class MempoolTxConsumer implements TxConsumer {

  private final Mempool mempool;

  public MempoolTxConsumer(Mempool mempool) {
    this.mempool = mempool;
  }

  @Override
  public boolean hasTx(byte[] txId) {
    return mempool.hasTx(txId);
  }

  @Override
  public void receive(byte[] tx) {
    mempool.admit(tx); // validated + de-duplicated by the mempool; a rejected tx is simply dropped
  }
}
