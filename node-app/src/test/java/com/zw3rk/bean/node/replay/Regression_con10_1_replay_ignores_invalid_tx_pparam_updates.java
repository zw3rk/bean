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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PParamsScalars;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for CON10-1: {@code GenesisStakingReplay.foldPreConwayUpdates} folded the {@code
 * update} proposals of phase-2-invalid transactions into the pre-Conway quorum tally, while the
 * ledger drops those transactions before the PPUP rule ever sees them.
 *
 * <p>(+) a block whose update-carrying transactions are all valid still adopts the quorum winner.
 * (-) the same block with every transaction marked phase-2-invalid adopts nothing — the invalid
 * proposals never join the tally.
 */
final class Regression_con10_1_replay_ignores_invalid_tx_pparam_updates {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final long UPDATE_BLOCK_SLOT = 86_600L; // Preview epoch 1
  private static final byte[] REAL_D_PPUPDATE = hex("a10cd81e820001");
  private static final byte[] MAX_BLOCK_BODY_90112 = hex("a1021a00016000");
  private static final long GENESIS_MAX_BLOCK_BODY_SIZE = 65_536L;
  private static final long PROPOSED_MAX_BLOCK_BODY_SIZE = 90_112L;

  private static final String ALONZO_GENESIS =
      "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150, \"maxCollateralInputs\": 3 }";
  private static final String CONWAY_GENESIS =
      "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
          + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000, \"dRepActivity\": 20,"
          + " \"plutusV3CostModel\": [1, 2, 3] }";

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s);
  }

  @Test
  void validUpdateTransactionsStillAdoptTheQuorumWinner() throws IOException {
    GenesisStakingReplay replay = replay();
    replay.applyBlock(new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), rewriteUpdate());
    replay.advanceEpochTo(PREVIEW.firstSlotOf(2L));
    assertEquals(
        PROPOSED_MAX_BLOCK_BODY_SIZE,
        servedMaxBlockBodySize(replay),
        "valid update transactions reach the quorum tally as before");
  }

  @Test
  void phase2InvalidTransactionsDoNotJoinTheQuorumTally() throws IOException {
    GenesisStakingReplay replay = replay();
    replay.applyBlock(new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), rewriteUpdateAllInvalid());
    replay.advanceEpochTo(PREVIEW.firstSlotOf(2L));
    assertEquals(
        GENESIS_MAX_BLOCK_BODY_SIZE,
        servedMaxBlockBodySize(replay),
        "proposals of phase-2-invalid transactions must not adopt a pre-Conway update");
  }

  private static GenesisStakingReplay replay() throws IOException {
    GenesisStakingReplay replay =
        new GenesisStakingReplay(new LedgerState(), new GovernanceTracker(), PREVIEW);
    replay.seedGenesis();
    replay.enableSelfContainedRatify(
        ShelleyGenesis.parse(resource("/genesis/preview-shelley-genesis.json")),
        ALONZO_GENESIS,
        CONWAY_GENESIS,
        /* bootstrapEpoch */ -1L,
        /* conwayProtocolMajor */ 9L);
    return replay;
  }

  private static long servedMaxBlockBodySize(GenesisStakingReplay replay) {
    return PParamsScalars.decode(replay.currentPParams()).scalars().get("maxBlockBodySize");
  }

  /** The real Preview update block with its seven proposals rewritten to maxBlockBodySize 90112. */
  private static byte[] rewriteUpdate() throws IOException {
    byte[] raw = resourceBytes("/block/preview-alonzo-block-update.cbor");
    ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
    int replaced = 0;
    int i = 0;
    while (i < raw.length) {
      if (i + REAL_D_PPUPDATE.length <= raw.length
          && Arrays.equals(
              raw, i, i + REAL_D_PPUPDATE.length, REAL_D_PPUPDATE, 0, REAL_D_PPUPDATE.length)) {
        out.writeBytes(MAX_BLOCK_BODY_90112);
        i += REAL_D_PPUPDATE.length;
        replaced++;
      } else {
        out.write(raw[i++]);
      }
    }
    assertEquals(7, replaced, "fixture: all seven genesis-key ppupdates rewritten");
    return out.toByteArray();
  }

  /**
   * The rewritten update block with every transaction marked phase-2-invalid: segment 3 (the {@code
   * invalid_transactions} segment) is replaced by the index of every body, so the PPUP tally must
   * skip them all.
   */
  private static byte[] rewriteUpdateAllInvalid() throws IOException {
    byte[] raw = rewriteUpdate();
    SegwitBlock decoded = SegwitBlock.decode(raw);
    List<byte[]> segments = decoded.segments();
    // The fixture carries all seven genesis-key proposals in a single transaction body.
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

  private static String resource(String path) throws IOException {
    return new String(resourceBytes(path), StandardCharsets.UTF_8);
  }

  private static byte[] resourceBytes(String path) throws IOException {
    try (InputStream in =
        Regression_con10_1_replay_ignores_invalid_tx_pparam_updates.class.getResourceAsStream(
            path)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + path);
      }
      return in.readAllBytes();
    }
  }
}
