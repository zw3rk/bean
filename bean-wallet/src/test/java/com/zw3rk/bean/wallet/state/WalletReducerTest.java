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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.wallet.core.HdWallet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Reducer behaviour for the multi-account model: every account is synced independently and kept in
 * its own snapshot, and selecting an account only changes the view (it never clears funds).
 */
final class WalletReducerTest {

  private static final String MNEMONIC =
      "art forum devote street sure rather head chuckle guard poverty release quote oak craft"
          + " enemy";

  /** A state with one wallet and accounts 0 and 1 synced to known balances. */
  private static WalletState twoAccountsSynced() {
    WalletState s =
        WalletReducer.reduce(
            WalletState.initial(),
            new WalletAction.AddWallet("Main", HdWallet.fromMnemonic(MNEMONIC)));
    s =
        WalletReducer.reduce(
            s,
            new WalletAction.AccountSynced(
                0,
                5_000_000L,
                Set.of(new WalletState.UtxoEntry("aa", 0, 5_000_000L, "addr0")),
                1,
                0));
    s = WalletReducer.reduce(s, new WalletAction.AccountSynced(1, 3_000_000L, Set.of(), 0, 0));
    return s;
  }

  @Test
  void initialStateIsOnAccountZeroWithNoFunds() {
    WalletState s = WalletState.initial();
    assertEquals(0, s.activeAccount());
    assertEquals(0L, s.globalLovelaceBalance());
    assertTrue(s.utxos().isEmpty());
  }

  @Test
  void accountSyncedUpdatesOnlyThatAccountAndGlobalIsTheSum() {
    WalletState s = twoAccountsSynced();
    assertEquals(5_000_000L, s.account(0).lovelaceBalance());
    assertEquals(3_000_000L, s.account(1).lovelaceBalance());
    assertEquals(8_000_000L, s.globalLovelaceBalance(), "global is the sum of all accounts");
    assertEquals(1, s.globalUtxoCount());
  }

  @Test
  void accountScopeShowsThatAccountWalletAndGlobalShowTheAggregate() {
    WalletState base = twoAccountsSynced();

    // ACCOUNT scope: the displayed funds are that account's.
    WalletState acct1 =
        WalletReducer.reduce(base, new WalletAction.SetScope(WalletState.Scope.ACCOUNT, 1));
    assertEquals(1, acct1.activeAccount());
    assertEquals(3_000_000L, acct1.displayedBalance(), "account scope shows account 1");
    // Funds of the other account are untouched — switching back is instant.
    assertEquals(5_000_000L, acct1.account(0).lovelaceBalance());

    // WALLET and GLOBAL scopes both show the aggregate across accounts.
    WalletState wallet =
        WalletReducer.reduce(base, new WalletAction.SetScope(WalletState.Scope.WALLET, 0));
    assertEquals(8_000_000L, wallet.displayedBalance(), "wallet scope aggregates its accounts");
    WalletState global =
        WalletReducer.reduce(base, new WalletAction.SetScope(WalletState.Scope.GLOBAL, 0));
    assertEquals(8_000_000L, global.displayedBalance(), "global scope aggregates everything");
    assertEquals(1, global.displayedUtxos().size());
  }

  @Test
  void switchingToADifferentWalletResetsItsAccounts() {
    WalletState base = twoAccountsSynced();
    WalletState withSecond =
        WalletReducer.reduce(
            base, new WalletAction.AddWallet("Cold", HdWallet.fromMnemonic(MNEMONIC)));

    WalletState switched = WalletReducer.reduce(withSecond, new WalletAction.SwitchWallet("Cold"));

    assertEquals("Cold", switched.activeWallet());
    assertEquals(0, switched.activeAccount(), "switching wallet starts at its first account");
    assertTrue(switched.accounts().isEmpty(), "the new wallet's accounts are re-synced fresh");
  }

  @Test
  void switchingToTheAlreadyActiveWalletKeepsItsAccounts() {
    WalletState base = twoAccountsSynced(); // "Main" is active with accounts synced
    WalletState same = WalletReducer.reduce(base, new WalletAction.SwitchWallet("Main"));
    assertEquals(
        8_000_000L, same.globalLovelaceBalance(), "no reset when re-selecting active wallet");
  }

  @Test
  void syncStartedThenFinishedTogglesTheSyncFlagAndRecordsTheTip() {
    WalletState started = WalletReducer.reduce(twoAccountsSynced(), new WalletAction.SyncStarted());
    assertTrue(started.isSyncing());

    WalletState finished = WalletReducer.reduce(started, new WalletAction.SyncFinished(200L));
    assertFalse(finished.isSyncing());
    assertEquals(200L, finished.tipSlot());
    // Funds survive a sync cycle.
    assertEquals(8_000_000L, finished.globalLovelaceBalance());
  }
}
