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

import com.zw3rk.bean.wallet.state.WalletState.AccountSnapshot;
import com.zw3rk.bean.wallet.state.WalletState.WalletInfo;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class WalletReducer {

  private WalletReducer() {}

  public static WalletState reduce(WalletState old, WalletAction action) {
    return switch (action) {
      case WalletAction.AddWallet(String name, var wallet) -> {
        // Replacing a wallet with the same name is intentional (re-import). A (re)added wallet
        // starts with no synced accounts; the next sync pass fills them in.
        List<WalletInfo> ws = new ArrayList<>(old.wallets());
        ws.removeIf(w -> w.name().equals(name));
        ws.add(new WalletInfo(name, wallet));
        String active = old.activeWallet() != null ? old.activeWallet() : name;
        yield new WalletState(
            ws,
            active,
            Map.of(),
            old.activeAccount(),
            old.scope(),
            old.tipSlot(),
            old.isSyncing(),
            null);
      }
      case WalletAction.RemoveWallet(String name) -> {
        List<WalletInfo> ws = new ArrayList<>(old.wallets());
        ws.removeIf(w -> w.name().equals(name));
        String active =
            name.equals(old.activeWallet())
                ? (ws.isEmpty() ? null : ws.get(0).name())
                : old.activeWallet();
        yield new WalletState(
            ws,
            active,
            old.accounts(),
            old.activeAccount(),
            old.scope(),
            old.tipSlot(),
            old.isSyncing(),
            old.errorMessage());
      }
      case WalletAction.RenameWallet(String oldName, String newName) -> {
        if (newName == null || newName.isBlank() || oldName.equals(newName)) {
          yield old;
        }
        List<WalletInfo> ws = new ArrayList<>();
        for (WalletInfo w : old.wallets()) {
          ws.add(w.name().equals(oldName) ? new WalletInfo(newName, w.wallet()) : w);
        }
        String active = oldName.equals(old.activeWallet()) ? newName : old.activeWallet();
        yield new WalletState(
            ws,
            active,
            old.accounts(),
            old.activeAccount(),
            old.scope(),
            old.tipSlot(),
            old.isSyncing(),
            old.errorMessage());
      }
      case WalletAction.SwitchWallet(String name) -> {
        boolean exists = old.wallets().stream().anyMatch(w -> w.name().equals(name));
        if (!exists) {
          yield new WalletState(
              old.wallets(),
              old.activeWallet(),
              old.accounts(),
              old.activeAccount(),
              old.scope(),
              old.tipSlot(),
              old.isSyncing(),
              "Wallet not found: " + name);
        }
        if (name.equals(old.activeWallet())) {
          yield old; // already active — no reset (avoids clearing synced accounts)
        }
        // A different wallet has different keys: reset accounts and select its first account.
        yield new WalletState(
            old.wallets(), name, Map.of(), 0, old.scope(), old.tipSlot(), old.isSyncing(), null);
      }
      // View-scope changes are display-only — every account is kept synced, so switching is instant
      // (no re-sync, no clearing of funds).
      case WalletAction.SetScope(WalletState.Scope scope, int accountIndex) ->
          new WalletState(
              old.wallets(),
              old.activeWallet(),
              old.accounts(),
              scope == WalletState.Scope.ACCOUNT ? accountIndex : old.activeAccount(),
              scope,
              old.tipSlot(),
              old.isSyncing(),
              old.errorMessage());
      case WalletAction.SyncStarted() ->
          new WalletState(
              old.wallets(),
              old.activeWallet(),
              old.accounts(),
              old.activeAccount(),
              old.scope(),
              old.tipSlot(),
              true,
              null);
      case WalletAction.AccountSynced(int idx, long bal, var utxos, int ext, int internal) -> {
        Map<Integer, AccountSnapshot> next = new HashMap<>(old.accounts());
        next.put(idx, new AccountSnapshot(bal, utxos, ext, internal));
        yield new WalletState(
            old.wallets(),
            old.activeWallet(),
            next,
            old.activeAccount(),
            old.scope(),
            old.tipSlot(),
            old.isSyncing(),
            old.errorMessage());
      }
      case WalletAction.SyncFinished(long tip) ->
          new WalletState(
              old.wallets(),
              old.activeWallet(),
              old.accounts(),
              old.activeAccount(),
              old.scope(),
              tip,
              false,
              old.errorMessage());
      case WalletAction.SyncFailed(String err) ->
          new WalletState(
              old.wallets(),
              old.activeWallet(),
              old.accounts(),
              old.activeAccount(),
              old.scope(),
              old.tipSlot(),
              false,
              err);
    };
  }
}
