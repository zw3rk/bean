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
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.GenesisUtxo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * The from-genesis validating replay across the <b>Byron→Shelley boundary</b> on real mainnet
 * (genesis-sync goal #5): seed the engine with the Byron AVVM genesis UTxO, replay the whole Byron
 * era and into Shelley through one {@link MultiEraReplay}, and confirm the UTxO carries across the
 * era boundary — a Shelley transaction can spend a Byron-era output.
 *
 * <p>Assertions: <b>zero dangling inputs</b> through the entire replay (the genesis-seeded UTxO
 * swallows every Byron input and every Shelley input that resolves), and for the segwit (Shelley)
 * transactions <b>zero witness violations and zero conservation violations</b>. Reaching Shelley
 * with no dangling proves the Byron tx ids produced by {@link MultiEraReplay#applyBlock} are
 * exactly the ones Shelley spends — the eras share the {@code (txId, index)} UTxO.
 *
 * <p>Opt-in: needs {@code -Dcardano.bean.mainnet.immutable=<dir>} + {@code
 * -Dcardano.bean.mainnet.byron.genesis=<file>}; run with {@code -Dcardano.bean.test.maxHeap=8g}.
 * {@code -Dcardano.bean.mainnet.genesis.chunks=N} bounds the scan (default 216 — Byron is 0–207).
 */
final class GenesisToShelleyReplayIT {

  private static final long MAINNET_KEY_DEPOSIT = 2_000_000L;

  @Test
  void replaysFromGenesisAcrossTheByronShelleyBoundary() throws IOException {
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
    MultiEraReplay replay = new MultiEraReplay(MAINNET_KEY_DEPOSIT);
    int seeded = 0;
    for (GenesisUtxo.Entry e : GenesisUtxo.fromByronGenesis(genesis)) {
      replay.seedOutput(e.txId(), e.outputIndex(), e.lovelace());
      seeded++;
    }
    assertTrue(seeded > 0, "the mainnet AVVM genesis UTxO must seed outputs");

    int maxChunks = Integer.getInteger("cardano.bean.mainnet.genesis.chunks", 216);
    boolean reachedShelley = false;
    for (int c = 0; c < maxChunks; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      for (ImmutableChunk.Block blk : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        if (blk.eraTag() >= 2) {
          reachedShelley = true;
        }
        replay.applyBlock(blk.raw());
      }
    }

    System.out.printf(
        "[genesis->shelley] seeded=%d byronTx=%d segwitTx=%d conservationChecked=%d dangling=%d"
            + " witnessViolations=%d conservationViolations=%d reachedShelley=%b%n",
        seeded,
        replay.byronTxApplied(),
        replay.txApplied(),
        replay.conservationChecked(),
        replay.danglingInputs(),
        replay.witnessViolations(),
        replay.conservationViolations(),
        reachedShelley);

    assertTrue(replay.byronTxApplied() > 0, "Byron transactions must be replayed");
    assertTrue(reachedShelley, "the replay must reach the Shelley era");
    assertTrue(replay.txApplied() > 0, "Shelley transactions must be applied");
    assertEquals(0, replay.danglingInputs(), "no input may dangle across the from-genesis replay");
    assertEquals(0, replay.witnessViolations(), "every Shelley vkey witness must verify");
    assertEquals(0, replay.conservationViolations(), "every resolvable Shelley tx must conserve");
  }
}
