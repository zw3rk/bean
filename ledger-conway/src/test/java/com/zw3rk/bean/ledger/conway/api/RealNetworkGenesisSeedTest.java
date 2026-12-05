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
    // X17: the genesis-seed checkpoint is version 3, arity 9. The three Byron/empty-fund networks
    // (mainnet, preprod, preview) moved only by the v3 envelope; magic 164's ledger part now also
    // carries its genesis pool fd3226..., one delegation and the 900000000 instant stake (X17 c).
    // The seed= and provider= hashes moved with it; reserves, outputs and totals did not.
    // The provider= hashes pin the accounting checkpoint of governance format 4 (X36: the frozen
    // pulser beside T5's frozen proposal set) inside provider format 4 (T3: the reward pulser of a
    // fold from genesis), whose ledger checkpoint is format 15 (SEC-B-3: the pointer-stake table
    // and its flag — every seed here is pre-Conway, so the flag is set and the checkpoint writes
    // v15 even with an empty table); a format bump moves them while the totals stay.
    // G3/G6: the pre-Conway state inside both checkpoints is format 4 (the Byron redeem stash,
    // whether it was returned, and the epoch's MIR). Written back as format 3, the four networks'
    // seed= and provider= hashes are the previous ones exactly; mainnet's stash is all 14505
    // genesis outputs, the other three networks have none.
    // M1: leios-164's Shelley genesis declares protocol major 11 with d = 1, but from Babbage d is
    // gone (ppDG = minBound: Babbage/PParams.hs:199, Conway/PParams.hs:857, Dijkstra/PParams.hs:606
    // at cardano-ledger a8202cd7f3), so the seed carries d = 0. Only the two digests move; the
    // totals above are unchanged. The other three networks declare major 2 or 6 (d still exists).
    // V1: the seed carries the enacted Plutus V1 cost models from the Alonzo genesis instead of
    // the empty map (upstream parses the genesis models strictly: PlutusV1 only, all 166
    // parameters). Only the two digests move; the totals above are unchanged. Real-vector
    // coverage is EnactedPlutusParametersTest (preview named map, 166 params); the flat-vector
    // form and the fail-closed gates are pinned by AlonzoGenesisCostModelsSeedTest.
    // W49: the genesis snapshot now freezes its own pool set (poolVrfs), as upstream's
    // resetStakeDistribution does, so the checkpoint of a genesis that names pools carries it.
    // Only leios-164 (the one network here with genesis pools) moves, and only its two digests;
    // reserves, outputs and totals are unchanged.
    // network, alonzo file, networkId, magic, transitionEpoch, beforeEpochSlots,
    // afterEpochSlots, expected
    "mainnet, mainnet, 1, 764824073, 208, 21600, 432000,"
        + " reserves=13887515255000000 treasury=0 outputs=14505 lovelace=31112484745000000"
        + " seed=bef797c2fe97383edcbc7e6a94b54357eee4c6bf1991108b4744c0646debfad8"
        + " provider=702c958c2bdc446af1789f1628353853451e44fe12914161726c4ee4d610bc8e",
    "preprod, preprod, 0, 1, 4, 21600, 432000,"
        + " reserves=15000000000000000 treasury=0 outputs=1 lovelace=30000000000000000"
        + " seed=10cfa40780fd8e408197b380fa4b3554f3f55ca9a2440cf14df6e3fef9c7023d"
        + " provider=f551f74451e5bc77dc14d17c6f2564b965dd8bf906652f9d91515a45425fbeaf",
    "preview, preview, 0, 2, 0, 86400, 86400,"
        + " reserves=15000000000000000 treasury=0 outputs=1 lovelace=30000000000000000"
        + " seed=1222f8912b239e142825db4fe8e7569616ace885fcfd29cb9043194e2614b851"
        + " provider=2b65ab9709c4c7cb76a7456d4a9339046d0fb257cb2b30f11ad84e0f0ebe8120",
    "leios-164, preview, 0, 164, 0, 21600, 21600,"
        + " reserves=14999999100000000 treasury=0 outputs=2 lovelace=30000000900000000"
        + " seed=8672a0445be2737f233e1b2eeb4150df0eff4299afcfd71b2dc9b783c981815a"
        + " provider=c7e83221fac6a5a348cee1dbef72a938a16e554b05866ff9d569758cdfdb9b85",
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
