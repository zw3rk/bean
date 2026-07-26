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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.EpochBoundaries;
import com.zw3rk.bean.consensus.GenesisVrfReplay;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosVrf;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Verify <em>every</em> block's VRF leadership certificate <b>from genesis</b> over the real
 * Preview ImmutableDB (genesis-sync M8.2), reconstructing the epoch nonce with {@link
 * GenesisVrfReplay}. The chain's initial nonce η₀ = {@code Blake2b256(raw shelley-genesis bytes)};
 * from it the replay reconstructs each epoch's nonce and checks the VRF of each block (TPraos
 * two-seed for Alonzo, Praos single for Babbage→Conway) against it, crossing the TPraos→Praos
 * boundary.
 *
 * <p>Opt-in (operator resources): skipped unless {@code -Dcardano.bean.preview.immutable=<dir>} and
 * {@code -Dcardano.bean.preview.shelley=<shelley-genesis.json>} both resolve. {@code
 * -Dcardano.bean.preview.vrf.chunks=N} bounds the window (default 120 — ~26k blocks, enough to span
 * several epoch boundaries and cross from Alonzo into Babbage, exercising both VRF kinds and the
 * era-dependent freeze window).
 *
 * <p><b>Verified over the whole chain.</b> With {@code chunks=26488} (the full local Preview DB)
 * this verifies all <b>4,367,141</b> block VRFs from genesis — 13,012 TPraos (Alonzo) + 4,354,129
 * Praos (Babbage→Conway), across the TPraos→Praos boundary and the Babbage→Conway freeze-window
 * change (3k/f → 4k/f) — with zero failures.
 */
final class PreviewGenesisVrfIT {

  @Test
  void verifiesEveryBlockVrfFromGenesis() throws IOException {
    Path immutable =
        Path.of(System.getProperty("cardano.bean.preview.immutable", "db/preview/db/immutable"));
    Path shelley =
        Path.of(
            System.getProperty(
                "cardano.bean.preview.shelley", "config/preview/shelley-genesis.json"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "immutable DB not present: " + immutable + " (set -Dcardano.bean.preview.immutable=<dir>)");
    Assumptions.assumeTrue(
        Files.isRegularFile(shelley),
        "shelley-genesis not present: " + shelley + " (set -Dcardano.bean.preview.shelley=<file>)");

    byte[] genesisBytes = Files.readAllBytes(shelley);
    byte[] eta0 = TPraosVrf.initialNonce(genesisBytes); // η₀ = Blake2b256(raw genesis bytes)
    ShelleyGenesis genesis = ShelleyGenesis.parse(new String(genesisBytes, StandardCharsets.UTF_8));
    GenesisVrfReplay replay =
        new GenesisVrfReplay(
            eta0,
            EpochBoundaries.uniform(genesis.epochLength()),
            genesis.securityParam(),
            genesis.activeSlotsCoeff());

    int maxChunks = Integer.getInteger("cardano.bean.preview.vrf.chunks", 120);
    long tpraos = 0;
    long praos = 0;
    int chunksRead = 0;
    for (int c = 0; c < maxChunks; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        SegwitBlock block = SegwitBlock.decode(b.raw());
        boolean ok = replay.verifyAndAdvance(block);
        assertTrue(
            ok,
            "VRF must verify from the reconstructed genesis nonce (blockArm "
                + block.blockArm()
                + ", epoch "
                + replay.currentEpoch()
                + ")");
        if (block.blockArm() <= 5) {
          tpraos++;
        } else {
          praos++;
        }
      }
      chunksRead++;
    }
    Assumptions.assumeTrue(chunksRead > 0, "no chunk files read under " + immutable);

    System.out.printf(
        "[genesis-vrf] verified %d block VRFs from genesis over %d chunks "
            + "(%d TPraos + %d Praos), through epoch %d%n",
        tpraos + praos, chunksRead, tpraos, praos, replay.currentEpoch());
    assertTrue(tpraos > 0, "the window includes Alonzo (TPraos) blocks from genesis");
    assertTrue(praos > 0, "the window crosses into Babbage (Praos) — both VRF kinds exercised");
  }
}
