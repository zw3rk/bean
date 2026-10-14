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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * V2: a Byron genesis balance spelled as a JSON number with a decimal point or an exponent is read
 * as the whole number it names, or refused. The seed kept {@code BigDecimal.longValue()} of it:
 * {@code 1e20} kept its low 64 bits, {@code 7766279631452241920}, which is positive, so it became a
 * spendable genesis output and the reserves were seeded from that total; {@code 1.9} became {@code
 * 1}.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, identical at {@code
 * cardano-ledger-conway-1.22.1.0}: a balance of {@code avvmDistr} or {@code nonAvvmBalances} is a
 * {@code Lovelace} ({@code eras/byron/ledger/impl/src/Cardano/Chain/Genesis/AvvmBalances.hs:33-42};
 * {@code Genesis/NonAvvmBalances.hs:45-62}), read from canonical JSON as a {@code Word64} ({@code
 * Common/Lovelace.hs:117-118}), whose reader takes a JSON string through {@code readEither}
 * (cardano-prelude {@code Cardano/Prelude/Json/Canonical.hs:114-115}); the Byron genesis is parsed
 * with {@code parseCanonicalJSON} ({@code Genesis/Data.hs:175}), whose numbers are integers without
 * a fraction or an exponent (canonical-json 0.6.0.1 {@code Text/JSON/Canonical/Parse.hs:203-229}).
 * Neither a fraction nor a wrapped residue is ever a balance there.
 */
final class Regression_v2_byron_genesis_balance_is_not_wrapped {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  /** The fixture's AVVM entry: 500 lovelace at this transaction id. */
  private static final InputRef AVVM =
      new InputRef(
          HexFormat.of()
              .parseHex("8ee33c9906974706223d7d500d63bbee2369d7150f972757a9fdded2f706b938"),
          0L);

  private static final String AVVM_KEY = "\"-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk=\": ";

  // ---- fails before the fix ------------------------------------------------------------------

  /** {@code 1e20} was funded as {@code 7766279631452241920}; {@code 1.9} as {@code 1}. */
  @Test
  void aBalanceThatIsNotAWholeSignedWordIsRefused() {
    for (String balance : new String[] {"1e20", "1.9", "1.8446744073709551617E19", "500.5"}) {
      LedgerAccountingProvider.GenesisInputs inputs = avvmBalance(balance);
      IllegalArgumentException parse =
          assertThrows(
              IllegalArgumentException.class,
              () -> LedgerAccountingGenesisSeed.parseByronGenesisUtxo(inputs.byronJson()),
              "avvmDistr balance " + balance);
      assertTrue(parse.getMessage().contains("byron-genesis"), parse.getMessage());
      assertThrows(
          IllegalArgumentException.class,
          () -> LedgerAccountingGenesisSeed.parseByronTotalLovelace(inputs.byronJson()),
          "avvmDistr balance " + balance + " in the Byron total");
      assertThrows(
          IllegalArgumentException.class,
          () ->
              LedgerAccountingProvider.fromGenesis(
                  LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs),
                  LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
                  inputs),
          "avvmDistr balance " + balance + " must not seed an accounting fold");
    }
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String nonAvvm = base.byronJson().replace("\"30000000000000000\"", "3.00000000000000001e16");
    assertNotEquals(base.byronJson(), nonAvvm);
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingGenesisSeed.parseByronGenesisUtxo(nonAvvm),
        "a fractional non-AVVM balance");
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * The quoted balance the real genesis files use, and a whole number in any spelling, fund the
   * same output and seed the same checkpoint as the fixture.
   */
  @Test
  void aWholeBalanceInAnySpellingFundsThatAmount() {
    LedgerAccountingProvider.GenesisInputs fixture =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    byte[] fixtureSeed = seedBytes(fixture);
    for (String balance : new String[] {"\"500\"", "500", "5e2", "500.0", "5.00E+2"}) {
      LedgerAccountingProvider.GenesisInputs inputs = avvmBalance(balance);
      assertEquals(
          500L,
          LedgerAccountingGenesisSeed.parseByronGenesisUtxo(inputs.byronJson()).get(AVVM),
          "avvmDistr balance " + balance);
      assertEquals(
          30_000_000_000_000_500L,
          LedgerAccountingGenesisSeed.parseByronTotalLovelace(inputs.byronJson()),
          "avvmDistr balance " + balance + " in the Byron total");
      assertArrayEquals(fixtureSeed, seedBytes(inputs), "avvmDistr balance " + balance);
    }
  }

  private static byte[] seedBytes(LedgerAccountingProvider.GenesisInputs inputs) {
    return LedgerAccountingGenesisSeed.encode(
        LedgerAccountingGenesisSeed.seed(
            "BYRON",
            inputs.byronJson(),
            inputs.shelleyJson(),
            inputs.alonzoJson(),
            inputs.conwayJson(),
            LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
            new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 86_400L, 86_400L)));
  }

  /** The fixture genesis with its 500-lovelace AVVM balance respelled. */
  private static LedgerAccountingProvider.GenesisInputs avvmBalance(String balance) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String fixture = AVVM_KEY + "\"500\"";
    assertTrue(base.byronJson().contains(fixture), "the fixture spells " + fixture);
    String byron = base.byronJson().replace(fixture, AVVM_KEY + balance);
    return new LedgerAccountingProvider.GenesisInputs(
        byron, base.shelleyJson(), base.alonzoJson(), base.conwayJson(), SCHEDULE);
  }
}
