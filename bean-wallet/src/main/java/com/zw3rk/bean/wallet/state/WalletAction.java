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
import java.util.Set;

public sealed interface WalletAction {

  record AddWallet(String name, HdWallet wallet) implements WalletAction {}

  record RemoveWallet(String name) implements WalletAction {}

  record SwitchWallet(String name) implements WalletAction {}

  /** Select a derivation account (CIP-1852 {@code account'} index) within the active wallet. */
  record SelectAccount(int accountIndex) implements WalletAction {}

  record InitiateSync() implements WalletAction {}

  record SyncProgress(int addressesScanned, int utxosFound) implements WalletAction {}

  record SyncComplete(
      long lovelaceBalance,
      Set<WalletState.UtxoEntry> utxos,
      long tipSlot,
      int externalCount,
      int internalCount)
      implements WalletAction {}

  record SyncFailed(String error) implements WalletAction {}

  record TipUpdated(long newSlot) implements WalletAction {}
}
