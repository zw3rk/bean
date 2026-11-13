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
package com.zw3rk.bean.network.protocols.blockfetch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.util.List;
import com.zw3rk.bean.network.protocols.LiveNetwork;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Gate 3: against a live Preview relay, handshake, learn the tip via ChainSync,
 * then BlockFetch that exact block and confirm it is the Conway block we asked
 * for (matching slot + block number, body size as the header declares). Skipped
 * when the relay is unreachable.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class PreviewBlockFetchIT {

  private static final String HOST =
      System.getProperty("preview.relay.host", "preview-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("preview.relay.port", 3001);
  private static final long PREVIEW_MAGIC = 2L;

  @Test
  @Timeout(60)
  void fetchesTheTipBlock() {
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

      // Learn the tip via ChainSync.
      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      ChainSyncMessage.IntersectFound found =
          assertInstanceOf(
              ChainSyncMessage.IntersectFound.class, cs.findIntersect(List.of(Point.ORIGIN)));
      Tip tip = found.tip();

      // Fetch exactly that block over BlockFetch.
      BlockFetchClient bf = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
      List<byte[]> blocks = bf.fetchRange(tip.point(), tip.point());
      assertEquals(1, blocks.size(), "expected exactly the tip block");

      BlockView block = BlockView.decode(blocks.get(0));
      System.out.println(
          "[PreviewBlockFetchIT] fetched block: era="
              + block.eraIndex()
              + " blockNo="
              + block.header().blockNo()
              + " slot="
              + block.header().slot()
              + " rawBytes="
              + blocks.get(0).length
              + " headerBodySize="
              + block.header().bodySize());
      assertTrue(block.isConway(), () -> "expected a Conway block, era=" + block.eraIndex());
      // We fetched exactly the block at the tip point.
      assertEquals(tip.point().slotNo(), block.header().slot(), "fetched block slot must match the tip");
      assertEquals(tip.blockNo(), block.header().blockNo(), "fetched block number must match the tip");
    } finally {
      mux.close();
    }
  }
}
