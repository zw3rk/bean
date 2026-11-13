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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import java.util.List;
import com.zw3rk.bean.node.LiveNetwork;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Live decode of a Leios-testnet <b>Ranking Block</b> body. Follows to the tip, fetches an RB, and
 * decodes it with {@link DijkstraBlock} — asserting it is a Dijkstra-arm 6-segment block whose
 * recomputed {@code block_body_hash} matches the header (so the four Conway segments + two Leios
 * segments are all understood), and reporting whether it announces/certifies an EB. The durable
 * regression for this decode is {@code DijkstraBlockTest} (a captured golden block); this IT proves
 * it still holds against the moving testnet. Opt-in; skipped if unreachable.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class LeiosRankingBlockIT {

  private static final String HOST =
      System.getProperty("leios.relay.host", "leios-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("leios.relay.port", 3001);
  private static final long MAGIC = Long.getLong("leios.relay.magic", 164L);

  @Test
  @Timeout(120)
  void decodesAndBodyHashValidatesALiveRankingBlock() {
    Mux mux;
    try {
      mux = Mux.connectTcp(HOST, PORT, 10_000);
    } catch (RuntimeException unreachable) {
      Assumptions.abort("Leios testnet relay unreachable: " + unreachable.getMessage());
      return;
    }
    try {
      HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
      KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
      keepAlive.probe(0x1234);

      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      Tip tip = ((ChainSyncMessage.IntersectFound) cs.findIntersect(List.of(Point.ORIGIN))).tip();
      cs.findIntersect(List.of(tip.point()));
      cs.requestNext(); // RollBackward to the tip
      BlockFetchClient bf = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));

      boolean decoded = false;
      for (int i = 0; i < 4 && !decoded; i++) {
        if (!(cs.requestNext() instanceof ChainSyncMessage.RollForward rf)) {
          continue;
        }
        BlockHeader h = BlockHeader.decode(rf.header());
        List<byte[]> blocks =
            bf.fetchRange(Point.at(h.slot(), h.headerHash()), Point.at(h.slot(), h.headerHash()));
        if (blocks.isEmpty()) {
          continue;
        }
        DijkstraBlock rb = DijkstraBlock.decode(blocks.get(0));
        System.out.printf(
            "[LeiosRbIT] RB blockNo=%d slot=%d: %d tx(s), leiosCert=%s perasCert=%s"
                + " bodyHashValid=%s%n",
            h.blockNo(),
            h.slot(),
            rb.transactionCount(),
            rb.carriesLeiosCert(),
            rb.carriesPerasCert(),
            rb.bodyHashValid());
        assertTrue(
            rb.bodyHashValid(),
            "recomputed body hash must match the header for a live Dijkstra ranking block");
        decoded = true;
      }
      assertTrue(decoded, "expected to fetch + decode at least one ranking block");
    } finally {
      mux.close();
    }
  }
}
