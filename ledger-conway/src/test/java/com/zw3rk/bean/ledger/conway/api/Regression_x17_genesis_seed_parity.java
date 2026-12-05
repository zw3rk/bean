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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * X17 (b)-(e): the genesis seed follows the pin and the relays on four edges of {@code
 * initialFunds} and {@code staking} that it used to settle its own way.
 *
 * <ul>
 *   <li>(b) a {@code "file"} injection over an empty top-level block is read from the genesis
 *       directory and checked against its Blake2b-256 hash ({@code Genesis.hs:833-846, :885-892}).
 *   <li>(c) the instant stake of the funds and the {@code staking} blocks are seeded ({@code
 *       Transition.hs} {@code registerInitialStakePools}, {@code shelleyRegisterInitialAccounts},
 *       {@code resetStakeDistribution}); the checkpoint version moved to 3.
 *   <li>(d) a zero-lovelace output is an output upstream; kept behind a switch, count-first.
 *   <li>(e) one address in two hex cases keeps the later pair and takes both coins from the
 *       reserves ({@code Transition.hs:645-696}).
 * </ul>
 */
final class Regression_x17_genesis_seed_parity {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long BYRON_TOTAL = 30_000_000_000_000_500L;

  private static final LedgerAccountingProvider.EpochSchedule NO_BYRON_PREFIX =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  /** A testnet enterprise address whose hex has letters, so its two cases differ. */
  private static final byte[] ENTERPRISE = address(0x60, 29, 0xab);

  /** A testnet base address whose stake credential is 28 bytes of 0xa1. */
  private static final byte[] BASE = address(0x00, 57, 0xa1);

  private static final String POOL = HEX.formatHex(filled(28, 0xc3));
  private static final String VRF = HEX.formatHex(filled(32, 0xd4));
  private static final String STAKE_KEY = HEX.formatHex(filled(28, 0xa1));

  // ---- (e) ------------------------------------------------------------------------------------

  /** Both coins leave the reserves, the later pair (the lower-case key) is the output. */
  @Test
  void anAddressInTwoCasesKeepsTheLaterPairAndTakesBothCoinsFromTheReserves() {
    String lower = HEX.formatHex(ENTERPRISE);
    String upper = lower.toUpperCase();
    // Written lower-case first: upstream's key order is by text, so upper-case comes first.
    String shelley =
        shelleyWith("\"initialFunds\": {\"" + lower + "\": 700, \"" + upper + "\": 300}");

    LedgerAccountingGenesisSeed.InitialFunds funds =
        LedgerAccountingGenesisSeed.parseShelleyInitialFunds(shelley, null, false);
    InputRef input = new InputRef(Blake2b.hash256(ENTERPRISE), 0L);
    assertEquals(Map.of(input, 700L), funds.outputs(), "the later pair, the lower-case key");
    assertEquals(1000L, funds.totalCoins(), "both coins");

    LedgerAccountingGenesisSeed.Seeded seeded = seed(shelley, null, false);
    assertEquals(700L, seeded.liveUtxo().get(input));
    assertEquals(
        MAX_SUPPLY - BYRON_TOTAL - 1000L,
        seeded.ledger().pots().orElseThrow().reserves(),
        "the reserves lose 700 + 300");
  }

  // ---- (b) ------------------------------------------------------------------------------------

