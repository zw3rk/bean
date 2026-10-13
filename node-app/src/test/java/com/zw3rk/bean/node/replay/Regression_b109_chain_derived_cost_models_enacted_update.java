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
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Q24 / Q25: an enacted pre-Conway {@code cost_models} update stays in force.
 *
 * <p>Haskell rule (identical at the pin a8202cd7f3 and at the relays' conway-1.22.1.0): an adopted
 * update replaces the current pparams for good ({@code Shelley/Rules/Epoch.hs:183} pin / {@code
 * :184} relays, {@code curPParamsEpochStateL .~ pp'}); it is not re-derived from any older source
 * on later blocks. A main-window update that is effective at the fork crosses in {@code
 * futurePParams} ({@code Conway/Translation.hs:172} pin / {@code :169} relays) and the first Conway
 * epoch installs it ({@code Conway/Rules/Epoch.hs:327} pin / {@code :330} relays).
 */
final class Regression_b109_chain_derived_cost_models_enacted_update {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final long UPDATE_BLOCK_SLOT = 86_600L;
  private static final byte[] REAL_D_PPUPDATE = HexFormat.of().parseHex("a10cd81e820001");
  private static final String ALONZO_GENESIS =
      "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150, \"maxCollateralInputs\": 3 }";
  private static final String CONWAY_GENESIS =
      "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
          + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000, \"dRepActivity\": 20,"
          + " \"plutusV3CostModel\": [1, 2, 3] }";

  /** Q24: the winner stays in force on later Babbage blocks (the snapshot is a seed, once). */
  @Test
  void enactedUpdateSurvivesLaterBabbageBlocks() throws IOException {
    long[] proposed = flat(166, 205_665);
    ChainDerivedCostModels fold = fold(snapshot(flat(166, 7), flat(175, 8)));
    fold.applyBlock(new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), update(proposed, 1));
    byte[] babbage = fixture("preview-babbage-block-invalid.cbor");
    long first = PREVIEW.firstSlotOf(2);
    fold.applyBlock(new LedgerPoint(first, new byte[32]), babbage);
    fold.applyBlock(new LedgerPoint(first + 20, new byte[32]), babbage);
    fold.applyBlock(new LedgerPoint(first + 40, new byte[32]), babbage);
    assertArrayEquals(
        proposed,
        fold.forSlot(first + 40).costModels().forLanguage(CostModels.PLUTUS_V1).orElseThrow(),
        "the enacted V1 stays in force, not the snapshot");
  }

  /** Neighbour: with no update the snapshot V1/V2 are served from Babbage on. */
  @Test
  void snapshotServedFromBabbageWhenNoUpdate() throws IOException {
    long[] v1 = flat(166, 7);
    ChainDerivedCostModels fold = fold(snapshot(v1, flat(175, 8)));
    byte[] babbage = fixture("preview-babbage-block-invalid.cbor");
    long first = PREVIEW.firstSlotOf(2);
    fold.applyBlock(new LedgerPoint(first, new byte[32]), babbage);
    fold.applyBlock(new LedgerPoint(first + 20, new byte[32]), babbage);
    assertArrayEquals(
        v1, fold.forSlot(first + 20).costModels().forLanguage(CostModels.PLUTUS_V1).orElseThrow());
  }

  /** Q25: an update effective at the first Conway epoch is carried into the Conway slots. */
  @Test
  void updateEffectiveAtTheForkIsServedInConway() throws IOException {
    long[] proposed = flat(166, 205_665);
    ChainDerivedCostModels fold = fold(null);
    fold.applyBlock(new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), update(proposed, 1));
    long first = PREVIEW.firstSlotOf(2);
    fold.applyBlock(new LedgerPoint(first, new byte[32]), fixture("preview-conway-block.cbor"));
    assertArrayEquals(
        proposed,
        fold.forSlot(first).costModels().forLanguage(CostModels.PLUTUS_V1).orElseThrow(),
        "the V1 model installed at the fork reaches the Conway slots");
  }

  /** Neighbour: Conway slots with no such update serve the tracker params (no V1 here). */
  @Test
  void conwaySlotsWithoutUpdateServeTrackerParams() throws IOException {
    ChainDerivedCostModels fold = fold(null);
    long first = PREVIEW.firstSlotOf(2);
    fold.applyBlock(new LedgerPoint(first, new byte[32]), fixture("preview-conway-block.cbor"));
    assertEquals(
        true, fold.forSlot(first).costModels().forLanguage(CostModels.PLUTUS_V1).isEmpty());
  }

  /** An update effective after the fork is dropped (HFK-45), not served. */
  @Test
  void updateEffectiveAfterTheForkIsNotServed() throws IOException {
    ChainDerivedCostModels fold = fold(null);
    fold.applyBlock(
        new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), update(flat(166, 205_665), 2));
    byte[] conway = fixture("preview-conway-block.cbor");
    fold.applyBlock(new LedgerPoint(PREVIEW.firstSlotOf(2), new byte[32]), conway);
    long later = PREVIEW.firstSlotOf(3) + 5;
    fold.applyBlock(new LedgerPoint(later, new byte[32]), conway);
    assertEquals(
        true, fold.forSlot(later).costModels().forLanguage(CostModels.PLUTUS_V1).isEmpty());
  }

  /**
   * Governance wins when the tracker vector differs from the snapshot: Conway {@code Enact.hs:91}
   * ({@code applyPPUpdates}) serves the governance-enacted vector, not the pre-Conway update.
   */
  @Test
  void governanceVectorDifferingFromSnapshotBeatsTheUpdate() throws IOException {
    long[] proposed = flat(166, 205_665);
    long[] snap = flat(166, 7);
    long[] gov = flat(166, 99);
    ChainDerivedCostModels fold = fold(snapshot(snap, flat(175, 8)));
    fold.applyBlock(new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), update(proposed, 1));
    long first = PREVIEW.firstSlotOf(2);
    fold.applyBlock(new LedgerPoint(first, new byte[32]), fixture("preview-conway-block.cbor"));
    long[] served =
        fold.withEnactedUpdates(
                ChainDerivedCostModels.paramsForCostModels(Map.of(CostModels.PLUTUS_V1, gov)))
            .costModels()
            .forLanguage(CostModels.PLUTUS_V1)
            .orElseThrow();
    assertArrayEquals(gov, served, "a governance vector that differs from the snapshot wins");
    long[] seeded =
        fold.withEnactedUpdates(
                ChainDerivedCostModels.paramsForCostModels(Map.of(CostModels.PLUTUS_V1, snap)))
            .costModels()
            .forLanguage(CostModels.PLUTUS_V1)
            .orElseThrow();
    assertArrayEquals(proposed, seeded, "the snapshot-valued tracker vector takes the update");
  }

  // ── harness ──

  private static ChainDerivedCostModels fold(byte[] snapshotPParams) throws IOException {
    return ChainDerivedCostModels.fromGenesis(
        resource("/genesis/preview-shelley-genesis.json"),
        resource("/genesis/preview-byron-genesis.json"),
        ALONZO_GENESIS,
        CONWAY_GENESIS,
        "preview",
        9L,
        snapshotPParams);
  }

  private static byte[] snapshot(long[] v1, long[] v2) {
    byte[] upd =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(18)
            .writeEncoded(
                new CostModels(Map.of(CostModels.PLUTUS_V1, v1, CostModels.PLUTUS_V2, v2))
                    .encodeCbor())
            .toByteArray();
    return Enact.applyParameterChange(ConwayProtocolParams.pparams(), upd);
  }

  private static byte[] update(long[] v1, int voteEpoch) throws IOException {
    byte[] ppupdate =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(18)
            .writeEncoded(new CostModels(Map.of(CostModels.PLUTUS_V1, v1)).encodeCbor())
            .toByteArray();
    byte[] raw = fixture("preview-alonzo-block-update.cbor");
    ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
    int replaced = 0;
    int epochAt = -1;
    int i = 0;
    while (i < raw.length) {
      if (i + REAL_D_PPUPDATE.length <= raw.length
          && Arrays.equals(
              raw, i, i + REAL_D_PPUPDATE.length, REAL_D_PPUPDATE, 0, REAL_D_PPUPDATE.length)) {
        out.writeBytes(ppupdate);
        i += REAL_D_PPUPDATE.length;
        replaced++;
        epochAt = out.size();
      } else {
        out.write(raw[i++]);
      }
    }
    assertEquals(7, replaced);
    byte[] block = out.toByteArray();
    block[epochAt] = (byte) voteEpoch;
    return block;
  }

  private static long[] flat(int n, long v) {
    long[] a = new long[n];
    Arrays.fill(a, v);
    return a;
  }

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in =
        Regression_b109_chain_derived_cost_models_enacted_update.class.getResourceAsStream(
            "/block/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + name);
      }
      return in.readAllBytes();
    }
  }

  private static String resource(String path) throws IOException {
    try (InputStream in =
        Regression_b109_chain_derived_cost_models_enacted_update.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
