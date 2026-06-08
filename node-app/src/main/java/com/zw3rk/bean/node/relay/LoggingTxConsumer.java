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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A {@link TxConsumer} that decodes each pulled transaction, derives its txid (Blake2b-256 of the
 * transaction body), records it, and logs the pull. It demonstrates the TxSubmission2 consumer side
 * end-to-end against a stock node — the node announces a submitted transaction and we pull it. A
 * full node would instead admit each transaction to the ledger {@code Mempool} (revalidating on tip
 * changes); this records-and-logs sink keeps the relay/forge driver free of ledger state.
 */
public final class LoggingTxConsumer implements TxConsumer {

  private final Set<String> seen = ConcurrentHashMap.newKeySet();
  private final List<byte[]> received = new CopyOnWriteArrayList<>();

  @Override
  public boolean hasTx(byte[] txId) {
    return seen.contains(HexFormat.of().formatHex(txId));
  }

  @Override
  public void receive(byte[] tx) {
    byte[] body = ConwayTx.decodeTransaction(tx).rawBody();
    String txId = HexFormat.of().formatHex(Blake2b.hash256(body));
    seen.add(txId);
    received.add(tx);
    System.out.printf("pulled tx %s (%d bytes) via TxSubmission2%n", txId, tx.length);
  }

  /** The transactions pulled so far (inner Conway tx CBOR), in arrival order. */
  public List<byte[]> received() {
    return List.copyOf(received);
  }
}
