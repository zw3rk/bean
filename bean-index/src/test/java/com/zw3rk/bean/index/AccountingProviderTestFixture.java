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
package com.zw3rk.bean.index;

import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.SlotClock;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Public-provider-only accounting fixture shared by bean-index boundary tests. */
public final class AccountingProviderTestFixture {

  public static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  public static final long GENESIS_CIRCULATION = 3_000L;
  public static final int MAX_ROLLBACK_DEPTH = 8;

  private static final String BYRON_GENESIS =
      """
      {
        "protocolConsts": { "protocolMagic": 2 },
        "nonAvvmBalances": {
          "FHnt4NL7yPXvDWHa8bVs73UEUdJd64VxWXSFNqetECtYfTd9TtJguJ14Lu3feth":
            "3000"
        },
        "avvmDistr": {}
      }
      """;

  private AccountingProviderTestFixture() {}

  public static LedgerAccountingProjection accounting() {
    return accounting(86_400L);
  }

  public static LedgerAccountingProjection accounting(long epochLength) {
    AccountingGenesisContext context = context(epochLength);
    LedgerAccountingProvider provider = context.fromGenesis();
    return new LedgerAccountingProjection(provider, slot -> slot / epochLength, MAX_ROLLBACK_DEPTH);
  }

  public static LedgerAccountingProjection restored(byte[] checkpoint, long epochLength) {
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.restore(context(epochLength).identity(), checkpoint);
    return new LedgerAccountingProjection(provider, slot -> slot / epochLength, MAX_ROLLBACK_DEPTH);
  }

  private static LedgerAccountingProvider.ChainIdentity identity(long epochLength) {
    return LedgerAccountingProvider.ChainIdentity.fromGenesis(
        "preview", 0, 2L, genesis(epochLength));
  }

  static AccountingGenesisContext context(long epochLength) {
    LedgerAccountingProvider.GenesisInputs genesis = genesis(epochLength);
    return new AccountingGenesisContext(
        genesis,
        identity(epochLength),
        configuration(epochLength),
        new EpochTime(
            new SlotClock(0L, 0L, 1_000L, 1_000L),
            epoch -> Math.multiplyExact(epoch, epochLength)));
  }

  private static LedgerAccountingProvider.Configuration configuration(long epochLength) {
    return new LedgerAccountingProvider.Configuration(
        MAX_SUPPLY, 20L, epochLength, MAX_ROLLBACK_DEPTH);
  }

  private static LedgerAccountingProvider.GenesisInputs genesis(long epochLength) {
    LedgerAccountingProvider.EpochSchedule schedule =
        new LedgerAccountingProvider.EpochSchedule(0L, 0L, epochLength, epochLength);
    String shelley = resource("/genesis/preview-shelley-genesis.json");
    String epochToken = "\"epochLength\": 86400";
    if (shelley.indexOf(epochToken) < 0
        || shelley.indexOf(epochToken) != shelley.lastIndexOf(epochToken)) {
      throw new IllegalStateException(
          "preview Shelley genesis must contain exactly one " + epochToken);
    }
    shelley = shelley.replace(epochToken, "\"epochLength\": " + epochLength);
    return new LedgerAccountingProvider.GenesisInputs(
        BYRON_GENESIS,
        shelley,
        resource("/genesis/preview-alonzo-genesis.json"),
        resource("/genesis/preview-conway-genesis.json"),
        schedule);
  }

  public static LedgerAccountingProjection accounting(WithdrawalTracker withdrawals) {
    return accounting().withWithdrawalTracker(withdrawals);
  }

  private static String resource(String name) {
    try (InputStream input = AccountingProviderTestFixture.class.getResourceAsStream(name)) {
      if (input == null) {
        throw new IllegalStateException("missing test resource " + name);
      }
      return new String(input.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new IllegalStateException("cannot read test resource " + name, failure);
    }
  }
}
