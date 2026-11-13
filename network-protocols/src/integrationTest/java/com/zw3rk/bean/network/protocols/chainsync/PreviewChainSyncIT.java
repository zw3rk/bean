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
package com.zw3rk.bean.network.protocols.chainsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.util.List;
import com.zw3rk.bean.network.protocols.LiveNetwork;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Gate 2: against a live Preview relay, handshake, learn the chain tip via
 * ChainSync, position the cursor at the tip, and sync the next header — decoding
 * a real Conway header's era/blockNo/slot. Skipped when the relay is unreachable.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class PreviewChainSyncIT {

  private static final String HOST =
      System.getProperty("preview.relay.host", "preview-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("preview.relay.port", 3001);
  private static final long PREVIEW_MAGIC = 2L;

  @Test
  @Timeout(120)
  void learnsTipAndSyncsAHeader() {
    Mux mux;
    try {
      mux = Mux.connectTcp(HOST, PORT, 10_000);
    } catch (RuntimeException unreachable) {
      Assumptions.abort("Preview relay unreachable: " + unreachable.getMessage());
      return;
    }
    try {
      HandshakeResult hs = HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), PREVIEW_MAGIC);
      assertInstanceOf(HandshakeResult.Accepted.class, hs, () -> "handshake refused: " + hs);

      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));

      // 1. Intersect at origin: always found, and tells us the relay's tip.
      ChainSyncMessage atOrigin = cs.findIntersect(List.of(Point.ORIGIN));
      ChainSyncMessage.IntersectFound found =
          assertInstanceOf(ChainSyncMessage.IntersectFound.class, atOrigin, () -> "origin not found: " + atOrigin);
      Tip tip = found.tip();
      System.out.println("[PreviewChainSyncIT] tip = " + tip);
      assertTrue(tip.blockNo() > 0, "tip block number should be positive");
      assertTrue(tip.point().slotNo() > 0, "tip slot should be positive");
      assertEquals(32, tip.point().hash().length, "tip hash should be 32 bytes");

      // 2. Position the cursor at the tip.
      ChainSyncMessage atTip = cs.findIntersect(List.of(tip.point()));
      ChainSyncMessage.IntersectFound foundTip =
          assertInstanceOf(ChainSyncMessage.IntersectFound.class, atTip, () -> "tip not found: " + atTip);
      assertEquals(tip.point(), foundTip.point());

      // 3. The first requestNext after an intersection always rolls us back to
      //    that point (chain-sync positions the cursor via a RollBackward).
      ChainSyncMessage rewind = cs.requestNext();
      ChainSyncMessage.RollBackward rolledBack =
          assertInstanceOf(
              ChainSyncMessage.RollBackward.class, rewind, () -> "expected initial RollBackward, got " + rewind);
      assertEquals(tip.point(), rolledBack.point());

      // 4. Now sync forward; the next block may need a short wait (~20s).
      ChainSyncMessage update = cs.requestNext();
      ChainSyncMessage.RollForward rollForward =
          assertInstanceOf(ChainSyncMessage.RollForward.class, update, () -> "expected RollForward, got " + update);
      BlockHeader header = BlockHeader.decode(rollForward.header());
      System.out.println(
          "[PreviewChainSyncIT] synced header: era="
              + header.eraIndex()
              + " blockNo="
              + header.blockNo()
              + " slot="
              + header.slot()
              + " bodySize="
              + header.bodySize());
      assertTrue(header.isConway(), () -> "expected Conway header at the tip, era=" + header.eraIndex());
      assertEquals(tip.blockNo() + 1, header.blockNo(), "synced header should be the block after the tip");
      assertTrue(header.slot() > tip.point().slotNo(), "synced header slot should be past the tip");
    } finally {
      mux.close();
    }
  }
}
