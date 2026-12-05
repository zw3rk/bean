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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * E4: the initial funds of a Shelley genesis are outputs of the genesis UTxO and are not part of
 * the reserves. The accounting seed read neither layout of them, so the funds stayed in the
 * reserves and the first transaction that spent one created its value a second time.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Transition.hs:645-696} ({@code
 * registerInitialFunds}): every fund becomes the output of {@code initialFundsPseudoTxIn addr},
 * which is {@code TxIn (hash of serialiseAddr addr) minBound} ({@code Shelley/Genesis.hs:660-671}),
 * and the reserves lose the sum of the funds ({@code Transition.hs:685}). The funds are the
 * top-level {@code initialFunds} block or, when that block is empty, {@code
 * extraConfig.initialFunds} ({@code resolveInjectionSource}, {@code Transition.hs:496-516}, called
 * at {@code :655}; the block is read at {@code Genesis.hs:215, :258, :327, :513, :796-846}); both
 * populated is an error ({@code :511}). A network id of {@code Mainnet} is refused ({@code
 * :647-648}).
 *
 * <p>{@code cardano-ledger-conway-1.22.1.0} has the same output, the same reserves and the same
 * Mainnet guard for the top-level block ({@code Transition.hs:482-512}, {@code :275-279, :316-318};
 * {@code Genesis.hs:550-561}) and does not know {@code extraConfig}. The owner ruled on 2026-10-13
 * that the seed reads what either revision reads.
 *
 * <p>The funds are registered only in a first ledger state that is already Shelley-based:
 * ouroboros-consensus applies {@code injectIntoTestState} to the Shelley-based eras of the initial
 * state and leaves a Byron one alone ({@code
 * ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:961-1017}
 * at {@code 0ce94ef21}), and the later translation from Byron counts the Byron outputs only ({@code
 * Shelley/API/ByronTranslation.hs:137-139, :156-164} in both ledger trees).
 */
final class Regression_e4_shelley_initial_funds_leave_the_reserves {

  private static final HexFormat HEX = HexFormat.of();

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  /** The two funded Byron entries of the shared fixture: 30,000,000,000,000,000 and 500. */
  private static final long BYRON_TOTAL = 30_000_000_000_000_500L;

  /** A network whose first ledger state is Shelley-based: the Shelley era starts at slot 0. */
  private static final LedgerAccountingProvider.EpochSchedule NO_BYRON_PREFIX =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  /** A network with 208 Byron epochs before its Shelley era. */
  private static final LedgerAccountingProvider.EpochSchedule BYRON_PREFIX =
      new LedgerAccountingProvider.EpochSchedule(208L, 4_492_800L, 21_600L, 86_400L);

  /** A testnet base address: header {@code 0x00}, a payment key hash, a stake key hash. */
  private static final byte[] BASE_ADDRESS = address(0x00, 57, 0xa1);

  /** A testnet enterprise address: header {@code 0x60} and a payment key hash. */
  private static final byte[] ENTERPRISE_ADDRESS = address(0x60, 29, 0xb2);

  private static final long BASE_FUND = 900_000_000L;
  private static final long ENTERPRISE_FUND = 4_000_000_000_000_000L;

