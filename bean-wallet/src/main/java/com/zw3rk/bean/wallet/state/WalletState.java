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
import java.util.Map;
import java.util.Set;

/**
 * Immutable wallet state. Every derivation account is kept synced continuously (see {@link
 * com.zw3rk.bean.wallet.engine.SyncEngine}); selecting an account in the sidebar only changes
 * {@link #activeAccount} — the display — and never triggers a fresh sync, so switching is instant.
 */
public record WalletState(
    List<WalletInfo> wallets,
    String activeWallet,
    Map<Integer, AccountSnapshot> accounts,
    int activeAccount,
    Scope scope,
    long tipSlot,
    boolean isSyncing,
    String errorMessage) {

  /** Derivation accounts (CIP-1852 {@code account'}) the wallet tracks per HD wallet. */
  public static final int ACCOUNTS_PER_WALLET = 3;

  /** What the right-hand side is showing: the whole portfolio, one wallet, or one account. */
  public enum Scope {
    GLOBAL,
    WALLET,
    ACCOUNT
  }

  /** Defensive canonical constructor — makes collections immutable. */
  public WalletState {
    wallets = List.copyOf(wallets);
    accounts = Map.copyOf(accounts);
  }

  public static WalletState initial() {
    return new WalletState(List.of(), null, Map.of(), 0, Scope.GLOBAL, 0L, false, null);
  }

  /** A single account's last-synced funds. */
  public record AccountSnapshot(
      long lovelaceBalance, Set<UtxoEntry> utxos, int externalCount, int internalCount) {
    public AccountSnapshot {
      utxos = Set.copyOf(utxos);
    }

    public static AccountSnapshot empty() {
      return new AccountSnapshot(0L, Set.of(), 0, 0);
    }
  }

  public record UtxoEntry(String txIdHex, int index, long lovelace, String address) {}

  public record WalletInfo(String name, HdWallet wallet) {}

  public HdWallet activeHdWallet() {
    if (activeWallet == null) {
      return null;
    }
    return wallets.stream()
        .filter(w -> w.name().equals(activeWallet))
        .map(WalletInfo::wallet)
        .findFirst()
        .orElse(null);
  }

  /** The selected account's snapshot — empty until its first sync lands. */
  public AccountSnapshot active() {
    return accounts.getOrDefault(activeAccount, AccountSnapshot.empty());
  }

  /** Snapshot for a specific account (empty if not yet synced). */
  public AccountSnapshot account(int index) {
    return accounts.getOrDefault(index, AccountSnapshot.empty());
  }

  // --- Compatibility accessors: views bind to the *active* account's funds. ---

  public long lovelaceBalance() {
    return active().lovelaceBalance();
  }

  public Set<UtxoEntry> utxos() {
    return active().utxos();
  }

  public int externalAddressCount() {
    return active().externalCount();
  }

  public int internalAddressCount() {
    return active().internalCount();
  }

  /** Total across every synced account — the global portfolio balance. */
  public long globalLovelaceBalance() {
    return accounts.values().stream().mapToLong(AccountSnapshot::lovelaceBalance).sum();
  }

  /** All UTxOs across every synced account (used by the global/wallet aggregate views). */
  public Set<UtxoEntry> aggregateUtxos() {
    java.util.LinkedHashSet<UtxoEntry> all = new java.util.LinkedHashSet<>();
    accounts.values().forEach(a -> all.addAll(a.utxos()));
    return all;
  }

  /** Balance for the current view scope: one account, or the aggregate (wallet/global). */
  public long displayedBalance() {
    return scope == Scope.ACCOUNT ? active().lovelaceBalance() : globalLovelaceBalance();
  }

  /** UTxOs for the current view scope: one account, or the aggregate (wallet/global). */
  public Set<UtxoEntry> displayedUtxos() {
    return scope == Scope.ACCOUNT ? active().utxos() : aggregateUtxos();
  }

  /** Total UTxOs across every synced account. */
  public int globalUtxoCount() {
    return accounts.values().stream().mapToInt(a -> a.utxos().size()).sum();
  }

  public String adaBalanceDisplay() {
    return formatAda(lovelaceBalance());
  }

  /** Format lovelace as a 6-dp ADA string, e.g. {@code 12,500.500000 ADA}. */
  public static String formatAda(long lovelace) {
    return String.format("%,.6f ADA", lovelace / 1_000_000.0);
  }
}
