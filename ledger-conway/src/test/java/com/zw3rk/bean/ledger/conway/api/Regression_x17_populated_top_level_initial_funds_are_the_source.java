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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * X17 (first edge): a Shelley genesis whose top-level {@code initialFunds} block is populated seeds
 * those funds, whatever {@code extraConfig.initialFunds} holds. The seed refused such a genesis
 * when the injection named data or a file.
 *
 * <p>The two revisions differ here. cardano-ledger {@code a8202cd7f3} throws {@code
 * InjectionConflictingSources} when the top-level block is populated and the injection names data
 * or a file ({@code resolveInjectionSource}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Transition.hs:496-516}, called at {@code :655}).
 * cardano-ledger-conway-1.22.1.0, which the relays run, has no {@code extraConfig} in its genesis
 * reader ({@code Shelley/Genesis.hs:391-409}) and registers the top-level block ({@code
 * Transition.hs:275-279, :482-523}). The owner ruled (2026-10-13) that bean accepts what either
 * revision accepts, so the seed takes what the release registers.
 */
final class Regression_x17_populated_top_level_initial_funds_are_the_source {

  private static final HexFormat HEX = HexFormat.of();

  private static final LedgerAccountingProvider.EpochSchedule NO_BYRON_PREFIX =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  private static final byte[] TOP_LEVEL = enterprise(0xa1);
  private static final byte[] INJECTED = enterprise(0xb2);

  // ---- fails before the fix ------------------------------------------------------------------

  /** Data or a file under {@code extraConfig.initialFunds}: the top-level fund is the source. */
  @Test
  void aPopulatedTopLevelBlockIsTheSource() {
    for (String injection :
        new String[] {
          "{\"data\": {\"" + HEX.formatHex(INJECTED) + "\": 2000}}",
          "{\"file\": [\"funds.json\"], \"hash\": \"" + "00".repeat(32) + "\"}",
        }) {
      String shelley =
          shelleyWith(
              "\"initialFunds\": {\""
                  + HEX.formatHex(TOP_LEVEL)
                  + "\": 1000}, \"extraConfig\": {\"initialFunds\": "
                  + injection
                  + "}");
      assertEquals(
          Map.of(new InputRef(Blake2b.hash256(TOP_LEVEL), 0L), 1000L),
          LedgerAccountingGenesisSeed.parseShelleyInitialFunds(shelley),
          injection);
      LedgerAccountingProvider.GenesisInputs inputs = inputs(shelley);
      LedgerAccountingProvider provider =
          LedgerAccountingProvider.fromGenesis(
              LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs),
              LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
              inputs);
      assertEquals(
          45_000_000_000_000_000L - 30_000_000_000_000_500L - 1000L,
          provider.state().pots().orElseThrow().reserves(),
          "the top-level fund leaves the reserves: " + injection);
    }
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * Over an empty top-level block the injection reads as before: data is the source, and a file,
   * which a seed built from the genesis text cannot read, is refused.
   */
  @Test
  void overAnEmptyTopLevelBlockTheInjectionReadsAsBefore() {
    String data =
        shelleyWith(
            "\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": {\"data\": {\""
                + HEX.formatHex(INJECTED)
                + "\": 2000}}}");
    assertEquals(
        Map.of(new InputRef(Blake2b.hash256(INJECTED), 0L), 2000L),
        LedgerAccountingGenesisSeed.parseShelleyInitialFunds(data));
    String file =
        shelleyWith(
            "\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": {\"file\":"
                + " [\"funds.json\"], \"hash\": \""
                + "00".repeat(32)
                + "\"}}");
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingGenesisSeed.parseShelleyInitialFunds(file));
    String topLevelOnly =
        shelleyWith("\"initialFunds\": {\"" + HEX.formatHex(TOP_LEVEL) + "\": 1000}");
    assertEquals(
        Map.of(new InputRef(Blake2b.hash256(TOP_LEVEL), 0L), 1000L),
        LedgerAccountingGenesisSeed.parseShelleyInitialFunds(topLevelOnly));
  }

  private static byte[] enterprise(int fill) {
    byte[] address = new byte[29];
    Arrays.fill(address, (byte) fill);
    address[0] = 0x60;
    return address;
  }

  private static String shelleyWith(String insertion) {
    String fixture =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(NO_BYRON_PREFIX).shelleyJson();
    String shelley =
        fixture.replace("\"updateQuorum\": 5,", "\"updateQuorum\": 5, " + insertion + ",");
    assertNotEquals(fixture, shelley, "the insertion was made");
    return shelley;
  }

  private static LedgerAccountingProvider.GenesisInputs inputs(String shelley) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(NO_BYRON_PREFIX);
    return new LedgerAccountingProvider.GenesisInputs(
        base.byronJson(), shelley, base.alonzoJson(), base.conwayJson(), NO_BYRON_PREFIX);
  }
}
