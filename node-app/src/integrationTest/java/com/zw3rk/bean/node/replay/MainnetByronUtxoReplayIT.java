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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.byron.ByronUtxoReplay;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.GenesisUtxo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Replay the real <b>mainnet</b> Byron UTxO from genesis (genesis-sync M8.5, ledger). Seeds {@link
 * ByronUtxoReplay} with the mainnet genesis UTxO derived by {@link GenesisUtxo#fromByronGenesis}
 * (the 14,505 AVVM redeem outputs — mainnet has no {@code nonAvvmBalances}), then folds every Byron
 * transaction in the Byron-era immutable chunks, consuming inputs and producing outputs.
 *
 * <p>The assertion is the structural ledger invariant that pins both the AVVM genesis derivation
 * and the Byron tx decode: <b>zero dangling inputs</b>. Every spent input must resolve to either a
 * prior tx's output or a genesis AVVM output — a single mis-derived genesis tx id, or a mis-decoded
 * input/txid, would surface immediately as a dangling input on the first tx that spends it.
 *
 * <p>Opt-in: skipped unless both {@code -Dcardano.bean.mainnet.immutable=<dir>} (a synced mainnet
 * ImmutableDB) and {@code -Dcardano.bean.mainnet.byron.genesis=<file>} (the mainnet
 * byron-genesis.json) resolve. {@code -Dcardano.bean.mainnet.byron.chunks=N} bounds the scan
 * (default 208 — mainnet's Byron era is chunks 0–207). Verified: chunks 0–80, 811,102 txs, zero
 * dangling.
 */
final class MainnetByronUtxoReplayIT {

  @Test
  void replaysMainnetByronUtxoFromGenesisWithNoDanglingInputs() throws IOException {
    Path immutable = Path.of(System.getProperty("cardano.bean.mainnet.immutable", "/nonexistent"));
    Path genesisPath =
        Path.of(System.getProperty("cardano.bean.mainnet.byron.genesis", "/nonexistent"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "mainnet immutable DB not present (set -Dcardano.bean.mainnet.immutable=<dir>)");
    Assumptions.assumeTrue(
        Files.isRegularFile(genesisPath),
        "mainnet byron-genesis not present (set -Dcardano.bean.mainnet.byron.genesis=<file>)");

    ByronGenesis genesis =
        ByronGenesis.parse(new String(Files.readAllBytes(genesisPath), StandardCharsets.UTF_8));
    ByronUtxoReplay replay = new ByronUtxoReplay();
    int seeded = 0;
    for (GenesisUtxo.Entry e : GenesisUtxo.fromByronGenesis(genesis)) {
      replay.seedOutput(e.txId(), e.outputIndex(), e.lovelace());
      seeded++;
    }
    assertTrue(seeded > 0, "the mainnet genesis UTxO (AVVM) must seed at least one output");

    int maxChunks = Integer.getInteger("cardano.bean.mainnet.byron.chunks", 208);
    long dangling = 0;
    boolean reachedShelley = false;
    for (int c = 0; c < maxChunks && !reachedShelley; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      byte[] chunkBytes = Files.readAllBytes(chunk);
      for (ImmutableChunk.Block raw : ImmutableChunk.blocks(chunkBytes)) {
        if (raw.eraTag() > 1) {
          reachedShelley = true; // arm ≥ 2 — past Byron
          break;
        }
        dangling += replay.applyBlock(raw.raw());
      }
    }

    System.out.printf(
        "[mainnet-byron] seeded %d AVVM genesis outputs; replayed %d txs; dangling=%d;"
            + " liveUtxo=%d; fees=%d%n",
        seeded, replay.txCount(), dangling, replay.utxoSize(), replay.totalFees());
    assertTrue(replay.txCount() > 0, "at least one Byron transaction must be replayed");
    assertEquals(0, dangling, "every spent input must resolve to a prior or genesis output");
  }
}
