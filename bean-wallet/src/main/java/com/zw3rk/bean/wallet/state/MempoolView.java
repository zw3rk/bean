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
import java.util.Set;

/**
 * A snapshot of the node's mempool, as read over N2C LocalTxMonitor — the pending transactions the
 * node holds (and will diffuse), plus the mempool's used/total byte budget. This mirrors node
 * state, not wallet state, so it lives in its own observable rather than in {@link WalletState}.
 */
public record MempoolView(long capacityBytes, long sizeBytes, List<Entry> entries) {

  public MempoolView {
    entries = List.copyOf(entries); // immutable snapshot
  }

  /**
   * One pending transaction in the node's mempool.
   *
   * @param txIdHex the transaction id (hex)
   * @param sizeBytes the standalone transaction's on-wire size
   * @param totalOutputLovelace the sum of all its outputs (whole-tx value, not wallet-specific)
   * @param netLovelace the wallet's perspective: {@code +received} (paid to our addresses) or
   *     {@code -(sent + fee)} (spends our UTxOs); {@code 0} when the tx does not touch the wallet
   * @param accounts the wallet accounts this tx touches (for scoping the Transactions view); empty
   *     when it does not touch the wallet
   * @param mine whether the transaction touches the wallet (spends a UTxO of ours or pays one of
   *     our addresses)
   * @param inputs the transaction's inputs as {@code "txid#ix"} keys (for the flow graph to draw an
   *     edge from each of our UTxOs it spends)
   * @param fee the transaction fee (lovelace) — labels the tx node in the flow graph
   * @param outputs the transaction's outputs (for the flow graph: each becomes a UTxO node, ours or
   *     foreign)
   */
  public record Entry(
      String txIdHex,
      int sizeBytes,
      long totalOutputLovelace,
      long netLovelace,
      Set<Integer> accounts,
      boolean mine,
      List<String> inputs,
      long fee,
      List<Out> outputs) {

    public Entry {
      accounts = Set.copyOf(accounts);
      inputs = List.copyOf(inputs);
      outputs = List.copyOf(outputs);
    }
  }

  /**
   * One transaction output, as the flow graph shows it: a UTxO ref, its address, value, ownership.
   */
  public record Out(String key, String addressHex, long lovelace, boolean ours) {}

  /** The empty mempool (nothing pending) — the initial view before the first sync. */
  public static final MempoolView EMPTY = new MempoolView(0, 0, List.of());

  /** The number of pending transactions. */
  public int count() {
    return entries.size();
  }
}
