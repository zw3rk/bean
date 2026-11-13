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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
import java.util.HexFormat;
import java.util.List;
import com.zw3rk.bean.network.protocols.LiveNetwork;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Verifies our block/header hashing against live consensus data: the recomputed
 * header hash must equal the chain-sync Point hash the relay uses to identify
 * the block, and the recomputed body hash must equal the header's declared
 * {@code block_body_hash}. This is the M2 "we correctly understand the block"
 * checkpoint. Skipped when the relay is unreachable.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class PreviewBlockHashIT {

  private static final String HOST =
      System.getProperty("preview.relay.host", "preview-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("preview.relay.port", 3001);
  private static final long PREVIEW_MAGIC = 2L;

  @Test
  @Timeout(60)
  void headerAndBodyHashesMatchTheRelay() {
    Mux mux;
    try {
      mux = Mux.connectTcp(HOST, PORT, 10_000);
    } catch (RuntimeException unreachable) {
      Assumptions.abort("Preview relay unreachable: " + unreachable.getMessage());
      return;
    }
    try {
      assertInstanceOf(
          HandshakeResult.Accepted.class,
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), PREVIEW_MAGIC));

      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      ChainSyncMessage.IntersectFound found =
          assertInstanceOf(
              ChainSyncMessage.IntersectFound.class, cs.findIntersect(List.of(Point.ORIGIN)));
      Tip tip = found.tip();

      List<byte[]> blocks =
          new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH))
              .fetchRange(tip.point(), tip.point());
      assertEquals(1, blocks.size());

      BlockView block = BlockView.decode(blocks.get(0));
      assertTrue(block.isConway(), () -> "expected Conway block, era=" + block.eraIndex());

      HexFormat hexFormat = HexFormat.of();
      System.out.println(
          "[PreviewBlockHashIT] headerHash="
              + hexFormat.formatHex(block.headerHash())
              + " pointHash="
              + hexFormat.formatHex(tip.point().hash()));
      System.out.println(
          "[PreviewBlockHashIT] computedBodyHash="
              + hexFormat.formatHex(block.computedBodyHash())
              + " headerBodyHash="
              + hexFormat.formatHex(block.header().bodyHash()));

      assertArrayEquals(
          tip.point().hash(),
          block.headerHash(),
          "computed header hash must equal the chain-sync Point hash");
      assertArrayEquals(
          block.header().bodyHash(),
          block.computedBodyHash(),
          "recomputed body hash must equal the header's block_body_hash");
    } finally {
      mux.close();
    }
  }
}
