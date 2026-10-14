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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Pots;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The genesis files of the four networks bean follows seed the accounting fold to the totals they
 * seeded to before the genesis-reader fixes of batch b161: the reserves, the number and the sum of
 * the genesis outputs, and the SHA-256 of both the genesis-seed checkpoint and the whole provider
 * checkpoint (which carries the Conway constitutional committee as well). A change in how the seed
 * reads a number, a ratio, an address or a committee credential that moves any real network shows
 * here.
 *
 * <p>The files under {@code src/test/resources/genesis-real/} are the published genesis documents,
 * byte for byte: mainnet from cardano-node {@code configuration/cardano} (the Byron file gzipped),
 * preprod and preview from iohk-nix {@code cardano-lib}, magic 164 from the 2026-09-07 Leios
 * testnet set (its Shelley file is also {@code
 * node-app/src/test/resources/genesis/leios-164-shelley-genesis-2026-09-07.json}). Mainnet and
 * preprod fold from a Byron prefix (transition epochs 208 and 4); preview and magic 164 start in
 * Shelley at epoch 0, so their Shelley initial funds are genesis outputs too. The magic-164 row
 * takes the preview Alonzo document: see {@link
 * #theMagic164AlonzoGenesisIsRefusedByItsPricesAsBefore()}.
 */
final class RealNetworkGenesisSeedTest {

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    // The provider= hashes pin the accounting checkpoint of governance format 4 (X36: the frozen
    // pulser beside T5's frozen proposal set) inside provider format 4 (T3: the reward pulser of a
    // fold from genesis), whose ledger checkpoint is format 13 (X38: the keyDeposit in force); a
    // format bump moves them while the totals and the seed hash stay.
    // network, alonzo file, networkId, magic, transitionEpoch, beforeEpochSlots,
    // afterEpochSlots, expected
    "mainnet, mainnet, 1, 764824073, 208, 21600, 432000,"
        + " reserves=13887515255000000 treasury=0 outputs=14505 lovelace=31112484745000000"
        + " seed=072fceb0e271d51bf53f21cf28c0860d5241eb3a6b8d1501d2cf39cfaff45aad"
        + " provider=56a5a81a3b74004a6676d91c4c563c2fd77f93897078755ffb9f1d11bdb41d8d",
    "preprod, preprod, 0, 1, 4, 21600, 432000,"
        + " reserves=15000000000000000 treasury=0 outputs=1 lovelace=30000000000000000"
        + " seed=aaab8269ce826acb27590726c1fe0930ea56ec74225ae5756ff6a5a1e552f2ed"
        + " provider=ec65a5fb10d0c834c0a17ed2cd585a4b2e87dfb7f11095ff3e3a3f99e6345fcc",
    "preview, preview, 0, 2, 0, 86400, 86400,"
        + " reserves=15000000000000000 treasury=0 outputs=1 lovelace=30000000000000000"
        + " seed=b93485bb6134741bc154f5981e991061d6040ad8979738ad62b1e97158673a83"
        + " provider=8b2989c6eaf7ea8f65f57e0293933a4883bbf1d320f2c65bcc5ae1e17cd9095a",
    "leios-164, preview, 0, 164, 0, 21600, 21600,"
        + " reserves=14999999100000000 treasury=0 outputs=2 lovelace=30000000900000000"
        + " seed=723efe3114fac1cb08f5e55cc3d8412368b8458c229448e5af0700e54a12a23b"
        + " provider=94c929d4cf9796c08d8bc78fbd6deaf7856ef038be8325dbb896855e819b47f2",
  })
  void theRealGenesisFilesSeedAsBefore(
      String network,
      String alonzoFrom,
      int networkId,
      long magic,
      long transitionEpoch,
      long beforeEpochSlots,
      long afterEpochSlots,
      String expected) {
    LedgerAccountingProvider.EpochSchedule schedule =
        new LedgerAccountingProvider.EpochSchedule(
            transitionEpoch, transitionEpoch * beforeEpochSlots, beforeEpochSlots, afterEpochSlots);
    LedgerAccountingProvider.GenesisInputs inputs =
        new LedgerAccountingProvider.GenesisInputs(
            read(network, "byron"),
            read(network, "shelley"),
            read(alonzoFrom, "alonzo"),
            read(network, "conway"),
            schedule);
    LedgerAccountingGenesisSeed.ShelleyParams shelley =
        LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson());
    LedgerAccountingProvider.Configuration configuration =
        new LedgerAccountingProvider.Configuration(
            shelley.maxLovelaceSupply(), shelley.slotCoeffInverse(), shelley.epochLength(), 2160);

    LedgerAccountingGenesisSeed.Seeded seed =
        LedgerAccountingGenesisSeed.seed(
            "BYRON",
            inputs.byronJson(),
            inputs.shelleyJson(),
            inputs.alonzoJson(),
            inputs.conwayJson(),
            configuration,
            new LedgerAccountingPreConwayState.EpochSchedule(
                schedule.transitionEpoch(),
                schedule.transitionSlot(),
                schedule.beforeEpochSlots(),
                schedule.afterEpochSlots()));
    Pots pots = seed.ledger().pots().orElseThrow();
    long outputs = seed.liveUtxo().values().stream().mapToLong(Long::longValue).sum();

    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis(network, networkId, magic, inputs);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(identity, configuration, inputs);

    String actual =
        "reserves="
            + pots.reserves()
            + " treasury="
            + pots.treasury()
            + " outputs="
            + seed.liveUtxo().size()
            + " lovelace="
            + outputs
            + " seed="
            + sha256(LedgerAccountingGenesisSeed.encode(seed))
            + " provider="
            + sha256(provider.checkpoint());
    assertEquals(expected, actual, network);
  }

  /**
   * The magic-164 Alonzo genesis spells its execution prices as {@code priceMemory} and {@code
   * priceSteps} numbers, which the seed does not read: the whole seed of that network is refused
   * before and after b161, by the same field. The row above therefore seeds the network's own
   * Byron, Shelley and Conway documents with the preview Alonzo document (the same parameters but
   * for the prices), so that every reader b161 changes still runs over the magic-164 files.
   */
  @Test
  void theMagic164AlonzoGenesisIsRefusedByItsPricesAsBefore() {
    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class,
            () -> LedgerAccountingGenesisSeed.alonzoGenesisParams(read("leios-164", "alonzo")));
    assertEquals("genesis: missing required field 'prMem'", refused.getMessage());
  }

  private static String read(String network, String era) {
    String plain = "/genesis-real/" + network + "-" + era + "-genesis.json";
    try (InputStream json = RealNetworkGenesisSeedTest.class.getResourceAsStream(plain)) {
      if (json != null) {
        return new String(json.readAllBytes(), StandardCharsets.UTF_8);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    try (InputStream gz = RealNetworkGenesisSeedTest.class.getResourceAsStream(plain + ".gz")) {
      if (gz == null) {
        throw new IllegalStateException("missing test resource " + plain + "(.gz)");
      }
      try (InputStream json = new GZIPInputStream(gz)) {
        return new String(json.readAllBytes(), StandardCharsets.UTF_8);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
