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

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * HE-A4 σ-threshold (#57) — leadership <b>accept</b> check over the real <b>d == 1</b> window, the
 * overlay (BFT) half of {@link GenesisLeadership}. Preview's first epoch runs fully federated
 * ({@code decentralisationParam == 1}), so <em>every</em> block is an overlay block whose issuer must
 * be the genesis delegate the overlay schedule assigns to its slot — no stake lottery, no staking
 * replay needed. The settled chain is the accept oracle: {@code leads == false} on a canonical block
 * is a false-reject. This validates the composed decision core ({@link GenesisLeadership#leads})
 * against real chain blocks, complementing the synthetic unit test.
 *
 * <p>Scope: the {@code d == 1} epoch only (d falls below 1 at later epoch boundaries via pre-Conway
 * pparam updates; the {@code 0 < d < 1} exact-rational split and the {@code d == 0} stake-lottery
 * window — which needs the from-genesis staking distribution — are the remaining increments). Opt-in:
 * skipped unless {@code -Dcardano.bean.preview.immutable=<dir>} resolves; the preview shelley-genesis
 * is read from {@code config/preview/shelley-genesis.json} (or {@code -Dcardano.bean.preview.shelley}).
 */
final class PreviewGenesisLeadershipIT {

  // Preview active-slot coefficient (0.05 = 1/20); unused on the overlay path but required by leads().
  private static final Ratio F = Ratio.of(1, 20);

  @Test
  void everyDOneBlockIsLedByItsScheduledOverlayDelegate() throws Exception {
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

    ShelleyGenesis genesis =
        ShelleyGenesis.parse(Files.readString(shelley, StandardCharsets.UTF_8));
    // This IT is meaningful only while d == 1 (every slot overlay). Bail clearly otherwise.
    Assumptions.assumeTrue(
        genesis.decentralisationParam() == 1.0,
        "preview genesis d != 1 — the d==1 overlay window assumption no longer holds");
    long epochLength = genesis.epochLength();

    long checked = 0;
    int maxChunks = Integer.getInteger("cardano.bean.preview.leadership.chunks", 8);
    outer:
    for (int c = 0; c < maxChunks; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        SegwitBlock block = SegwitBlock.decode(b.raw());
        // Preview begins at Alonzo (TPraos): the issuer cold key is in the TPraos header.
        TPraosHeader header = TPraosHeader.decode(block.header());
        long slot = header.slot();
        if (slot >= epochLength) {
          break outer; // past the first (d == 1) epoch — stop before d falls below 1
        }
        String issuer = OverlayLeadership.issuerKeyHash(header.issuerVkey());
        // Overlay path: σ / leaderValue are ignored; the issuer must be the scheduled delegate.
        assertTrue(
            GenesisLeadership.leads(slot, issuer, BigInteger.ZERO, Ratio.ZERO, F, genesis),
            "d==1 block at slot " + slot + " must be led by its scheduled overlay delegate");
        checked++;
      }
    }

    System.out.printf("[genesis-leadership] d==1 overlay blocks accepted: %d (0 false-rejects)%n",
        checked);
    assertTrue(checked > 0, "validated at least one d==1 overlay block from genesis");
  }
}
