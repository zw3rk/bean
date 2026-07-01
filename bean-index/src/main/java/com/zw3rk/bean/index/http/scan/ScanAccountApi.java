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
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Reshapes a reward account / stake key into cardanoscan.io's shape ({@code /stakeKey/:x} + {@code
 * /api/v1/rewardAccount}). The delegated-to pool + registration are on-chain-derivable from {@link
 * LedgerProjection}; the <b>stake amount</b> and <b>rewards available</b> come from the
 * ledger-accounting projection (when wired); the <b>per-epoch reward history</b> comes from the
 * retained {@link LedgerAccountingHistory} ({@link #rewardHistory}). Withdrawal history (amounts
 * withdrawn) is not tracked and stays null-stubbed (see {@link ScanStubs}).
 */
public final class ScanAccountApi {

  private static final HexFormat HEX = HexFormat.of();

  private final LedgerProjection ledger;
  private final LedgerAccountingProjection
      accounting; // nullable — stake/rewards stubbed when absent
  private final LedgerAccountingHistory history; // nullable — reward history empty when absent

  public ScanAccountApi(LedgerProjection ledger, LedgerAccountingProjection accounting) {
    this(ledger, accounting, null);
  }

  public ScanAccountApi(
      LedgerProjection ledger,
      LedgerAccountingProjection accounting,
      LedgerAccountingHistory history) {
    this.ledger = ledger;
    this.accounting = accounting;
    this.history = history;
  }

  /**
   * {@code /stakeKey/:x} + {@code /api/v1/rewardAccount}: delegation, registration, stake, rewards.
   *
   * @param rewardAccount the 29-byte reward account (header ‖ 28-byte stake credential hash)
   */
  public String account(byte[] rewardAccount) {
    Credential cred = credentialOf(rewardAccount);
    Optional<byte[]> pool = ledger.delegationOf(cred);

    Json.Obj o =
        Json.obj()
            .str("rewardAddress", CardanoAddress.toBech32(rewardAccount))
            .str("stakeCredential", HEX.formatHex(cred.hash()))
            .bool("isScript", cred.isScript());
    pool.ifPresentOrElse(
        p -> o.str("delegatedPool", Bech32.encode("pool", p)), () -> o.nul("delegatedPool"));

    long rewards = accounting == null ? 0 : accounting.rewardBalanceOf(cred);
    long utxoStake = accounting == null ? 0 : accounting.utxoStakeOf(cred);
    boolean registered = pool.isPresent() || rewards > 0 || utxoStake > 0;
    o.bool("status", registered);

    if (accounting != null) {
      o.num("stake", utxoStake + rewards).num("rewardsAvailable", rewards);
    } else {
      ScanStubs.nul(o, "stake");
      ScanStubs.nul(o, "rewardsAvailable");
    }
    ScanStubs.nul(o, "rewardsWithdrawn"); // amounts withdrawn are not tracked (no withdrawal index)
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
   * {@link #account}). Amounts withdrawn are not tracked, so {@code rewardsWithdrawn} stays
   * stubbed.
   *
   * @param rewardAccount the 29-byte reward account (header ‖ 28-byte stake credential hash)
   */
  public String rewardHistory(byte[] rewardAccount) {
    Credential cred = credentialOf(rewardAccount);
    Json.Obj o =
        Json.obj()
            .str("rewardAddress", CardanoAddress.toBech32(rewardAccount))
            .str("stakeCredential", HEX.formatHex(cred.hash()))
            .bool("isScript", cred.isScript());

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
    o.num("rewardsAvailable", accounting == null ? 0 : accounting.rewardBalanceOf(cred));
    ScanStubs.nul(o, "rewardsWithdrawn"); // amounts withdrawn are not tracked (no withdrawal index)
    return o.build();
  }

  /**
   * The stake credential of a 29-byte reward account (header {@code 0xE_} key / {@code 0xF_}
   * script).
   */
  private static Credential credentialOf(byte[] rewardAccount) {
    if (rewardAccount.length < 29) {
      throw new IllegalArgumentException("not a 29-byte reward account");
    }
    byte[] hash = Arrays.copyOfRange(rewardAccount, 1, 29);
    return (rewardAccount[0] & 0xF0) == 0xF0
        ? Credential.scriptHash(hash)
        : Credential.keyHash(hash);
  }
}
