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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * ZD97: {@code ChainDerivedCostModels} folded the cost-model {@code update} proposals of
 * phase-2-invalid transactions into its quorum tally; the ledger drops those transactions before
 * the PPUP rule sees them, and {@code GenesisStakingReplay} already excludes them.
 *
 * <p>(+) a valid proposing block enacts the quorum winner's V1 model at the next epoch. (-) the
 * same block with every transaction marked phase-2-invalid enacts nothing.
 */
final class Regression_zd97_cost_model_tally_skips_invalid_tx_updates {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final long UPDATE_BLOCK_SLOT = 86_600L;
  private static final byte[] REAL_D_PPUPDATE = HexFormat.of().parseHex("a10cd81e820001");

  private static final String ALONZO_GENESIS =
      "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150, \"maxCollateralInputs\": 3 }";
  private static final String CONWAY_GENESIS =
      "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
          + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000,"
          + " \"dRepActivity\": 20, \"plutusV3CostModel\": [1, 2, 3] }";

  private static ChainDerivedCostModels fold() throws IOException {
    return ChainDerivedCostModels.fromGenesis(
        resource("/genesis/preview-shelley-genesis.json"),
        resource("/genesis/preview-byron-genesis.json"),
        ALONZO_GENESIS,
        CONWAY_GENESIS,
        "preview",
        /* conwayProtocolMajor */ 9L,
        /* conwaySnapshotPParams */ null);
  }

  private static long[] flatV1(long v) {
    long[] a = new long[166];
    Arrays.fill(a, v);
    return a;
  }

  private static byte[] costModelsPpUpdate(long[] v1) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(18)
        .writeEncoded(new CostModels(Map.of(CostModels.PLUTUS_V1, v1)).encodeCbor())
        .toByteArray();
  }

  /** The real Preview update block with its seven proposals rewritten to the V1 cost model. */
  private static byte[] proposingBlock(long[] v1) throws IOException {
    byte[] ppupdate = costModelsPpUpdate(v1);
    byte[] raw = block("preview-alonzo-block-update.cbor");
    ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
    int replaced = 0;
    int i = 0;
    while (i < raw.length) {
      if (i + REAL_D_PPUPDATE.length <= raw.length
          && Arrays.equals(
              raw, i, i + REAL_D_PPUPDATE.length, REAL_D_PPUPDATE, 0, REAL_D_PPUPDATE.length)) {
        out.writeBytes(ppupdate);
        i += REAL_D_PPUPDATE.length;
        replaced++;
      } else {
        out.write(raw[i++]);
      }
    }
    assertEquals(7, replaced, "fixture: all seven genesis-key ppupdates rewritten");
    return out.toByteArray();
  }

  /** The block with every transaction named by its {@code invalid_transactions} segment. */
  private static byte[] allInvalid(byte[] raw) {
    SegwitBlock decoded = SegwitBlock.decode(raw);
    List<byte[]> segments = decoded.segments();
    int bodies = decoded.transactionBodies().size();
    assertTrue(bodies >= 1, "fixture: at least one update-carrying transaction body");
    CborWriter invalid = new CborWriter().writeArrayHeader(bodies);
    for (int t = 0; t < bodies; t++) {
      invalid.writeUInt(t);
    }
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(decoded.blockArm());
    w.writeArrayHeader(1 + segments.size());
    w.writeEncoded(decoded.header());
    for (int s = 0; s < segments.size(); s++) {
      w.writeEncoded(s == 3 ? invalid.toByteArray() : segments.get(s));
    }
    return w.toByteArray();
  }

  private static java.util.Optional<long[]> v1InEpoch2(byte[] proposing) throws IOException {
    byte[] plain = block("preview-alonzo-block-txs.cbor");
    ChainDerivedCostModels fold = fold();
    long inEpoch2 = PREVIEW.firstSlotOf(2) + 10;
    fold.applyBlock(new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), proposing);
    fold.applyBlock(new LedgerPoint(inEpoch2, new byte[32]), plain);
    return fold.forSlot(inEpoch2).costModels().forLanguage(CostModels.PLUTUS_V1);
  }

  @Test
  void aValidProposalIsEnactedAtTheNextEpoch() throws IOException {
    long[] proposed = flatV1(205_665);
    assertArrayEquals(proposed, v1InEpoch2(proposingBlock(proposed)).orElseThrow());
  }

  @Test
  void aPhase2InvalidProposalIsNotTallied() throws IOException {
    assertTrue(
        v1InEpoch2(allInvalid(proposingBlock(flatV1(205_665)))).isEmpty(),
        "the proposals of phase-2-invalid transactions must not join the quorum tally");
  }

  private static byte[] block(String name) throws IOException {
    return bytes("/block/" + name);
  }

  private static byte[] bytes(String path) throws IOException {
    try (InputStream in =
        Regression_zd97_cost_model_tally_skips_invalid_tx_updates.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + path);
      }
      return in.readAllBytes();
    }
  }

  private static String resource(String path) throws IOException {
    return new String(bytes(path), StandardCharsets.UTF_8);
  }
}
