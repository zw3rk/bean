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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.TPraosVrf;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.node.genesis.GenesisStakeDistribution;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: a <b>current-format</b> {@code shelley-genesis.json} must never be read as an EMPTY
 * genesis.
 *
 * <p>Upstream {@code input-output-hk/ouroboros-leios} commit {@code 91b9a643f} ("Re-pin testnet
 * config", 2026-08-11) re-pinned the magic-164 genesis into cardano-ledger's newer
 * <em>injection</em> layout: top-level {@code initialFunds} is {@code {}} and top-level {@code
 * staking} is {@code {"pools":{},"stake":{}}}, while the real data moved under {@code
 * extraConfig.initialFunds.data}, {@code extraConfig.stakeCredentials.data} and {@code
 * extraConfig.stakePools.data} (see {@code
 * Cardano.Ledger.Shelley.Transition.resolveInjectionSource} and {@code
 * Cardano.Ledger.Shelley.Genesis.InjectionData}).
 *
 * <p>bean read only the top-level blocks and had <b>no else-branch</b>: against such a file it
 * silently produced a 0-entry genesis UTxO, an empty σ, and {@code reserves = maxLovelaceSupply −
 * 0} — no warning, no exception. The fixture here is the re-pinned file <b>byte for byte</b>; its
 * Blake2b-256 is asserted too, because that same hash is the chain's η₀ ({@link
 * TPraosVrf#initialNonce}) and matches {@code ShelleyGenesisHash} in the network's {@code
 * config.json} — reformatting the fixture would break both the hash assertion and, on a live node,
 * every VRF header check.
 */
final class Regression_extra_config_genesis_seeds_nothing {

  private static final LedgerPoint GENESIS = new LedgerPoint(0, new byte[32]);
  private static final HexFormat HEX = HexFormat.of();

  /** The re-pinned magic-164 genesis: {@code ShelleyGenesisHash} in its {@code config.json}. */
  private static final String GENESIS_HASH =
      "735d3f9f1f79066ead4ef7df4ac7e6ed25e8d78b7b9c7e5ec5ee1b88476e1c3f";

  private static final String POOL_ID = "747aca09f322d2dfc56243b839e2d573ab92287684e5e37d66ec0f87";
  private static final String POOL_VRF =
      "d8252bd637a90ba4dbd2cf63afda20a19888b7895ede067081ce7fb7411a972b";

