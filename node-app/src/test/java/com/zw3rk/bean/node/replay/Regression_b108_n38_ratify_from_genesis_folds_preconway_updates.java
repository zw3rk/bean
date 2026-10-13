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
import org.junit.jupiter.api.Test;

/**
 * Defect N38 (b108): a replay armed from the first boundary ({@code bootstrapEpoch = -1}, as {@link
 * Phase2CostModelTracker} arms it) never recorded the pre-Conway {@code update} proposals, and
 * finalized the served seed at the very first boundary, so the quorum-adopted values never reached
 * the served parameters.
 *
 * <p>Rule: a quorum-backed update voted in epoch {@code e} is installed as {@code curPParams} for
 * {@code e + 1} ({@code Shelley/Rules/Newpp.hs:97} {@code updatePpup}, {@code Shelley/Rules/Epoch}
 * via UPEC), identically at cardano-ledger {@code a8202cd7f3} (upstream-pin) and {@code
 * conway-1.22.1.0} (upstream-relays; same file, line 98). How early the replay was armed does not
 * change which pparams the chain had in force.
 */
final class Regression_b108_n38_ratify_from_genesis_folds_preconway_updates {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final long UPDATE_BLOCK_SLOT = 86_600L; // Preview epoch 1
  private static final byte[] REAL_D_PPUPDATE = HexFormat.of().parseHex("a10cd81e820001");
  private static final byte[] MAX_BLOCK_BODY_90112 = HexFormat.of().parseHex("a1021a00016000");
  private static final long GENESIS_MAX_BLOCK_BODY_SIZE = 65_536L;
  private static final long PROPOSED_MAX_BLOCK_BODY_SIZE = 90_112L;

  private static final String ALONZO_GENESIS =
      "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150, \"maxCollateralInputs\": 3 }";
  private static final String CONWAY_GENESIS =
      "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
          + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000, \"dRepActivity\": 20,"
          + " \"plutusV3CostModel\": [1, 2, 3] }";

  @Test
  void aReplayArmedFromGenesisServesTheQuorumAdoptedUpdate() throws IOException {
    GenesisStakingReplay replay = replay(-1L);
    replay.applyBlock(
        new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), rewriteUpdate(/* votes in */ 1));
    replay.advanceEpochTo(PREVIEW.firstSlotOf(2L));
    assertEquals(
        PROPOSED_MAX_BLOCK_BODY_SIZE,
        servedMaxBlockBodySize(replay),
        "an update voted in epoch 1 is in force from epoch 2, however early the replay is armed");
  }

  @Test
  void aReplayArmedFromGenesisWithoutAnUpdateKeepsTheGenesisValue() throws IOException {
    GenesisStakingReplay replay = replay(-1L);
    replay.advanceEpochTo(PREVIEW.firstSlotOf(2L));
    assertEquals(GENESIS_MAX_BLOCK_BODY_SIZE, servedMaxBlockBodySize(replay));
  }

  @Test
  void aLateWindowUpdateIsNotInForceAnEpochEarlyWhenArmedFromGenesis() throws IOException {
    GenesisStakingReplay replay = replay(-1L);
    replay.applyBlock(
        new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), rewriteUpdate(/* votes in */ 2));
    replay.advanceEpochTo(PREVIEW.firstSlotOf(2L));
    assertEquals(GENESIS_MAX_BLOCK_BODY_SIZE, servedMaxBlockBodySize(replay));
    replay.advanceEpochTo(PREVIEW.firstSlotOf(3L));
    assertEquals(PROPOSED_MAX_BLOCK_BODY_SIZE, servedMaxBlockBodySize(replay));
  }

  private static long servedMaxBlockBodySize(GenesisStakingReplay replay) {
    return PParamsScalars.decode(replay.currentPParams()).scalars().get("maxBlockBodySize");
  }

  private static GenesisStakingReplay replay(long bootstrapEpoch) throws IOException {
    GenesisStakingReplay replay =
        new GenesisStakingReplay(new LedgerState(), new GovernanceTracker(), PREVIEW);
    replay.seedGenesis();
    replay.enableSelfContainedRatify(
        ShelleyGenesis.parse(resource("/genesis/preview-shelley-genesis.json")),
        ALONZO_GENESIS,
        CONWAY_GENESIS,
        bootstrapEpoch,
        /* conwayProtocolMajor */ 9L);
    return replay;
  }

  /** The real Preview update block with its seven proposals rewritten to maxBlockBodySize 90112. */
  private static byte[] rewriteUpdate(int voteEpoch) throws IOException {
    byte[] raw = block("preview-alonzo-block-update.cbor");
    ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
    int replaced = 0;
    int epochAt = -1;
    int i = 0;
    while (i < raw.length) {
      if (i + REAL_D_PPUPDATE.length <= raw.length
          && Arrays.equals(
              raw, i, i + REAL_D_PPUPDATE.length, REAL_D_PPUPDATE, 0, REAL_D_PPUPDATE.length)) {
        out.writeBytes(MAX_BLOCK_BODY_90112);
        i += REAL_D_PPUPDATE.length;
        replaced++;
        epochAt = out.size();
      } else {
        out.write(raw[i++]);
      }
    }
    assertEquals(7, replaced, "fixture: all seven genesis-key ppupdates rewritten");
    byte[] rewritten = out.toByteArray();
    assertEquals(1, rewritten[epochAt], "fixture: the on-chain update votes in epoch 1");
    rewritten[epochAt] = (byte) voteEpoch;
    return rewritten;
  }

  private static byte[] block(String name) throws IOException {
    return resourceBytes("/block/" + name);
  }

  private static String resource(String path) throws IOException {
    return new String(resourceBytes(path), StandardCharsets.UTF_8);
  }

  private static byte[] resourceBytes(String path) throws IOException {
    try (InputStream in =
        Regression_b108_n38_ratify_from_genesis_folds_preconway_updates.class.getResourceAsStream(
            path)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + path);
      }
      return in.readAllBytes();
    }
  }
}
