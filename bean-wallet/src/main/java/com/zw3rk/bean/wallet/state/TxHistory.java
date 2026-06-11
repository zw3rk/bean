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
package com.zw3rk.bean.wallet.state;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The wallet's <b>confirmed</b> transaction history, built by following the node's chain
 * (LocalChainSync). Each entry is a transaction that touches the wallet (pays one of our addresses
 * or spends one of our UTxOs), tagged with the block it landed in — so the Transactions view can
 * show live confirmation depth (tip block − inclusion block) and the flow graph can show multi-hop
 * chains. Node state, not wallet state, so it has its own observable. Newest transaction first.
 *
 * @param knownValues the lovelace value of every one of our UTxOs the follower has ever seen
 *     (seeded with the current set, grown as outputs appear) — keyed by {@code "txid#ix"}. Lets the
 *     flow graph draw a tx's <em>consumed</em> inputs as nodes even after they have left the
 *     unspent set.
 */
public record TxHistory(long tipBlockNo, List<Tx> txs, Map<String, Long> knownValues) {

  public TxHistory {
    txs = List.copyOf(txs);
    knownValues = Map.copyOf(knownValues);
  }

  /**
   * A confirmed wallet-relevant transaction.
   *
   * @param txId the transaction id (hex)
   * @param blockNo the block it landed in
   * @param fee the transaction fee (lovelace)
   * @param netLovelace the wallet's perspective: {@code +received} or {@code -(sent + fee)}
   * @param accounts the wallet accounts it touches (for scoping)
   * @param inputs the consumed outputs as {@code "txid#ix"} keys (for the flow graph)
   * @param outputs the produced outputs (for the flow graph)
   */
  public record Tx(
      String txId,
      long blockNo,
      long fee,
      long netLovelace,
      Set<Integer> accounts,
      List<String> inputs,
      List<MempoolView.Out> outputs) {

    public Tx {
      accounts = Set.copyOf(accounts);
      inputs = List.copyOf(inputs);
      outputs = List.copyOf(outputs);
    }
  }

  /** Nothing followed yet. */
  public static final TxHistory EMPTY = new TxHistory(0, List.of(), Map.of());

  /** Confirmation depth of {@code t}: 1 at the tip, growing as the chain advances. */
  public int confirmations(Tx t) {
    return (int) Math.max(1, tipBlockNo - t.blockNo() + 1);
  }
}
