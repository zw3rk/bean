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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The leadership-settlement frontier uses the network's GENESIS security parameter k, not the undo
 * depth. {@code FullNodeMain.buildLedgerStateTracker} floors the undo depth at 2160 (NDC-B15) and
 * used to hand that floored value to {@code setSecurityParamK}, so on Preview (k = 432, epoch
 * 86400) and magic-164 (k = 108, epoch 21600) the window {@code ceil(3k/f)} became 129600 slots,
 * longer than an epoch: {@code leadershipSettledEpoch()} never reached the next epoch. Upstream
 * ({@code computeStabilityWindow}, ouroboros-consensus 0ce94ef21) uses the genesis k.
 */
final class Regression_settled_frontier_uses_genesis_k {

  /** Folds one empty block at {@code slot} through the production builder; returns the frontier. */
  private static long frontierAfterBlockAt(String resource, String network, long magic, long slot)
      throws Exception {
    String json;
    try (var in = Regression_settled_frontier_uses_genesis_k.class.getResourceAsStream(resource)) {
      assertNotNull(in, resource);
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    ShelleyGenesis genesis = ShelleyGenesis.parse(json);
    LedgerStateTracker tracker =
        FullNodeMain.buildLedgerStateTracker(
            null,
            null,
            network,
            magic,
            Optional.of(genesis),
            ShelleyGenesisInjection.parse(json),
            Optional.empty(),
            java.util.OptionalLong.empty(),
            (int) genesis.securityParam());
    assertNotNull(tracker);
    byte[] header =
        SyntheticConwayChain.header(
            1, slot, new byte[0], 7, SyntheticConwayChain.filled(32, 0x41), 0);
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(0)
            .toByteArray();
    BlockHeader h = BlockView.decode(raw).header();
    tracker.applyBlock(new LedgerPoint(h.slot(), h.headerHash()), raw);
    return tracker.leadershipSettledEpoch();
  }

  @Test
  void previewSettlesIntoNextEpochAtThreeKOverF() throws Exception {
    // k = 432, f = 1/20 => 25920 slots into epoch 0 (epoch length 86400).
    String r = "/genesis/preview-shelley-genesis.json";
    assertEquals(0L, frontierAfterBlockAt(r, "preview", 2L, 25_919L));
    assertEquals(1L, frontierAfterBlockAt(r, "preview", 2L, 25_920L));
  }

  @Test
  void magic164SettlesIntoNextEpochAtThreeKOverF() throws Exception {
    // k = 108, f = 1/20 => 6480 slots into epoch 0 (epoch length 21600).
    String r = "/genesis/leios-164-shelley-genesis.json";
    assertEquals(0L, frontierAfterBlockAt(r, "leios", 164L, 6_479L));
    assertEquals(1L, frontierAfterBlockAt(r, "leios", 164L, 6_480L));
  }
}
