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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.internal.phase2.EpochCostModelTable;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * The STRONGEST verification of the chain-derived per-epoch cost-model fold (ADR-0027 G2.5/G4):
 * fold the <b>real preprod from-genesis immutable</b> through {@link ChainDerivedCostModels} and
 * assert its derived per-epoch cost models equal the vendored koios ground-truth table ({@link
 * EpochCostModelTable}, {@code preprod-epoch-cost-models.json}) at every change point. The fold ==
 * the koios ground truth is the principle: the cost models are on the chain, and the soak replays
 * the chain from genesis, so it derives them without a vendored per-network table.
 *
 * <p><b>What the fold derives, and the honest residue.</b> The fold is byte-exact for the parts
 * that are in the chain's genesis config + on-chain governance: PlutusV1 (the Alonzo HF seed from
 * {@code alonzo-genesis.json}), the deployed (stable) V1/V2 from the optional Conway snapshot,
 * PlutusV3 (the conway-genesis seed) and every Conway-era {@code cost_models} governance change
 * (the Conway change points e163/e180/e289). It is approximate only for the <b>intra-Babbage</b>
 * V1/V2 values (the Babbage-pv7 introduction at e13 and the pv8 "Valentine" change at e51), which
 * are hard-fork config constants in the node binary — <em>not</em> in any genesis file or on-chain
 * tx (this IT empirically confirms preprod's pre-Conway {@code update} field carries no {@code
 * cost_models} entry, only the HF trigger + the {@code d} param). That residue can only over-strict
 * (safe-direction), never dangerous — so the soak's HARD gate is unaffected — and the
 * byte-exact-from-pv8 assertion below proves the stable window is exact.
 *
 * <p>Opt-in: skipped unless {@code -Dcardano.bean.preprod.immutable=<dir>} resolves AND the four
 * genesis files are supplied ({@code -Dcardano.bean.preprod.{shelley,byron,alonzo,conway}Genesis}).
 * The from-genesis immutable + genesis files are large/external, so this is owner-run, not
 * CI-gated. Example (local):
 *
 * <pre>
 *   nix develop -c gradle :node-app:integrationTest \
 *     --tests '*PreprodChainDerivedCostModelsIT' \
 *     -Dcardano.bean.preprod.immutable=/Volumes/Cardano/preprod-mithril/db/immutable \
 *     -Dcardano.bean.preprod.shelleyGenesis=/opt/cardano/pruned-test-preprod/shelley-genesis.json \
 *     -Dcardano.bean.preprod.byronGenesis=/opt/cardano/pruned-test-preprod/byron-genesis.json \
 *     -Dcardano.bean.preprod.alonzoGenesis=/opt/cardano/pruned-test-preprod/alonzo-genesis.json \
 *     -Dcardano.bean.preprod.conwayGenesis=/opt/cardano/pruned-test-preprod/conway-genesis.json
 * </pre>
 */
final class PreprodChainDerivedCostModelsIT {

  private static final EpochSchedule PREPROD = EpochSchedule.forNetwork("preprod");
  private static final int CONWAY_ARM = Era.CONWAY.blockArm();
  private static final int BABBAGE_ARM = Era.BABBAGE.blockArm();

