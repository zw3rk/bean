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

import com.zw3rk.bean.consensus.GenesisVrfReplay;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosVrf;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Verify the VRF leadership of the <b>pre-Alonzo TPraos eras</b> — Shelley, Allegra, Mary — from
 * genesis, on the real <b>preprod</b> ImmutableDB (genesis-sync M8.6–M8.8). Preview's chain begins
 * at Alonzo and so has none of these eras; preprod (Byron→Conway) does. Their consensus is the same
 * two-seed TPraos VRF as Alonzo, so bean's {@link GenesisVrfReplay} verifies them against the
 * preprod Shelley initial nonce η₀ = {@code Blake2b256(raw preprod shelley-genesis bytes)}.
 *
 * <p>preprod is a <b>Byron-prefix</b> network, so the slot↔epoch mapping is non-uniform (4 Byron
 * epochs of 21600 slots, then Shelley epochs of 432000) — {@link EpochSchedule#forMagic}(1)
 * supplies it. Byron blocks (arm &lt; 2) are skipped: Byron is OBFT and contributes nothing to the
 * Shelley nonce (η₀ seeds the first Shelley epoch directly); the first Shelley block carries its
 * own prev-hash, which is all the nonce chain needs across the boundary.
 *
 * <p>Opt-in: skipped unless {@code -Dcardano.bean.preprod.immutable=<dir>} resolves (the only
 * operator resource — a synced preprod DB, e.g. from {@code make snapshot-mithril-client
 * NET=preprod} or a full Mithril {@code cardano-db} download). The preprod shelley-genesis is
 * <b>vendored</b> as a test resource (it pins η₀ = {@code 162d29c4…}). {@code
 * -Dcardano.bean.preprod.vrf.chunks=N} bounds the window (default 64 — Shelley chunks 4–23, Allegra
 * 24–43, Mary 44–63). Verified live: all Shelley/Allegra/Mary block VRFs verify from genesis.
 */
final class PreprodGenesisVrfIT {

  @Test
  void verifiesShelleyAllegraMaryVrfFromGenesis() throws IOException {
    Path immutable = Path.of(System.getProperty("cardano.bean.preprod.immutable", "/nonexistent"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "preprod immutable DB not present (set -Dcardano.bean.preprod.immutable=<dir>)");

    byte[] genesisBytes;
    try (var in =
        PreprodGenesisVrfIT.class.getResourceAsStream("/genesis/preprod-shelley-genesis.json")) {
      if (in == null) {
        throw new IllegalStateException("vendored preprod shelley-genesis not found");
      }
      genesisBytes = in.readAllBytes();
    }
    byte[] eta0 = TPraosVrf.initialNonce(genesisBytes);
    ShelleyGenesis genesis = ShelleyGenesis.parse(new String(genesisBytes, StandardCharsets.UTF_8));
    GenesisVrfReplay replay =
        new GenesisVrfReplay(
            eta0, EpochSchedule.forMagic(1), genesis.securityParam(), genesis.activeSlotsCoeff());

    int maxChunks = Integer.getInteger("cardano.bean.preprod.vrf.chunks", 64);
    long shelleyOk = 0;
    long allegraOk = 0;
    long maryOk = 0;
    long otherOk = 0;
    for (int c = 0; c < maxChunks; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      java.util.List<ImmutableChunk.Block> blocks;
      try {
        blocks = ImmutableChunk.blocks(Files.readAllBytes(chunk));
      } catch (RuntimeException byronChunk) {
        continue; // a Byron-era chunk the segwit reader can't iterate — Byron is skipped anyway
      }
      for (ImmutableChunk.Block b : blocks) {
        if (b.eraTag() < 2) {
          continue; // Byron (OBFT) — no VRF; contributes nothing to the Shelley nonce
        }
        SegwitBlock block = SegwitBlock.decode(b.raw());
        assertTrue(
            replay.verifyAndAdvance(block),
            "VRF must verify from the preprod Shelley η₀ (arm "
                + block.blockArm()
                + ", epoch "
                + replay.currentEpoch()
                + ")");
        switch (block.blockArm()) {
          case 2 -> shelleyOk++;
          case 3 -> allegraOk++;
          case 4 -> maryOk++;
          default -> otherOk++;
        }
      }
    }

    System.out.printf(
        "[preprod-vrf] verified from genesis: Shelley=%d Allegra=%d Mary=%d other=%d (through epoch"
            + " %d)%n",
        shelleyOk, allegraOk, maryOk, otherOk, replay.currentEpoch());
    assertTrue(shelleyOk > 0, "Shelley VRFs verified");
    assertTrue(allegraOk > 0, "Allegra VRFs verified");
    assertTrue(maryOk > 0, "Mary VRFs verified");
  }
}
