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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.HardForkPParams;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * A21: an execution-unit limit of the Alonzo genesis is a 64-bit unsigned word. A limit at or above
 * {@code 2^63} ({@code 10000000000000000000}, say) did not seed: the genesis JSON reader took a
 * whole number without a point or an exponent as a signed 64-bit integer and failed with {@code
 * JSON parse error ...: bad number}; spelled with an exponent it was refused as beyond a signed
 * word; and the pre-Conway checkpoint refused such a limit as negative when read back.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: the Alonzo genesis reads {@code maxTxExUnits} and
 * {@code maxBlockExUnits} as {@code ExUnits} ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Genesis.hs:222-228}), whose JSON reader takes each of
 * {@code exUnitsMem} and {@code exUnitsSteps} as a {@code Natural} and fails outside {@code
 * [minBound @Word64, maxBound @Word64]} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:120-130}); aeson's {@code Natural}
 * reader refuses a fraction and a negative number ({@code parseIntegral}, {@code parseNatural},
 * aeson 2.2.3.0 {@code Data/Aeson/Types/FromJSON.hs}). The limits are compared point-wise as {@code
 * Natural}s ({@code pointWiseExUnits}, {@code ExUnits.hs:152-153}; {@code
 * Alonzo/Rules/Utxo.hs:472-479}; {@code Alonzo/Rules/Bbody.hs:167-169}). {@code
 * cardano-ledger-conway-1.22.1.0} reads and compares them the same way ({@code Genesis.hs:221-227};
 * {@code ExUnits.hs:115-125, :146-147}; {@code Utxo.hs:475-481}; {@code Bbody.hs:246-248}). bean
 * carries each limit as the bit pattern of that word in a {@code long} (owner ruling 2026-10-14,
 * "carry unsigned 64-bit"), and every reader of it reads it unsigned.
 */
final class Regression_a21_genesis_execution_units_are_unsigned_64_bit_words {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  private static final String TX_UNITS =
      "\"maxTxExUnits\": { \"exUnitsMem\": 10000000, \"exUnitsSteps\": 10000000000 },";
  private static final String BLOCK_UNITS =
      "\"maxBlockExUnits\": { \"exUnitsMem\": 50000000, \"exUnitsSteps\": 40000000000 },";

  private static final HexFormat HEX = HexFormat.of();

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * Four limits past a signed word, one plain, one at {@code 2^64 - 1}, one at {@code 2^63} and one
   * spelled with an exponent, parse as those words, enter the Alonzo protocol array as those
   * unsigned integers, and seed a provider whose checkpoint (the pre-Conway state with these limits
   * in it) restores to the same bytes.
   */
  @Test
  void aLimitPastASignedWordSeedsAsItsWord() {
    LedgerAccountingProvider.GenesisInputs inputs =
        inputsWith(
            "10000000000000000000",
            "18446744073709551615",
            "9223372036854775808",
            "1.8446744073709551615e19");

    HardForkPParams.AlonzoGenesisParams params =
        LedgerAccountingGenesisSeed.alonzoGenesisParams(inputs.alonzoJson());
    assertEquals("10000000000000000000", Long.toUnsignedString(params.maxTxExUnitsMem()));
    assertEquals("18446744073709551615", Long.toUnsignedString(params.maxTxExUnitsSteps()));
    assertEquals("9223372036854775808", Long.toUnsignedString(params.maxBlockExUnitsMem()));
    assertEquals("18446744073709551615", Long.toUnsignedString(params.maxBlockExUnitsSteps()));

    byte[] alonzo =
        HardForkPParams.maryToAlonzo(
            LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson()), params);
    // [uint 10^19, uint 2^64-1] and [uint 2^63, uint 2^64-1], each a CBOR uint64 (head 0x1b).
    assertEquals("821b8ac7230489e800001bffffffffffffffff", HEX.formatHex(slot(alonzo, 20)));
    assertEquals("821b80000000000000001bffffffffffffffff", HEX.formatHex(slot(alonzo, 21)));

    LedgerAccountingGenesisSeed.Seeded seed = seed(inputs);
    byte[] encoded = LedgerAccountingGenesisSeed.encode(seed);
    assertArrayEquals(
        encoded, LedgerAccountingGenesisSeed.encode(LedgerAccountingGenesisSeed.decode(encoded)));