  @Test
  void aFileInjectionOverAnEmptyTopLevelBlockIsReadAndHashChecked(@TempDir Path dir)
      throws IOException {
    byte[] file =
        ("{\"" + HEX.formatHex(ENTERPRISE) + "\": 1234}").getBytes(StandardCharsets.UTF_8);
    Files.write(dir.resolve("funds.json"), file);
    String hash = HEX.formatHex(Blake2b.hash256(file));
    String shelley = shelleyWith(fileInjection("funds.json", hash));

    InputRef input = new InputRef(Blake2b.hash256(ENTERPRISE), 0L);
    assertEquals(
        Map.of(input, 1234L),
        LedgerAccountingGenesisSeed.parseShelleyInitialFunds(shelley, dir, false).outputs());
    assertEquals(
        MAX_SUPPLY - BYRON_TOTAL - 1234L,
        seed(shelley, dir, false).ledger().pots().orElseThrow().reserves());

    // Through the provider: GenesisInputs carries the directory.
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(NO_BYRON_PREFIX);
    LedgerAccountingProvider.GenesisInputs inputs =
        new LedgerAccountingProvider.GenesisInputs(
            base.byronJson(),
            shelley,
            base.alonzoJson(),
            base.conwayJson(),
            NO_BYRON_PREFIX,
            LedgerAccountingProvider.RequiresNetworkMagic.REQUIRES_NO_MAGIC,
            dir);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(
            LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs),
            LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
            inputs);
    assertEquals(
        MAX_SUPPLY - BYRON_TOTAL - 1234L, provider.state().pots().orElseThrow().reserves());
  }

  @Test
  void aFileInjectionIsRefusedWithoutItsDirectoryOnAHashMismatchOrOutsideTheDirectory(
      @TempDir Path dir) throws IOException {
    byte[] file = ("{\"" + HEX.formatHex(ENTERPRISE) + "\": 1}").getBytes(StandardCharsets.UTF_8);
    Files.write(dir.resolve("funds.json"), file);
    String good = HEX.formatHex(Blake2b.hash256(file));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGenesisSeed.parseShelleyInitialFunds(
                shelleyWith(fileInjection("funds.json", good)), null, false));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGenesisSeed.parseShelleyInitialFunds(
                shelleyWith(fileInjection("funds.json", "00".repeat(32))), dir, false));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGenesisSeed.parseShelleyInitialFunds(
                shelleyWith(fileInjection("..\", \"funds.json", good)), dir, false));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGenesisSeed.parseShelleyInitialFunds(
                shelleyWith(fileInjection("missing.json", good)), dir, false));
    // A populated top-level block stays the source and the file is not read at all (X17 a).
    assertEquals(
        1,
        LedgerAccountingGenesisSeed.parseShelleyInitialFunds(
                shelleyWith(
                    "\"initialFunds\": {\""
                        + HEX.formatHex(ENTERPRISE)
                        + "\": 5}, \"extraConfig\": {\"initialFunds\": {\"file\":"
                        + " [\"absent.json\"], \"hash\": \""
                        + good
                        + "\"}}"),
                null,
                false)
            .outputs()
            .size());
  }

  // ---- (d) ------------------------------------------------------------------------------------

  @Test
  void aZeroLovelaceOutputIsKeptOnlyWhenTheSwitchIsOnAndTheDropIsCounted() {
    String shelley = shelleyWith("\"initialFunds\": {\"" + HEX.formatHex(ENTERPRISE) + "\": 0}");
    InputRef input = new InputRef(Blake2b.hash256(ENTERPRISE), 0L);

    LedgerAccountingGenesisSeed.InitialFunds dropped =
        LedgerAccountingGenesisSeed.parseShelleyInitialFunds(shelley, null, false);
    assertTrue(dropped.outputs().isEmpty());
    assertEquals(1, dropped.zeroOutputsDropped(), "the drop is counted");

    LedgerAccountingGenesisSeed.InitialFunds kept =
        LedgerAccountingGenesisSeed.parseShelleyInitialFunds(shelley, null, true);
    assertEquals(Map.of(input, 0L), kept.outputs());
    assertEquals(0, kept.zeroOutputsDropped());

    // Off: the seed is the one every earlier build made.
    LedgerAccountingGenesisSeed.Seeded off = seed(shelley, null, false);
    assertEquals(2, off.liveUtxo().size());
    // On: the zero fund is an output, as upstream keeps it; the two zero Byron balances are
    // not — the boundary drops them (translateUTxOByronToShelley), so the seed removes them
    // (WB-27). The reserves do not move either way.
    LedgerAccountingGenesisSeed.Seeded on = seed(shelley, null, true);
    assertEquals(3, on.liveUtxo().size());
    assertEquals(0L, on.liveUtxo().get(input));
    assertEquals(
        off.ledger().pots().orElseThrow().reserves(), on.ledger().pots().orElseThrow().reserves());
    // The checkpoint with zero outputs round-trips.
    assertArrayEquals(
        LedgerAccountingGenesisSeed.encode(on),
        LedgerAccountingGenesisSeed.encode(
            LedgerAccountingGenesisSeed.decode(LedgerAccountingGenesisSeed.encode(on))));
    assertNotEquals(
        HexFormat.of().formatHex(LedgerAccountingGenesisSeed.encode(off)),
        HexFormat.of().formatHex(LedgerAccountingGenesisSeed.encode(on)));
  }

  // ---- (c) ------------------------------------------------------------------------------------

  @Test
  void theInstantStakeAndTheStakingBlocksAreSeededAndSurviveTheCheckpoint() {
    String shelley =
        shelleyWith(
            "\"initialFunds\": {\""
                + HEX.formatHex(BASE)
                + "\": 900000000}, \"staking\": {\"pools\": {\""
                + POOL
                + "\": {\"vrf\": \""
                + VRF
                + "\", \"pledge\": 0, \"cost\": 340000000, \"margin\": 0.1,"
                + " \"rewardAccount\": {\"network\": \"Testnet\", \"credential\":"
                + " {\"keyHash\": \""
                + STAKE_KEY
                + "\"}}, \"owners\": []}}, \"stake\": {\""
                + STAKE_KEY
                + "\": \""
                + POOL
                + "\"}}");
    LedgerAccountingGenesisSeed.Seeded seeded = seed(shelley, null, false);
    LedgerState ledger = seeded.ledger();
    Credential credential = Credential.keyHash(filled(28, 0xa1));

    assertEquals(900_000_000L, ledger.utxoStakeOf(credential), "instant stake of the fund");
    assertTrue(ledger.registeredPoolIds().contains(POOL), "the genesis pool is registered");
    var distribution = ledger.poolDistributionForEpoch(0L).orElseThrow();
    assertEquals(1, distribution.pools().size(), "the pool leads from the first slot");
    assertEquals(900_000_000L, distribution.pools().get(0).totalStake());

    // The checkpoint carries it, and decoding it gives the same bytes back.
    byte[] checkpoint = LedgerAccountingGenesisSeed.encode(seeded);
    LedgerAccountingGenesisSeed.Seeded decoded = LedgerAccountingGenesisSeed.decode(checkpoint);
    assertEquals(900_000_000L, decoded.ledger().utxoStakeOf(credential));
    assertTrue(decoded.ledger().registeredPoolIds().contains(POOL));
    assertArrayEquals(checkpoint, LedgerAccountingGenesisSeed.encode(decoded));

    // A delegation to a pool the genesis does not register is refused.
    String orphan =
        shelley.replace(
            "\"stake\": {\"" + STAKE_KEY + "\": \"" + POOL,
            "\"stake\": {\"" + STAKE_KEY + "\": \"" + HEX.formatHex(filled(28, 0xee)));
    assertNotEquals(shelley, orphan);
    assertThrows(IllegalArgumentException.class, () -> seed(orphan, null, false));
  }

  @Test
  void aFundWithoutStakingBlocksStillSeedsItsInstantStake() {
    LedgerAccountingGenesisSeed.Seeded seeded =
        seed(shelleyWith("\"initialFunds\": {\"" + HEX.formatHex(BASE) + "\": 42}"), null, false);
    assertEquals(42L, seeded.ledger().utxoStakeOf(Credential.keyHash(filled(28, 0xa1))));
  }

  @Test
  void aVersionTwoGenesisSeedCheckpointIsRefusedAndReSeeded() {
    byte[] checkpoint =
        LedgerAccountingGenesisSeed.encode(seed(shelleyWith("\"initialFunds\": {}"), null, false));
    CborReader reader = new CborReader(MemorySegment.ofArray(checkpoint));
    reader.readArrayHeader();
    reader.readTextString();
    int versionOffset = Math.toIntExact(reader.position());
    assertEquals(3, checkpoint[versionOffset], "the checkpoint is version 3");
    byte[] versionTwo = checkpoint.clone();
    versionTwo[versionOffset] = 2;
    assertThrows(IllegalStateException.class, () -> LedgerAccountingGenesisSeed.decode(versionTwo));
  }

  // ---- helpers -------------------------------------------------------------------------------

  private static String fileInjection(String firstSegment, String hash) {
    return "\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": {\"file\": [\""
        + firstSegment
        + "\"], \"hash\": \""
        + hash
        + "\"}}";
  }

  private static String shelleyWith(String insertion) {
    String fixture =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(NO_BYRON_PREFIX).shelleyJson();
    String shelley =
        fixture.replace("\"updateQuorum\": 5,", "\"updateQuorum\": 5, " + insertion + ",");
    assertNotEquals(fixture, shelley, "the insertion was made");
    return shelley;
  }

  private static LedgerAccountingGenesisSeed.Seeded seed(
      String shelley, Path directory, boolean keepZeroOutputs) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(NO_BYRON_PREFIX);
    return LedgerAccountingGenesisSeed.seed(
        "BYRON",
        base.byronJson(),
        shelley,
        base.alonzoJson(),
        base.conwayJson(),
        LedgerAccountingProvider.RequiresNetworkMagic.REQUIRES_NO_MAGIC,
        LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
        new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 86_400L, 86_400L),
        directory,
        keepZeroOutputs);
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
