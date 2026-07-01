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

import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Reshapes a reward account / stake key into cardanoscan.io's shape ({@code /stakeKey/:x} + {@code
 * /api/v1/rewardAccount}). The delegated-to pool + registration are on-chain-derivable from {@link
 * LedgerProjection}; the <b>stake amount</b> and <b>rewards available</b> come from the
 * ledger-accounting projection (when wired). Withdrawal history needs the per-epoch reward history
 * pass and is null-stubbed (see {@link ScanStubs}).
 */
public final class ScanAccountApi {

  private static final HexFormat HEX = HexFormat.of();

  private final LedgerProjection ledger;
  private final LedgerAccountingProjection
      accounting; // nullable — stake/rewards stubbed when absent

  public ScanAccountApi(LedgerProjection ledger, LedgerAccountingProjection accounting) {
    this.ledger = ledger;
    this.accounting = accounting;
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
    ScanStubs.nul(o, "rewardsWithdrawn"); // withdrawal history needs the per-epoch reward history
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
