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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.Witnessing;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The UTXOW core, verified against the live network: fetch real Conway blocks,
 * decode their transactions and witness sets, and confirm every vkey witness is
 * a valid Ed25519 signature over the transaction id we compute. Proves our
 * tx-id construction + witness verification match consensus. Skipped when the
 * relay is unreachable.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class PreviewWitnessIT {

  private static final String HOST =
      System.getProperty("preview.relay.host", "preview-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("preview.relay.port", 3001);
  private static final long PREVIEW_MAGIC = 2L;

  @Test
  @Timeout(150)
  void verifiesRealBlockWitnesses() {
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
      BlockFetchClient bf = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));

      Tip tip =
          assertInstanceOf(
                  ChainSyncMessage.IntersectFound.class, cs.findIntersect(List.of(Point.ORIGIN)))
              .tip();

      // Try the tip block; if it carries no witnesses, follow forward fetching
      // each block (using the header hash as its Point) until we verify some.
      int verified = verifyWitnessesAt(bf, tip.point());
      if (verified == 0) {
        cs.findIntersect(List.of(tip.point()));
        cs.requestNext(); // RollBackward to the intersection point
        for (int i = 0; i < 8 && verified == 0; i++) {
          ChainSyncMessage update = cs.requestNext();
          if (update instanceof ChainSyncMessage.RollForward rollForward) {
            BlockHeader header = BlockHeader.decode(rollForward.header());
            if (header.isConway()) {
              verified += verifyWitnessesAt(bf, Point.at(header.slot(), header.headerHash()));
            }
          }
        }
      }

      System.out.println("[PreviewWitnessIT] verified " + verified + " real vkey witness(es)");
      assertTrue(verified >= 1, "expected to verify at least one real vkey witness");
    } finally {
      mux.close();
    }
  }

  /**
   * Fetch the block at {@code point}, verify every transaction's vkey witnesses,
   * and return how many vkey witnesses were checked (0 for an empty/non-Conway
   * block). Fails the test if any witness is cryptographically invalid.
   */
  private static int verifyWitnessesAt(BlockFetchClient bf, Point point) {
    List<byte[]> blocks = bf.fetchRange(point, point);
    if (blocks.isEmpty()) {
      return 0;
    }
    BlockView block = BlockView.decode(blocks.get(0));
    if (!block.isConway() || block.bodySegments().size() < 2) {
      return 0;
    }
    List<Transaction> txs = ConwayTx.decodeBodies(block.bodySegments().get(0));
    List<WitnessSet> witnessSets = ConwayTx.decodeWitnessSets(block.bodySegments().get(1));
    int count = 0;
    for (int i = 0; i < txs.size(); i++) {
      WitnessSet ws = i < witnessSets.size() ? witnessSets.get(i) : new WitnessSet(List.of());
      assertTrue(
          Witnessing.vkeyWitnessesValid(txs.get(i), ws),
          "a real transaction's vkey witness failed to verify");
      count += ws.vkeyWitnesses().size();
    }
    return count;
  }
}