  /** {@code extraConfig.initialFunds.data}: one base output (900 ADA) + the 30M ADA faucet. */
  private static final long BASE_OUTPUT = 900_000_000L;
  private static final long FAUCET_OUTPUT = 30_000_000_000_000_000L;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private static final RewardParams REWARD_PARAMS =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 150);

  /** The exact on-disk fixture bytes — η₀'s preimage (formatting included). */
  private static byte[] genesisBytes() throws Exception {
    try (InputStream in =
        Regression_extra_config_genesis_seeds_nothing.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      if (in == null) {
        throw new IllegalStateException("genesis fixture not found");
      }
      return in.readAllBytes();
    }
  }

  /** The fixture written out verbatim, so the node reads the same bytes it would in production. */
  private static Path genesisFile(Path dir) throws Exception {
    Path file = dir.resolve("shelley-genesis.json");
    Files.write(file, genesisBytes());
    return file;
  }

  // (-) THE defect. The re-pinned genesis seeds the off-heap UTxO base with its TWO extraConfig
  // outputs; before the fix the top-level-only read produced a silent 0-entry base.
  @Test
  void extraConfigInitialFundsSeedTheOffHeapBase(@TempDir Path dbDir) throws Exception {
    com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.Stores stores =
        StorageWiring.buildLiveUtxo(
            dbDir,
            /* tablesFile= */ null,
            0,
            genesisFile(dbDir),
            Optional.of(
                ShelleyGenesisInjection.parse(
                    new String(genesisBytes(), java.nio.charset.StandardCharsets.UTF_8), dbDir)),
            /* basePoint= */ null,
            GENESIS);
    try {
      assertEquals(
          2,
          stores.rawUtxo().size(),
          "the re-pinned genesis funds two outputs under extraConfig.initialFunds.data");
    } finally {
      stores.rawUtxo().close(); // release the mmap'd segments before @TempDir cleanup
    }
  }

  // (-) reserves must subtract the extraConfig circulating supply, not zero.
  @Test
  void extraConfigInitialFundsDriveTheGenesisReserves() throws Exception {
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedRewards(
        ls,
        ShelleyGenesisInjection.parse(
            new String(genesisBytes(), java.nio.charset.StandardCharsets.UTF_8)),
        MAX_SUPPLY,
        REWARD_PARAMS,
        ShelleyGenesis.parse(
                new String(genesisBytes(), java.nio.charset.StandardCharsets.UTF_8))
            .poolDeposit());
    assertEquals(
        MAX_SUPPLY - (BASE_OUTPUT + FAUCET_OUTPUT),
        ls.pots().orElseThrow().reserves(),
        "reserves = maxLovelaceSupply − Σ extraConfig.initialFunds.data");
  }

  // (-) σ must come from extraConfig.stakePools.data + extraConfig.stakeCredentials.data. Before
  // the fix the sole pool was absent from the distribution entirely (σ = 0 ⇒ never elected).
  @Test
  void extraConfigStakingSeedsTheSigmaDistribution() throws Exception {
    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedInto(
        ls,
        ShelleyGenesisInjection.parse(
            new String(genesisBytes(), java.nio.charset.StandardCharsets.UTF_8)));

    PoolDistribution pd = ls.poolDistributionForEpoch(0L).orElseThrow();
    PoolDistribution.PoolStake pool =
        pd.pools().stream()
            .filter(p -> HEX.formatHex(p.poolId()).equals(POOL_ID))
            .findFirst()
            .orElseThrow(() -> new AssertionError("the genesis pool is absent from σ"));
    assertEquals(POOL_VRF, HEX.formatHex(pool.vrfKeyHash()), "the pool's VRF key hash is seeded");
    assertEquals(
        BASE_OUTPUT,
        pool.totalStake(),
        "the delegated stake is the base output's coin (the faucet is enterprise ⇒ undelegated)");
    assertEquals(
        Ratio.ONE,
        Ratio.of(pool.stakeNumerator(), pool.stakeDenominator()),
        "the sole genesis pool holds the entire active stake");
    assertTrue(ls.isPoolRegistered(POOL_ID), "the genesis pool is registered for leader election");
  }

  // (+) the fixture is the upstream file BYTE FOR BYTE: its Blake2b-256 is the network's declared
  // ShelleyGenesisHash and bean's η₀. A reformatted copy would silently change η₀ and break every
  // VRF header check on a live node, so this guards the fixture itself.
  @Test
  void fixtureBytesHashToTheNetworkGenesisHash() throws Exception {
    assertEquals(
        GENESIS_HASH,
        HEX.formatHex(TPraosVrf.initialNonce(genesisBytes())),
        "η₀ = Blake2b256(raw shelley-genesis bytes) = the config.json ShelleyGenesisHash");
  }

  // (+) the unchanged top-level scalars still parse — the re-pin moved only the funding/staking
  // blocks, so the clock and consensus constants must be read exactly as before.
  @Test
  void topLevelScalarsAreUnaffectedByTheRePin() throws Exception {
    ShelleyGenesis g =
        ShelleyGenesis.parse(new String(genesisBytes(), java.nio.charset.StandardCharsets.UTF_8));
    assertEquals(164L, g.networkMagic(), "magic 164");
    assertEquals(MAX_SUPPLY, g.maxLovelaceSupply());
    assertEquals(21_600L, g.epochLength());
    assertEquals(3, g.genDelegsCount(), "the three federated genesis delegates are unchanged");
  }

  // (+) the shared injection resolves a FILE sidecar once for both seeds. Before the sharing the
  // UTxO seed accepted the file form (it resolved beside the genesis file) while the tracker
  // seed rejected it (it parsed without a directory) — one file read two ways, an empty σ over a
  // funded UTxO. Now both spans share the one injection, so they agree.
  @Test
  void extraConfigFileInitialFundsSeedBothSpans(@TempDir Path dbDir) throws Exception {
    byte[] addr = new byte[57];
    Arrays.fill(addr, 1, 29, (byte) 0x11);
    Arrays.fill(addr, 29, 57, (byte) 0x22);
    byte[] funds = ("{\"" + HEX.formatHex(addr) + "\": " + BASE_OUTPUT + "}").getBytes(
        java.nio.charset.StandardCharsets.UTF_8);
    Path fundsFile = dbDir.resolve("funds.json");
    Files.write(fundsFile, funds);
    String hash = HEX.formatHex(Blake2b.hash256(funds));
    String json =
        "{\"initialFunds\": {}, \"staking\": {\"stake\": {}, \"pools\": {}}, \"extraConfig\":"
            + " {\"initialFunds\": {\"file\": [\"funds.json\"], \"hash\": \"" + hash + "\"}}}";
    Path genesisFile = dbDir.resolve("shelley-genesis.json");
    Files.write(genesisFile, json.getBytes(java.nio.charset.StandardCharsets.UTF_8));

    ShelleyGenesisInjection injection = ShelleyGenesisInjection.parse(json, dbDir);
    assertEquals(1, injection.initialFunds().size(), "the sidecar funds resolve");

    com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.Stores stores =
        StorageWiring.buildLiveUtxo(
            dbDir,
            /* tablesFile= */ null,
            0,
            genesisFile,
            Optional.of(injection),
            /* basePoint= */ null,
            GENESIS);
    try {
      assertEquals(1, stores.rawUtxo().size(), "the UTxO span sees the sidecar funds");
    } finally {
      stores.rawUtxo().close();
    }

    LedgerState ls = new LedgerState();
    GenesisStakeDistribution.seedInto(ls, injection);
    GenesisStakeDistribution.seedRewards(ls, injection, MAX_SUPPLY, REWARD_PARAMS, 0L);
    assertEquals(
        MAX_SUPPLY - BASE_OUTPUT,
        ls.pots().orElseThrow().reserves(),
        "the tracker span sees the same sidecar funds");
  }
}
