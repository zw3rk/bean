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
import java.util.List;
import java.util.Set;

public final class WalletReducer {

  private WalletReducer() {}

  public static WalletState reduce(WalletState old, WalletAction action) {
    return switch (action) {
      case WalletAction.AddWallet(String name, var wallet) -> {
        // Replacing a wallet with the same name is intentional (re-import).
        List<WalletState.WalletInfo> ws = new ArrayList<>(old.wallets());
        ws.removeIf(w -> w.name().equals(name));
        ws.add(new WalletState.WalletInfo(name, wallet));
        String active = old.activeWallet() != null ? old.activeWallet() : name;
        yield new WalletState(
            ws,
            active,
            old.lovelaceBalance(),
            old.utxos(),
            old.tipSlot(),
            old.isSyncing(),
            old.addressesScanned(),
            old.utxosFound(),
            old.externalAddressCount(),
            old.internalAddressCount(),
            old.errorMessage(),
            old.activeAccount());
      }
      case WalletAction.RemoveWallet(String name) -> {
        List<WalletState.WalletInfo> ws = new ArrayList<>(old.wallets());
        ws.removeIf(w -> w.name().equals(name));
        String active =
            name.equals(old.activeWallet())
                ? (ws.isEmpty() ? null : ws.get(0).name())
                : old.activeWallet();
        yield new WalletState(
            ws,
            active,
            old.lovelaceBalance(),
            old.utxos(),
            old.tipSlot(),
            old.isSyncing(),
            old.addressesScanned(),
            old.utxosFound(),
            old.externalAddressCount(),
            old.internalAddressCount(),
            old.errorMessage(),
            old.activeAccount());
      }
      case WalletAction.SwitchWallet(String name) -> {
        boolean exists = old.wallets().stream().anyMatch(w -> w.name().equals(name));
        String active = exists ? name : old.activeWallet();
        // Switching wallet resets to its first account; the UI re-syncs the new selection.
        yield new WalletState(
            old.wallets(),
            active,
            old.lovelaceBalance(),
            old.utxos(),
            old.tipSlot(),
            old.isSyncing(),
            old.addressesScanned(),
            old.utxosFound(),
            old.externalAddressCount(),
            old.internalAddressCount(),
            exists ? old.errorMessage() : "Wallet not found: " + name,
            exists ? 0 : old.activeAccount());
      }
      // Switching account clears the previous account's balance/UTxOs (they belong to a different
      // derivation path) and flags syncing; the forced re-sync that follows fills in the new
      // account.
      case WalletAction.SelectAccount(int accountIndex) ->
          new WalletState(
              old.wallets(),
              old.activeWallet(),
              0L,
              Set.of(),
              old.tipSlot(),
              true,
              0,
              0,
              0,
              0,
              null,
              accountIndex);
      case WalletAction.InitiateSync() ->
          new WalletState(
              old.wallets(),
              old.activeWallet(),
              old.lovelaceBalance(),
              old.utxos(),
              old.tipSlot(),
              true,
              0,
              0,
              old.externalAddressCount(),
              old.internalAddressCount(),
              null,
              old.activeAccount());
      case WalletAction.SyncProgress(int scanned, int found) ->
          new WalletState(
              old.wallets(),
              old.activeWallet(),
              old.lovelaceBalance(),
              old.utxos(),
              old.tipSlot(),
              true,
              scanned,
              found,
              old.externalAddressCount(),
              old.internalAddressCount(),
              null,
              old.activeAccount());
      case WalletAction.SyncComplete(long balance, var utxos, long tip, int ext, int internal) ->
          new WalletState(
              old.wallets(),
              old.activeWallet(),
              balance,
              utxos,
              tip,
              false,
              0,
              0,
              ext,
              internal,
              null,
              old.activeAccount());
      case WalletAction.SyncFailed(String err) ->
          new WalletState(
              old.wallets(),
              old.activeWallet(),
              old.lovelaceBalance(),
              old.utxos(),
              old.tipSlot(),
              false,
              old.addressesScanned(),
              old.utxosFound(),
              old.externalAddressCount(),
              old.internalAddressCount(),
              err,
              old.activeAccount());
      case WalletAction.TipUpdated(long newSlot) ->
          new WalletState(
              old.wallets(),
              old.activeWallet(),
              old.lovelaceBalance(),
              old.utxos(),
              newSlot,
              old.isSyncing(),
              old.addressesScanned(),
              old.utxosFound(),
              old.externalAddressCount(),
              old.internalAddressCount(),
              old.errorMessage(),
              old.activeAccount());
    };
  }
}
