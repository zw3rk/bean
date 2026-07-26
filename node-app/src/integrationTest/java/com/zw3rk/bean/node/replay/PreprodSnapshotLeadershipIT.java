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

import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * HE-A4 σ-threshold (#57) — leadership <b>accept</b> check over the real <b>d == 0</b> (stake
 * lottery) window, the stake half of {@link GenesisLeadership}. For a fully-decentralised epoch
 * every block is won by the stake VRF lottery: the issuer's leader value must clear its relative-
 * stake threshold. This drives {@link GenesisLeadership#leads} (stake branch) over the real Conway
 * blocks of a snapshot's epoch, with σ taken from that snapshot's leadership pool distribution —
 * the distribution whose from-genesis correctness the RATIFY cert already proved byte-for-byte vs a
 * node oracle, so it is reused here rather than re-folded. The settled chain is the accept oracle:
 * {@code leads == false} on a canonical block is a false-reject. Complements the overlay-half IT
 * ({@code PreviewGenesisLeadershipIT}) and the synthetic unit test; together they exercise both
 * branches of the decision core against the real chain.
 *
 * <p>Opt-in: skipped unless {@code -Dcardano.bean.preprod.snapshot=<dir with state>} and {@code
 * -Dcardano.bean.preprod.immutable=<dir>} resolve. The preprod shelley-genesis is vendored.
 */
final class PreprodSnapshotLeadershipIT {

  private static final Ratio F = Ratio.of(1, 20); // preprod active-slot coefficient (0.05)
  private static final HexFormat HEX = HexFormat.of();

  @Test
  void everyDZeroBlockClearsItsStakeThreshold() throws Exception {
    Path snapDir = Path.of(System.getProperty("cardano.bean.preprod.snapshot", "/nonexistent"));
    Path immutable =
        Path.of(System.getProperty("cardano.bean.preprod.immutable", "/nonexistent"));
    Path stateFile = Files.isDirectory(snapDir) ? snapDir.resolve("state") : snapDir;
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile),
        "snapshot state not present (set -Dcardano.bean.preprod.snapshot=<dir with state>)");
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "immutable DB not present (set -Dcardano.bean.preprod.immutable=<dir>)");

    byte[] state = Files.readAllBytes(stateFile);
    long epoch = SnapshotLoader.loadEpoch(state);
    long snapSlot = SnapshotLoader.loadChainPoint(state).slot();
    PoolDistribution pd = SnapshotLoader.loadPoolDistr(state);
    // poolId(hex) → σ (relative active stake) for the snapshot's leadership epoch.
    Map<String, Ratio> sigma = new HashMap<>();
    for (PoolDistribution.PoolStake p : pd.pools()) {
      sigma.put(HEX.formatHex(p.poolId()), Ratio.of(p.stakeNumerator(), p.stakeDenominator()));
    }
    Assumptions.assumeTrue(!sigma.isEmpty(), "snapshot carries a non-empty pool distribution");

    byte[] genesisBytes;
    try (var in =
        PreprodSnapshotLeadershipIT.class.getResourceAsStream(
            "/genesis/preprod-shelley-genesis.json")) {
      Assumptions.assumeTrue(in != null, "vendored preprod shelley-genesis present");
      genesisBytes = in.readAllBytes();
    }
    ShelleyGenesis genesis =
        ShelleyGenesis.parse(new String(genesisBytes, StandardCharsets.UTF_8));

    EpochSchedule epochs = EpochSchedule.forMagic(1); // preprod (Byron-prefix aware)
    long nextEpochStart = epochs.firstSlotOf(epoch + 1);

    // Read forward from the chunk holding the snapshot point; only blocks of the snapshot's own
    // (d == 0) epoch, after the snapshot point, use this snapshot's leadership distribution.
    long chunkSlots = 21600;
    int startChunk = (int) Math.max(0, snapSlot / chunkSlots - 1);
    long checked = 0;
    long missingIssuer = 0;
    for (int c = startChunk; c < startChunk + 16; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        if (b.eraTag() < 6) {
          continue; // only Conway (Praos) blocks here
        }
        SegwitBlock block = SegwitBlock.decode(b.raw());
        PraosHeader header = PraosHeader.decode(block.header());
        long slot = header.slot();
        if (slot <= snapSlot || slot >= nextEpochStart) {
          continue; // outside the snapshot's epoch tail
        }
        String issuer = HEX.formatHex(BlockHeader.issuerPoolId(block.header()));
        Ratio s = sigma.get(issuer);
        if (s == null) {
          missingIssuer++; // issuer absent from the leadership distribution — diagnostic, not a reject
          continue;
        }
        BigInteger leaderValue = LeaderElection.leaderValue(header.vrfResult().output());
        assertTrue(
            GenesisLeadership.leads(slot, issuer, leaderValue, s, F, 0.0, genesis),
            "d==0 block at slot " + slot + " (pool " + issuer + ") must clear its stake threshold");
        checked++;
      }
    }

    System.out.printf(
        "[genesis-leadership] d==0 stake-lottery blocks accepted: %d (epoch %d; %d issuer(s) absent"
            + " from the leadership distribution, skipped)%n",
        checked, epoch, missingIssuer);
    assertTrue(checked > 0, "validated at least one d==0 stake-lottery block against the snapshot σ");
  }
}
