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

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/**
 * Reconciles the wallet's <b>confirmed</b> UTxOs with its own <b>pending</b> (mempool) transactions
 * to produce the <b>spendable</b> set — the UTxOs coin selection may actually use, and the basis
 * for the spendable balance.
 *
 * <p>Without this, a second send while a first is still in flight re-selects a UTxO the pending tx
 * already consumed; the node rejects it ("input not found in UTxO", because its mempool has already
 * spent that input). So the spendable set is:
 *
 * <pre>
 *   confirmed  −  {outputs our pending txs spend}  +  {our pending txs' own (change) outputs}
 * </pre>
 *
 * Removing pending-spent inputs prevents the double-spend; adding our pending change outputs lets a
 * follow-up send chain off the in-flight change (the node's mempool accepts chained transactions),
 * so the user isn't blocked until the first confirms. Pure and single-threaded — directly testable.
 */
public final class MempoolUtxos {

  private MempoolUtxos() {}

  /**
   * The spendable UTxOs given the confirmed set and the wallet's relevant pending transactions
   * (caller filters {@code pending} to those that touch the account in question).
   */
  public static List<WalletState.UtxoEntry> spendable(
      Collection<WalletState.UtxoEntry> confirmed, Collection<MempoolView.Entry> pending) {
    Set<String> spent = new HashSet<>();
    for (MempoolView.Entry e : pending) {
      spent.addAll(e.inputs());
    }

    // Keyed by "txid#ix" so a pending output already consumed by another pending tx (a chain) is
    // not
    // offered twice, and a confirmed UTxO spent by a pending tx is dropped.
    LinkedHashMap<String, WalletState.UtxoEntry> byKey = new LinkedHashMap<>();
    for (WalletState.UtxoEntry u : confirmed) {
      String key = u.txIdHex() + "#" + u.index();
      if (!spent.contains(key)) {
        byKey.put(key, u);
      }
    }
    for (MempoolView.Entry e : pending) {
      for (MempoolView.Out o : e.outputs()) {
        if (!o.ours() || spent.contains(o.key()) || byKey.containsKey(o.key())) {
          continue;
        }
        int hash = o.key().indexOf('#');
        if (hash < 0) {
          continue;
        }
        int index;
        try {
          index = Integer.parseInt(o.key().substring(hash + 1));
        } catch (NumberFormatException ignored) {
          continue;
        }
        byKey.put(
            o.key(),
            new WalletState.UtxoEntry(
                o.key().substring(0, hash), index, o.lovelace(), o.addressHex()));
      }
    }
    return new ArrayList<>(byKey.values());
  }

  /** The spendable balance: the total lovelace of {@link #spendable}. */
  public static long balance(
      Collection<WalletState.UtxoEntry> confirmed, Collection<MempoolView.Entry> pending) {
    long total = 0;
    for (WalletState.UtxoEntry u : spendable(confirmed, pending)) {
      total += u.lovelace();
    }
    return total;
  }
}
