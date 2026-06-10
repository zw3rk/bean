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

import com.zw3rk.bean.wallet.core.HdWallet;
import java.util.List;
import java.util.Set;

/** Immutable wallet state. Supports multiple named wallets. */
public record WalletState(
    List<WalletInfo> wallets,
    String activeWallet,
    long lovelaceBalance,
    Set<UtxoEntry> utxos,
    long tipSlot,
    boolean isSyncing,
    int addressesScanned,
    int utxosFound,
    int externalAddressCount,
    int internalAddressCount,
    String errorMessage,
    int activeAccount) {

  /** Defensive canonical constructor — makes collections immutable. */
  public WalletState {
    wallets = List.copyOf(wallets);
    utxos = Set.copyOf(utxos);
  }

  public static WalletState initial() {
    return new WalletState(List.of(), null, 0L, Set.of(), 0L, false, 0, 0, 0, 0, null, 0);
  }

  public record UtxoEntry(String txIdHex, int index, long lovelace, String address) {}

  public record WalletInfo(String name, HdWallet wallet) {}

  public HdWallet activeHdWallet() {
    if (activeWallet == null) return null;
    return wallets.stream()
        .filter(w -> w.name().equals(activeWallet))
        .map(WalletInfo::wallet)
        .findFirst()
        .orElse(null);
  }

  public String adaBalanceDisplay() {
    return String.format("%.6f ADA", lovelaceBalance / 1_000_000.0);
  }
}
