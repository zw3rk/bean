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
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import java.util.ArrayList;
import java.util.List;

/**
 * The TxSubmission2 provider (initiator) source backed by the node's {@link Mempool}: announces and
 * serves our mempool's transactions to a peer in arrival order, so a transaction submitted to this
 * node (over N2C or N2N) diffuses to peers. The mirror of {@link MempoolTxConsumer}; together they
 * make the mempool the single hub for both directions of N2N tx-submission.
 *
 * <p>The index is into a current mempool snapshot; if the mempool drains (a tx lands in a block)
 * mid-session the cursor can skip an entry — acceptable for diffusion (the peer re-learns it via
 * the block). A stable mempool reader/snapshot cursor is the production refinement.
 */
public final class MempoolTxProvider implements TxProvider {

  private final Mempool mempool;

  public MempoolTxProvider(Mempool mempool) {
    this.mempool = mempool;
  }

  @Override
  public List<Entry> entriesFrom(int fromIndex, int max) {
    List<Mempool.Tx> snapshot = mempool.snapshot();
    List<Entry> out = new ArrayList<>();
    for (int i = fromIndex; i < snapshot.size() && out.size() < max; i++) {
      Mempool.Tx tx = snapshot.get(i);
      tx.standaloneCbor()
          .ifPresent(cbor -> out.add(new Entry(tx.transaction().txId(), cbor.length, cbor)));
    }
    return out;
  }

  @Override
  public long changeVersion() {
    return mempool.changeVersion();
  }

  @Override
  public void awaitChange(long lastSeenVersion, java.time.Duration timeout) {
    mempool.awaitChange(lastSeenVersion, timeout);
  }
}
