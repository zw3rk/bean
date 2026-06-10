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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.wallet.core.HdWallet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Reducer behaviour for the multi-account model that makes the sidebar account selector work. */
final class WalletReducerTest {

  private static final String MNEMONIC =
      "art forum devote street sure rather head chuckle guard poverty release quote oak craft"
          + " enemy";

  /** A non-empty, already-synced state on account 0 (the "before a switch" state). */
  private static WalletState funded() {
    return new WalletState(
        List.of(),
        null,
        5_000_000L,
        Set.of(new WalletState.UtxoEntry("aabb", 0, 5_000_000L, "addr")),
        100L,
        false,
        0,
        0,
        1,
        0,
        null,
        0);
  }

  @Test
  void initialStateIsOnAccountZero() {
    assertEquals(0, WalletState.initial().activeAccount());
  }

  @Test
  void selectAccountSwitchesIndexAndClearsThePreviousAccountsFunds() {
    WalletState s = WalletReducer.reduce(funded(), new WalletAction.SelectAccount(2));

    assertEquals(2, s.activeAccount(), "account index must follow the selection");
    assertEquals(0L, s.lovelaceBalance(), "previous account's balance must be cleared");
    assertTrue(s.utxos().isEmpty(), "previous account's UTxOs must be cleared");
    assertTrue(s.isSyncing(), "selecting an account should flag a pending sync");
    assertNull(s.errorMessage());
    assertEquals(100L, s.tipSlot(), "chain tip is account-independent and must be preserved");
  }

  @Test
  void syncCompletePreservesTheSelectedAccount() {
    WalletState onAccount2 = WalletReducer.reduce(funded(), new WalletAction.SelectAccount(2));

    WalletState done =
        WalletReducer.reduce(
            onAccount2, new WalletAction.SyncComplete(7_000_000L, Set.of(), 200L, 3, 1));

    assertEquals(2, done.activeAccount(), "a completed sync must not reset the selected account");
    assertEquals(7_000_000L, done.lovelaceBalance());
    assertEquals(200L, done.tipSlot());
    assertFalse(done.isSyncing());
  }

  @Test
  void switchingWalletResetsToItsFirstAccount() {
    HdWallet wallet = HdWallet.fromMnemonic(MNEMONIC);
    WalletState added =
        WalletReducer.reduce(WalletState.initial(), new WalletAction.AddWallet("W", wallet));
    WalletState onAccount2 = WalletReducer.reduce(added, new WalletAction.SelectAccount(2));
    assertEquals(2, onAccount2.activeAccount());

    WalletState switched = WalletReducer.reduce(onAccount2, new WalletAction.SwitchWallet("W"));

    assertEquals("W", switched.activeWallet());
    assertEquals(0, switched.activeAccount(), "switching wallet starts at its first account");
  }
}