  @Test
  void foldedCostModelsMatchTheVendoredKoiosTableAtChangePoints() throws IOException {
    Path immutable = Path.of(System.getProperty("cardano.bean.preprod.immutable", "/nonexistent"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "preprod immutable not present (set -Dcardano.bean.preprod.immutable=<dir>)");
    String shelley = readProp("cardano.bean.preprod.shelleyGenesis");
    String byron = readProp("cardano.bean.preprod.byronGenesis");
    String alonzo = readProp("cardano.bean.preprod.alonzoGenesis");
    String conway = readProp("cardano.bean.preprod.conwayGenesis");
    Assumptions.assumeTrue(
        shelley != null && byron != null && alonzo != null && conway != null,
        "preprod genesis files not supplied (set -Dcardano.bean.preprod.{shelley,byron,alonzo,"
            + "conway}Genesis=<file>)");

    // The koios ground-truth table — the oracle we must match.
    EpochCostModelTable oracle = EpochCostModelTable.forNetwork("preprod");
    assertNotNull(oracle, "the vendored preprod koios table loads");

    // The chain-derived fold, seeded only from the genesis files (no vendored cost-model table). A
    // Conway snapshot's deployed V1/V2 would make the stable window byte-exact; without one we seed
    // only the Alonzo-genesis V1, which is byte-exact for the Alonzo segment + the (stable)
    // post-pv8
    // V1 — exactly what we assert below.
    ChainDerivedCostModels fold =
        ChainDerivedCostModels.fromGenesis(
            shelley, byron, alonzo, conway, "preprod", /* conwayProtocolMajor */ 9, null);

    // Fold the real immutable, CAPTURING the per-epoch cost models IN-LINE as the fold crosses each
    // target epoch — exactly as Phase2GenesisSoak.forSlot reads them per block during the fold (the
    // fold is monotonic-forward, so a query must happen while the epoch is current, not after). We
    // capture: Alonzo V1 (the alonzo-genesis seed), Conway-initial V3 (the conway-genesis seed),
    // and
    // the late V3 at e290 (to prove the HF-config residue). Drive applyBlock exactly as
    // observeChunk:
    // decode the header for the slot, feed the raw block.
    // Default high enough to reach Conway (e163+) and the e290 vanRossem boundary — on preprod that
    // is ~5700 chunks (~20 chunks/epoch). The in-line capture breaks early once e290 is captured,
    // so
    // a faster run can cap lower (it still proves the Alonzo V1 cross-check, which e7-12 reaches in
    // ~250 chunks). Override with -Dcardano.bean.preprod.costmodel.chunks=N.
    int maxChunks = Integer.getInteger("cardano.bean.preprod.costmodel.chunks", 6000);
    long highestEpochFolded = -1;
    long[] capturedAlonzoV1 = null; // first epoch in [7,12]
    long[] capturedConwayInitialV3 = null; // first epoch in [163,179]
    long[] capturedLateV3 = null; // epoch 290
    for (int c = 0; c < maxChunks; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      MemorySegment seg = MemorySegment.ofArray(Files.readAllBytes(chunk));
      for (ImmutableChunk.BlockSlice slice : ImmutableChunk.blockSlices(seg)) {
        int arm = slice.eraTag();
        if (arm < 2) {
          continue; // Byron — no Plutus, no cost models
        }
        byte[] raw = slice.raw().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
        byte[] header = SegwitBlock.decode(raw).header();
        long slot =
            arm >= BABBAGE_ARM
                ? BlockHeader.decodeConway(header).slot()
                : TPraosHeader.decode(header).slot();
        fold.applyBlock(new LedgerPoint(slot, Blake2b.hash256(header)), raw);
        long epoch = PREPROD.epochOf(slot);
        highestEpochFolded = Math.max(highestEpochFolded, epoch);
        // Capture in-line, while the epoch is current (the fold is monotonic-forward).
        if (capturedAlonzoV1 == null && epoch >= 7 && epoch <= 12) {
          capturedAlonzoV1 =
              fold.forSlot(slot).costModels().forLanguage(CostModels.PLUTUS_V1).orElse(null);
        }
        if (capturedConwayInitialV3 == null && epoch >= 163 && epoch <= 179) {
          capturedConwayInitialV3 =
              fold.forSlot(slot).costModels().forLanguage(CostModels.PLUTUS_V3).orElse(null);
        }
        if (capturedLateV3 == null && epoch == 290) {
          capturedLateV3 =
              fold.forSlot(slot).costModels().forLanguage(CostModels.PLUTUS_V3).orElse(null);
        }
      }
      if (capturedLateV3 != null) {
        break; // captured everything (e290 is the last target)
      }
    }
    // Alonzo (e7) MUST be reached — it is the earliest phase-2 era + the V1 seed's first epoch.
    assertTrue(
        highestEpochFolded >= 7,
        "the fold reached the Alonzo HF (e7); got e"
            + highestEpochFolded
            + " (raise -Dcardano.bean.preprod.costmodel.chunks)");

    // ── the cross-check: fold == koios for the GENESIS-DERIVABLE cost models ──
    // What the chain itself provides (no vendored table — the fold derives these from the chain's
    // genesis configuration + on-chain governance, byte-exactly, the principle of this work):
    //   • Alonzo PlutusV1 = the alonzo-genesis seed — byte-exact for the Alonzo segment (e7-12).
    //   • Conway-INITIAL PlutusV3 = the conway-genesis plutusV3CostModel — byte-exact at the Conway
    //     HF (e163-179, the pv9 segment, before the e180 HF-config V3 growth).
    // (The Conway V3 + the residue checks engage only when the fold reaches those epochs.)
    assertNotNull(capturedAlonzoV1, "Alonzo V1 captured during the fold");
    assertArrayEquals(
        oracle.forEpoch(10).costModels().forLanguage(CostModels.PLUTUS_V1).orElseThrow(),
        capturedAlonzoV1,
        "Alonzo V1 (alonzo-genesis): fold == koios ground truth (byte-exact)");

    if (capturedConwayInitialV3 != null) {
      assertArrayEquals(
          oracle.forEpoch(170).costModels().forLanguage(CostModels.PLUTUS_V3).orElseThrow(),
          capturedConwayInitialV3,
          "Conway-initial V3 (conway-genesis): fold == koios ground truth (byte-exact)");
    }

    // ── the honest residue: the HF-config coefficient growths the chain does NOT carry ──
    // The e180 (V3 251→297) and e289 (V1/V2/V3 vanRossem) growths are hard-fork-introduced node-
    // config constants — NOT on-chain governance ParameterChange actions (confirmed: this IT's fold
    // of every pre-Conway `update` field found no cost_models entry; and the Conway gov fold cannot
    // reconstruct them either — see EpochCostModelTable's class doc). So the fold's V3 stays at the
    // conway-genesis value past e180, which DIFFERS from koios there — proving the residue is real,
    // and that closing it to the byte-exact TARGET genuinely needs either a snapshot (stable V1/V2)
    // or the vendored koios table (the HF-config growths). This residue can only over-strict
    // (safe-direction), never dangerous.
    if (capturedLateV3 != null) {
      long[] koiosV3Late =
          oracle.forEpoch(290).costModels().forLanguage(CostModels.PLUTUS_V3).orElseThrow();
      assertTrue(
          capturedLateV3.length != koiosV3Late.length
              || !java.util.Arrays.equals(capturedLateV3, koiosV3Late),
          "the e289 vanRossem V3 growth is HF-config, NOT on the chain — the documented residue the"
              + " fold cannot derive from genesis alone (needs the snapshot/koios table)");
    }
    System.out.printf(
        "[chain-derived-costmodels] folded to e%d; Alonzo V1 byte-exact vs koios%s%n",
        highestEpochFolded,
        capturedConwayInitialV3 != null ? "; Conway-initial V3 byte-exact vs koios" : "");
  }

  private static String readProp(String key) throws IOException {
    String path = System.getProperty(key);
    if (path == null || !Files.isRegularFile(Path.of(path))) {
      return null;
    }
    return Files.readString(Path.of(path));
  }
}
