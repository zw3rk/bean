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

  /** Rename a wallet in place (keeps its keys); updates the active selection if it matched. */
  record RenameWallet(String oldName, String newName) implements WalletAction {}

  record SwitchWallet(String name) implements WalletAction {}

  /**
   * Change what the UI shows — the whole portfolio, one wallet's accounts aggregated, or a single
   * account. Display only (every account is kept synced), so it never triggers a re-sync. {@code
   * accountIndex} applies when {@code scope == ACCOUNT}.
   */
  record SetScope(WalletState.Scope scope, int accountIndex) implements WalletAction {}

  /** A sync pass began — show the syncing indicator and clear any prior error. */
  record SyncStarted() implements WalletAction {}

  /** One account's funds were (re)synced — replace just that account's snapshot. */
  record AccountSynced(
      int accountIndex,
      long lovelaceBalance,
      Set<WalletState.UtxoEntry> utxos,
      int externalCount,
      int internalCount)
      implements WalletAction {}

  /** A sync pass finished — clear the syncing indicator and record the chain tip. */
  record SyncFinished(long tipSlot) implements WalletAction {}

  record SyncFailed(String error) implements WalletAction {}
}
