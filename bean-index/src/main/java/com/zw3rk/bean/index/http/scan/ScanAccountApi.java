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
package com.zw3rk.bean.index.http.scan;

import com.zw3rk.bean.index.LedgerAccountingHistory;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.WithdrawalTracker;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.AccountView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CredentialRef;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Reshapes a reward account / stake key into cardanoscan.io's shape ({@code /stakeKey/:x} + {@code
 * /api/v1/rewardAccount}). The delegated-to pool is on-chain-derivable from {@link
 * LedgerProjection}. The <b>registration status</b>, <b>stake amount</b> and <b>rewards
 * available</b> come from the ledger-accounting projection (when wired): {@code status} is {@code
 * registered}/{@code deregistered} from the projection's registered-stake set (cardano-ledger
 * {@code registered ⇔ cred ∈ dom(rewards)} in the {@code DState} UMap — the projection folds the
 * {@code reg_cert}/{@code unreg_cert} certs), null when no accounting is wired. The <b>per-epoch
 * reward history</b> comes from the retained {@link LedgerAccountingHistory} ({@link
 * #rewardHistory}). The cumulative amount <b>withdrawn</b> ({@code rewardsWithdrawn}) comes from
 * the {@link WithdrawalTracker} (when wired); absent it stays null-stubbed (see {@link ScanStubs}).
 */
public final class ScanAccountApi {

  private static final HexFormat HEX = HexFormat.of();

  private final LedgerProjection ledger;
  private final LedgerAccountingProjection
      accounting; // nullable — stake/rewards stubbed when absent
  private final LedgerAccountingHistory history; // nullable — reward history empty when absent
  private final WithdrawalTracker withdrawals; // nullable — rewardsWithdrawn stubbed when absent

  public ScanAccountApi(LedgerProjection ledger, LedgerAccountingProjection accounting) {
    this(ledger, accounting, null);
  }

  public ScanAccountApi(
      LedgerProjection ledger,
      LedgerAccountingProjection accounting,
      LedgerAccountingHistory history) {
    this(ledger, accounting, history, null);
  }

  /**
   * With the {@link WithdrawalTracker} backing {@code rewardsWithdrawn} (the cumulative lovelace
   * the account has withdrawn). Nullable — absent, {@code rewardsWithdrawn} stays null-stubbed.
   */
  public ScanAccountApi(
      LedgerProjection ledger,
      LedgerAccountingProjection accounting,
      LedgerAccountingHistory history,
      WithdrawalTracker withdrawals) {
    this.ledger = ledger;
    this.accounting = accounting;
    this.history = history;
    this.withdrawals = withdrawals;
  }

  /**
   * {@code /stakeKey/:x} + {@code /api/v1/rewardAccount}: delegation, stake, rewards, and the
   * registration {@code status} (from the accounting projection's registered-stake set; null when
   * no accounting is wired).
   *
   * @param rewardAccount the 29-byte reward account (header ‖ 28-byte stake credential hash)
   */
  public String account(byte[] rewardAccount) {
    CredentialRef cred = credentialOf(rewardAccount);
    Optional<byte[]> pool = ledger.delegationOf(cred);
    AccountView account = accounting == null ? null : accounting.account(cred);

    Json.Obj o =
        Json.obj()
            .str("rewardAddress", CardanoAddress.toBech32(rewardAccount))
            .str("stakeCredential", HEX.formatHex(cred.hash()))
            .bool("isScript", cred.script());
    pool.ifPresentOrElse(
        p -> o.str("delegatedPool", Bech32.encode("pool", p)), () -> o.nul("delegatedPool"));

    long rewards = account == null ? 0 : account.rewards();
    long utxoStake = account == null ? 0 : account.utxoStake();
    // status = whether the stake credential is *registered*. The accounting projection's
    // LedgerState
    // folds the reg_cert/unreg_cert certs (cardano-ledger: registered ⇔ cred ∈ dom(rewards) in the
    // DState UMap — the registration set is independent of delegation / rewards / UTxO), so it is
    // the authoritative source. Served registered/deregistered when accounting is wired; null when
    // absent (LedgerProjection alone cannot answer it). A snapshot-bootstrapped index may
    // under-report a pre-snapshot registration that never delegated (only delegating credentials
    // are seeded into the registered-stake set); a from-genesis fold tracks every cert exactly.
    if (account != null) {
      o.str("status", account.registered() ? "registered" : "deregistered");
    } else {
      ScanStubs.REWARD_ACCOUNT.stub(o, "status");
    }

    if (accounting != null) {
      o.num("stake", utxoStake + rewards).num("rewardsAvailable", rewards);
    } else {
      ScanStubs.REWARD_ACCOUNT.stub(o, "stake");
      ScanStubs.REWARD_ACCOUNT.stub(o, "rewardsAvailable");
    }
    emitRewardsWithdrawn(o, cred);
    // The stake / rewardsAvailable above are as-of the accounting tip; flag a frozen (stale) tip.
    ScanJson.accountingStaleness(o, accounting);
    return o.build();
  }

  /**
   * {@code /api/v1/rewardAccount/history} + {@code /stakeKey/:x/rewards}: the account's per-epoch
   * reward history over the retained epochs — for each settled epoch where it earned a reward, the
   * amount credited crossing that epoch's boundary and the running total <em>within the retained
   * window</em>. Empty (a stable {@code []}) when no history store is wired.
   *
   * <p>{@code cumulativeReward} is the sum over the retained window only — not the account's
   * lifetime balance (retention is bounded); the live balance is {@code rewardsAvailable} (and
   * {@link #account}). The cumulative amount withdrawn ({@code rewardsWithdrawn}) is served from
   * the {@link WithdrawalTracker} when wired, else stubbed (see {@link #emitRewardsWithdrawn}).
   *
   * @param rewardAccount the 29-byte reward account (header ‖ 28-byte stake credential hash)
   */
  public String rewardHistory(byte[] rewardAccount) {
    CredentialRef cred = credentialOf(rewardAccount);
    AccountView account = accounting == null ? null : accounting.account(cred);
    Json.Obj o =
        Json.obj()
            .str("rewardAddress", CardanoAddress.toBech32(rewardAccount))
            .str("stakeCredential", HEX.formatHex(cred.hash()))
            .bool("isScript", cred.script());

    Json.Arr items = Json.arr();
    long cumulative = 0;
    if (history != null) {
      List<LedgerAccountingHistory.EpochReward> rewards = history.rewardHistoryOf(cred);
      for (LedgerAccountingHistory.EpochReward er : rewards) {
        if (er.reward() == 0) {
          continue; // list only epochs where a reward was received (cardanoscan-style)
        }
        cumulative += er.reward();
        items.raw(
            Json.obj()
                .num("epoch", er.epoch())
                .num("reward", er.reward())
                .num("cumulativeReward", cumulative)
                .build());
      }
    }
    o.raw("history", items.build());
    o.num("rewardsAvailable", account == null ? 0 : account.rewards());
    emitRewardsWithdrawn(o, cred);
    // rewardsAvailable + the retained history are as-of the accounting tip; flag a frozen tip.
    ScanJson.accountingStaleness(o, accounting);
    return o.build();
  }

  /**
   * Emit {@code rewardsWithdrawn} — the cumulative lovelace {@code cred} has withdrawn, from the
   * {@link WithdrawalTracker} when wired (0 for an account that never withdrew), else the honest
   * null stub (see {@link ScanStubs}). The tracker folds the post-bootstrap tail, so on a
   * snapshot-bootstrapped index this counts only post-snapshot withdrawals; a from-genesis fold
   * counts them all.
   */
  private void emitRewardsWithdrawn(Json.Obj o, CredentialRef cred) {
    if (withdrawals == null) {
      ScanStubs.REWARD_ACCOUNT.stub(o, "rewardsWithdrawn"); // no withdrawal tracker on this index
    } else {
      o.num("rewardsWithdrawn", withdrawals.withdrawnBy(cred));
    }
  }

  /**
   * The stake credential of a 29-byte reward account (header {@code 0xE_} key / {@code 0xF_}
   * script).
   */
  private static CredentialRef credentialOf(byte[] rewardAccount) {
    if (rewardAccount.length < 29) {
      throw new IllegalArgumentException("not a 29-byte reward account");
    }
    byte[] hash = Arrays.copyOfRange(rewardAccount, 1, 29);
    return new CredentialRef((rewardAccount[0] & 0xF0) == 0xF0, hash);
  }
}