  private static final String FUNDS =
      "{\""
          + HEX.formatHex(BASE_ADDRESS)
          + "\": "
          + BASE_FUND
          + ", \""
          + HEX.formatHex(ENTERPRISE_ADDRESS)
          + "\": "
          + ENTERPRISE_FUND
          + "}";

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * The layout of the item: an empty top-level block and the funds under {@code
   * extraConfig.initialFunds.data}. Each fund is a live output and the reserves do not hold it.
   */
  @Test
  void fundsUnderExtraConfigAreLiveOutputsAndLeaveTheReserves() {
    assertFundsAreSeeded(
        shelleyWith(
            "\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": {\"data\": "
                + FUNDS
                + "}}"));
  }

  /** The layout both revisions read: the funds in the top-level {@code initialFunds} block. */
  @Test
  void fundsInTheTopLevelBlockAreLiveOutputsAndLeaveTheReserves() {
    assertFundsAreSeeded(shelleyWith("\"initialFunds\": " + FUNDS));
    // An extraConfig that injects no funds leaves the top-level block the source.
    assertFundsAreSeeded(
        shelleyWith("\"initialFunds\": " + FUNDS + ", \"extraConfig\": {\"initialFunds\": {}}"));
    assertFundsAreSeeded(shelleyWith("\"initialFunds\": " + FUNDS + ", \"extraConfig\": {}"));
  }

  /**
   * The failure of the item, end to end: a transaction spends an initial fund. Its outputs and its
   * fee are the fund and nothing more, so what the fold accounts for stays the maximum supply.
   */
  @Test
  void aSpentInitialFundIsNotCreatedASecondTime() {
    LedgerAccountingProvider.GenesisInputs inputs =
        inputs(shelleyWith("\"initialFunds\": " + FUNDS), NO_BYRON_PREFIX);
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(
            identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs);
    Transaction.Input fund = new Transaction.Input(Blake2b.hash256(ENTERPRISE_ADDRESS), 0);
    assertEquals(MAX_SUPPLY, accountedSupply(provider), "the genesis accounts for the supply");

    long fee = 200_000L;
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(fund.txId())
            .writeUInt(0L)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(address(0x60, 29, 0xc3))
            .writeUInt(ENTERPRISE_FUND - fee)
            .writeUInt(2) // fee
            .writeUInt(fee)
            .writeUInt(3) // ttl
            .writeUInt(1_000L)
            .toByteArray();
    provider.apply(
        new LedgerAccountingProvider.Block(
            identity,
            0L,
            Optional.empty(),
            new LedgerAccountingProvider.Point(1L, filled(32, 0x41)),
            0L,
            2,
            0,
            null,
            List.of(
                new LedgerAccountingProvider.BodyTransaction(
                    body, true, LedgerStateEventProjection.BodyFormat.PRE_CONWAY))));

    assertEquals(
        MAX_SUPPLY,
        accountedSupply(provider),
        "the outputs and the fee of the spend are the fund, not new lovelace");
    LedgerAccountingProvider.PotsView pots = provider.state().pots().orElseThrow();
    assertEquals(fee, pots.fees());
    assertEquals(
        MAX_SUPPLY - BYRON_TOTAL - BASE_FUND - ENTERPRISE_FUND,
        pots.reserves(),
        "a spend does not move the reserves");
    Map<Transaction.Input, Long> live = liveOutputCoins(provider);
    assertFalse(live.containsKey(fund), "the spent fund is gone");
    assertEquals(ENTERPRISE_FUND - fee, live.get(new Transaction.Input(Blake2b.hash256(body), 0)));
    assertEquals(BASE_FUND, live.get(new Transaction.Input(Blake2b.hash256(BASE_ADDRESS), 0)));

    byte[] checkpoint = provider.checkpoint();
    assertArrayEquals(
        checkpoint, LedgerAccountingProvider.restore(identity, checkpoint).checkpoint());
  }

  /**
   * What the seed cannot register is refused, and not skipped: skipping leaves the funds in the
   * reserves. An injection from a file over an empty top-level block, which a seed built from the
   * text of the genesis cannot read ({@code Genesis.hs:798-801}); a key that is not an address
   * ({@code parseAddr}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:256-261,
   * :589-602}); a coin that is not a whole non-negative number; funds on a genesis whose network id
   * is Mainnet ({@code Transition.hs:647-648}; {@code cardano-ledger-conway-1.22.1.0} {@code
   * Transition.hs:279, :316-318}).
   */
  @Test
  void initialFundsTheSeedCannotRegisterAreRefused() {
    String enterprise = HEX.formatHex(ENTERPRISE_ADDRESS);
    List<String> refused =
        List.of(
            // a hash-verified file
            "\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": {\"file\":"
                + " [\"funds.json\"], \"hash\": \""
                + "00".repeat(32)
                + "\"}}",
            // a file and data
            "\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": {\"file\":"
                + " [\"funds.json\"], \"data\": {}}}",
            // not hexadecimal
            "\"initialFunds\": {\"addr_test1vz\": 1}",
            // an enterprise address one byte short
            "\"initialFunds\": {\"" + enterprise.substring(0, enterprise.length() - 2) + "\": 1}",
            // an enterprise address with a byte after it
            "\"initialFunds\": {\"" + enterprise + "00\": 1}",
            // a header with an unused bit set
            "\"initialFunds\": {\"62" + enterprise.substring(2) + "\": 1}",
            // a negative coin, a fraction of a coin, a coin that is not a number
            "\"initialFunds\": {\"" + enterprise + "\": -1}",
            "\"initialFunds\": {\"" + enterprise + "\": 1.5}",
            "\"initialFunds\": {\"" + enterprise + "\": \"1\"}",
            // a block that is not an object
            "\"initialFunds\": []",
            "\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": {\"data\": []}}",
            // Mainnet
            "\"networkId\": \"Mainnet\", \"initialFunds\": {\"" + enterprise + "\": 1}");
    for (String insertion : refused) {
      String shelley = shelleyWith(insertion);
      assertThrows(
          IllegalArgumentException.class,
          () -> seed(shelley, NO_BYRON_PREFIX),
          "must not seed: " + insertion);
      LedgerAccountingProvider.GenesisInputs inputs = inputs(shelley, NO_BYRON_PREFIX);
      LedgerAccountingProvider.ChainIdentity identity =
          LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              LedgerAccountingProvider.fromGenesis(
                  identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs),
          "must not seed a provider: " + insertion);
    }
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /**
   * A genesis without initial funds seeds exactly as before, however it spells their absence: no
   * block (the shared fixture), an empty block, an {@code extraConfig} that injects nothing.
   */
  @Test
  void aGenesisWithoutInitialFundsSeedsAsBefore() {
    String fixture =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(NO_BYRON_PREFIX).shelleyJson();
    byte[] expected = LedgerAccountingGenesisSeed.encode(seed(fixture, NO_BYRON_PREFIX));
    for (String insertion :
        List.of(
            "\"initialFunds\": {}",
            "\"networkId\": \"Testnet\", \"initialFunds\": {}",
            "\"networkId\": \"Mainnet\", \"initialFunds\": {}",
            "\"initialFunds\": {}, \"extraConfig\": null",
            "\"initialFunds\": {}, \"extraConfig\": {}",
            "\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": null}",
            "\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": {}}",
            "\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": {\"data\": {}}}")) {
      LedgerAccountingGenesisSeed.Seeded seeded = seed(shelleyWith(insertion), NO_BYRON_PREFIX);
      assertEquals(2, seeded.liveUtxo().size(), "the two Byron entries only: " + insertion);
      assertEquals(
          MAX_SUPPLY - BYRON_TOTAL, seeded.ledger().pots().orElseThrow().reserves(), insertion);
      assertArrayEquals(expected, LedgerAccountingGenesisSeed.encode(seeded), insertion);
    }
  }

  /**
   * WB-27: a fund of nothing IS a live output — {@code registerInitialFunds} inserts every fund,
   * including zero-coin stuffed outputs — and it takes nothing from the reserves. This insertion
   * used to sit in {@link #aGenesisWithoutInitialFundsSeedsAsBefore} ("a fund of nothing is no
   * live output"); the class rule above already said every fund becomes an output, and the pinned
   * upstream source inserts zero funds, so the old expectation was the WB-27 defect.
   */
  @Test
  void aZeroFundIsALiveOutputThatLeavesTheReserves() {
    String enterprise = HEX.formatHex(ENTERPRISE_ADDRESS);
    LedgerAccountingGenesisSeed.Seeded seeded =
        seed(shelleyWith("\"initialFunds\": {\"" + enterprise + "\": 0}"), NO_BYRON_PREFIX);
    assertEquals(3, seeded.liveUtxo().size(), "the two Byron entries and the zero fund");
    assertEquals(
        0L,
        seeded.liveUtxo().get(new InputRef(Blake2b.hash256(ENTERPRISE_ADDRESS), 0L)),
        "the zero fund is an output of its pseudo input");
    assertEquals(
        MAX_SUPPLY - BYRON_TOTAL,
        seeded.ledger().pots().orElseThrow().reserves(),
        "a zero fund takes nothing from the reserves");
  }

  /**
   * A network with a Byron prefix starts in a Byron ledger state, where nothing registers the
   * Shelley funds, and its translation to Shelley counts the Byron outputs only. Such a genesis
   * keeps the funds in the reserves, before and after the fix.
   */
  @Test
  void aNetworkWithAByronPrefixKeepsItsShelleyFundsInTheReserves() {
    String fixture =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(BYRON_PREFIX).shelleyJson();
    LedgerAccountingGenesisSeed.Seeded seeded =
        seed(shelleyWith("\"initialFunds\": " + FUNDS), BYRON_PREFIX);

    assertEquals(2, seeded.liveUtxo().size(), "the two Byron entries only");
    assertEquals(MAX_SUPPLY - BYRON_TOTAL, seeded.ledger().pots().orElseThrow().reserves());
    assertArrayEquals(
        LedgerAccountingGenesisSeed.encode(seed(fixture, BYRON_PREFIX)),
        LedgerAccountingGenesisSeed.encode(seeded));
  }

  // ---- helpers -------------------------------------------------------------------------------

  /** Both funds are live outputs of their pseudo inputs, and the reserves do not hold them. */
  private static void assertFundsAreSeeded(String shelley) {
    LedgerAccountingGenesisSeed.Seeded seeded = seed(shelley, NO_BYRON_PREFIX);
    Map<InputRef, Long> live = seeded.liveUtxo();
    assertEquals(4, live.size(), "two Byron entries and two Shelley funds");
    assertEquals(BASE_FUND, live.get(new InputRef(Blake2b.hash256(BASE_ADDRESS), 0L)));
    assertEquals(ENTERPRISE_FUND, live.get(new InputRef(Blake2b.hash256(ENTERPRISE_ADDRESS), 0L)));
    long reserves = seeded.ledger().pots().orElseThrow().reserves();
    assertEquals(MAX_SUPPLY - BYRON_TOTAL - BASE_FUND - ENTERPRISE_FUND, reserves);
    assertEquals(
        MAX_SUPPLY,
        live.values().stream().mapToLong(Long::longValue).sum() + reserves,
        "the live outputs and the reserves are the maximum supply");

    LedgerAccountingProvider.GenesisInputs inputs = inputs(shelley, NO_BYRON_PREFIX);
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(
            identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs);
    assertEquals(reserves, provider.state().pots().orElseThrow().reserves());
    assertEquals(
        Optional.of(BYRON_TOTAL + BASE_FUND + ENTERPRISE_FUND), provider.state().circulation());
    assertEquals(MAX_SUPPLY, accountedSupply(provider));
    byte[] checkpoint = provider.checkpoint();
    assertArrayEquals(
        checkpoint, LedgerAccountingProvider.restore(identity, checkpoint).checkpoint());
  }

  /** The shared Shelley fixture with {@code insertion} added as further top-level members. */
  private static String shelleyWith(String insertion) {
    String fixture =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(NO_BYRON_PREFIX).shelleyJson();
    String shelley =
        fixture.replace("\"updateQuorum\": 5,", "\"updateQuorum\": 5, " + insertion + ",");
    assertNotEquals(fixture, shelley, "the insertion was made");
    return shelley;
  }

  private static LedgerAccountingProvider.GenesisInputs inputs(
      String shelley, LedgerAccountingProvider.EpochSchedule schedule) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
    return new LedgerAccountingProvider.GenesisInputs(
        base.byronJson(), shelley, base.alonzoJson(), base.conwayJson(), schedule);
  }

  private static LedgerAccountingGenesisSeed.Seeded seed(
      String shelley, LedgerAccountingProvider.EpochSchedule schedule) {
    LedgerAccountingProvider.GenesisInputs inputs = inputs(shelley, schedule);
    return LedgerAccountingGenesisSeed.seed(
        "BYRON",
        inputs.byronJson(),
        inputs.shelleyJson(),
        inputs.alonzoJson(),
        inputs.conwayJson(),
        LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
        new LedgerAccountingPreConwayState.EpochSchedule(
            schedule.transitionEpoch(),
            schedule.transitionSlot(),
            schedule.beforeEpochSlots(),
            schedule.afterEpochSlots()));
  }

  /** The lovelace the provider accounts for: its live outputs and its three pots. */
  private static long accountedSupply(LedgerAccountingProvider provider) {
    LedgerAccountingProvider.PotsView pots = provider.state().pots().orElseThrow();
    long live = liveOutputCoins(provider).values().stream().mapToLong(Long::longValue).sum();
    return live + pots.treasury() + pots.reserves() + pots.fees();
  }

  /** The coin of every live output, read from the provider's checkpoint. */
  private static Map<Transaction.Input, Long> liveOutputCoins(LedgerAccountingProvider provider) {
    CborReader payload =
        new CborReader(
            MemorySegment.ofArray(
                LedgerAccountingCheckpointCodec.unwrap(provider.checkpoint()).payload()));
    assertEquals(21L, payload.readArrayHeader());
    for (int index = 0; index < 13; index++) {
      payload.skipValue();
    }
    return LedgerAccountingProviderCheckpointCodec.readInputLongMap(payload, "live-output coins");
  }

  private static byte[] address(int header, int length, int fill) {
    byte[] address = filled(length, fill);
    address[0] = (byte) header;
    return address;
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