    LedgerAccountingProvider.ChainIdentity identity = identity(inputs);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(
            identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs);
    byte[] checkpoint = provider.checkpoint();
    assertArrayEquals(
        checkpoint, LedgerAccountingProvider.restore(identity, checkpoint).checkpoint());
  }

  /**
   * A limit the ledger does not read as a {@code Natural} within a word is refused with the name of
   * its field: a negative number (read as a signed integer and carried before), {@code 2^64} (a
   * JSON syntax error before), a fraction, and an exponent past the word.
   */
  @Test
  void aLimitThatIsNotAWordIsRefusedByName() {
    String[] notAWord = {"-1", "18446744073709551616", "1.5", "2e19", "-9223372036854775808"};
    for (int position = 0; position < 4; position++) {
      for (String value : notAWord) {
        String[] units = {"10000000", "10000000000", "50000000", "40000000000"};
        units[position] = value;
        LedgerAccountingProvider.GenesisInputs inputs = inputsWith(units);
        String field = position % 2 == 0 ? "'exUnitsMem'" : "'exUnitsSteps'";
        String what = "limit " + position + " = " + value;
        IllegalArgumentException parse =
            assertThrows(
                IllegalArgumentException.class,
                () -> LedgerAccountingGenesisSeed.alonzoGenesisParams(inputs.alonzoJson()),
                what);
        assertTrue(parse.getMessage().contains(field), what + ": " + parse.getMessage());
        assertThrows(
            IllegalArgumentException.class,
            () ->
                LedgerAccountingProvider.fromGenesis(
                    identity(inputs),
                    LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
                    inputs),
            what + " must not seed");
      }
    }
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * The fixture's limits (mainnet's Alonzo values) read as before in any whole spelling, and the
   * seed is byte for byte the seed of the plain spelling; a whole number past a signed word in a
   * field that is not an execution unit is still refused, as it was.
   */
  @Test
  void limitsWithinASignedWordReadAsBefore() {
    LedgerAccountingProvider.GenesisInputs plain =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    byte[] plainSeed = LedgerAccountingGenesisSeed.encode(seed(plain));
    HardForkPParams.AlonzoGenesisParams plainParams =
        LedgerAccountingGenesisSeed.alonzoGenesisParams(plain.alonzoJson());
    assertEquals(10_000_000L, plainParams.maxTxExUnitsMem());
    assertEquals(10_000_000_000L, plainParams.maxTxExUnitsSteps());
    assertEquals(50_000_000L, plainParams.maxBlockExUnitsMem());
    assertEquals(40_000_000_000L, plainParams.maxBlockExUnitsSteps());

    LedgerAccountingProvider.GenesisInputs respelled =
        inputsWith("1e7", "10000000000.0", "5.0E7", "4e10");
    HardForkPParams.AlonzoGenesisParams params =
        LedgerAccountingGenesisSeed.alonzoGenesisParams(respelled.alonzoJson());
    assertEquals(plainParams.maxTxExUnitsMem(), params.maxTxExUnitsMem());
    assertEquals(plainParams.maxTxExUnitsSteps(), params.maxTxExUnitsSteps());
    assertEquals(plainParams.maxBlockExUnitsMem(), params.maxBlockExUnitsMem());
    assertEquals(plainParams.maxBlockExUnitsSteps(), params.maxBlockExUnitsSteps());
    assertArrayEquals(plainSeed, LedgerAccountingGenesisSeed.encode(seed(respelled)));

    LedgerAccountingProvider.GenesisInputs zero = inputsWith("0", "0", "0", "0");
    assertEquals(
        0L, LedgerAccountingGenesisSeed.alonzoGenesisParams(zero.alonzoJson()).maxTxExUnitsMem());

    String supply = "\"maxLovelaceSupply\": 45000000000000000,";
    assertTrue(plain.shelleyJson().contains(supply), "the fixture spells " + supply);
    String bigSupply =
        plain.shelleyJson().replace(supply, "\"maxLovelaceSupply\": 10000000000000000000,");
    assertThrows(
        IllegalArgumentException.class, () -> LedgerAccountingGenesisSeed.parseShelley(bigSupply));
  }

  private static LedgerAccountingGenesisSeed.Seeded seed(
      LedgerAccountingProvider.GenesisInputs inputs) {
    return LedgerAccountingGenesisSeed.seed(
        "BYRON",
        inputs.byronJson(),
        inputs.shelleyJson(),
        inputs.alonzoJson(),
        inputs.conwayJson(),
        LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
        new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 86_400L, 86_400L));
  }

  private static LedgerAccountingProvider.ChainIdentity identity(
      LedgerAccountingProvider.GenesisInputs inputs) {
    return LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
  }

  /** The exact bytes of top-level item {@code index} of a positional protocol array. */
  private static byte[] slot(byte[] array, int index) {
    CborReader reader = new CborReader(MemorySegment.ofArray(array));
    reader.readArrayHeader();
    for (int i = 0; i < index; i++) {
      reader.skipValue();
    }
    long start = reader.position();
    reader.skipValue();
    return reader.copyBytes(start, reader.position());
  }

  /** The fixture genesis with the four limits respelled: tx mem, tx steps, block mem, steps. */
  private static LedgerAccountingProvider.GenesisInputs inputsWith(String... units) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    assertTrue(base.alonzoJson().contains(TX_UNITS), "the fixture spells " + TX_UNITS);
    assertTrue(base.alonzoJson().contains(BLOCK_UNITS), "the fixture spells " + BLOCK_UNITS);
    String alonzo =
        base.alonzoJson()
            .replace(
                TX_UNITS,
                "\"maxTxExUnits\": { \"exUnitsMem\": "
                    + units[0]
                    + ", \"exUnitsSteps\": "
                    + units[1]
                    + " },")
            .replace(
                BLOCK_UNITS,
                "\"maxBlockExUnits\": { \"exUnitsMem\": "
                    + units[2]
                    + ", \"exUnitsSteps\": "
                    + units[3]
                    + " },");
    return new LedgerAccountingProvider.GenesisInputs(
        base.byronJson(), base.shelleyJson(), alonzo, base.conwayJson(), SCHEDULE);
  }
}
