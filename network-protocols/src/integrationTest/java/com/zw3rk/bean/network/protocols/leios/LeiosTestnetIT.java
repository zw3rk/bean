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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import com.zw3rk.bean.network.protocols.LiveNetwork;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Live probe against the <b>Ouroboros Leios testnet</b> (bootstrap relay {@code
 * leios-node.play.dev.cardano.org:3001}, network magic <b>164</b>; see {@code
 * lode/research/leios/testnet-wire.md}). Proves bean can negotiate the N2N handshake and chain-sync
 * the testnet's (Praos) ranking-block chain with the base mini-protocols, and reports how far the
 * existing header/block decoders get on a Leios-era block — informing what the M9.1 follow path
 * still needs. Observational: it prints findings and only hard-asserts the handshake + a positive
 * tip; header/block decode is wrapped so a Leios-era surprise is reported, not a red failure.
 *
 * <p>Opt-in (integrationTest source set); skipped when the relay is unreachable. Override via
 * {@code -Dleios.relay.host/port/magic}.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class LeiosTestnetIT {

  private static final String HOST =
      System.getProperty("leios.relay.host", "leios-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("leios.relay.port", 3001);
  private static final long MAGIC = Long.getLong("leios.relay.magic", 164L);

  @Test
  @Timeout(180)
  void handshakeAndChainSyncTheLeiosTestnet() {
    Mux mux;
    try {
      mux = Mux.connectTcp(HOST, PORT, 10_000);
    } catch (RuntimeException unreachable) {
      Assumptions.abort("Leios testnet relay unreachable: " + unreachable.getMessage());
      return;
    }
    try {
      HandshakeResult hs = HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
      HandshakeResult.Accepted accepted =
          assertInstanceOf(HandshakeResult.Accepted.class, hs, () -> "handshake refused: " + hs);
      System.out.println(
          "[LeiosTestnetIT] handshake ACCEPTED — negotiated N2N version " + accepted.version());

      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      ChainSyncMessage atOrigin = cs.findIntersect(List.of(Point.ORIGIN));
      Tip tip =
          assertInstanceOf(ChainSyncMessage.IntersectFound.class, atOrigin, () -> "no origin")
              .tip();
      System.out.println("[LeiosTestnetIT] tip = " + tip);
      assertTrue(tip.blockNo() > 0, "tip block number should be positive");

      // Position at the tip and sync the next header (rollback, then forward).
      cs.findIntersect(List.of(tip.point()));
      cs.requestNext(); // RollBackward to the tip
      ChainSyncMessage update = cs.requestNext();
      if (update instanceof ChainSyncMessage.RollForward rf) {
        try {
          BlockHeader h = BlockHeader.decode(rf.header());
          System.out.printf(
              "[LeiosTestnetIT] synced header: eraIndex=%d blockNo=%d slot=%d bodySize=%d%n",
              h.eraIndex(), h.blockNo(), h.slot(), h.bodySize());
          System.out.println(
              "[LeiosTestnetIT] header era recognised by bean's registry: " + h.era());
        } catch (RuntimeException e) {
          System.out.println("[LeiosTestnetIT] header decode threw (Leios-era surprise): " + e);
        }
      } else {
        System.out.println("[LeiosTestnetIT] non-RollForward after tip: " + update);
      }

      // Try to fetch + decode the tip block — does bean's block decoder handle a Leios-era block?
      try {
        BlockFetchClient bf = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
        List<byte[]> blocks = bf.fetchRange(tip.point(), tip.point());
        if (blocks.isEmpty()) {
          System.out.println("[LeiosTestnetIT] block-fetch returned no block for the tip");
        } else {
          byte[] raw = blocks.get(0);
          System.out.println("[LeiosTestnetIT] fetched tip block: " + raw.length + " bytes");
          try {
            BlockView view = BlockView.decode(raw);
            System.out.println("[LeiosTestnetIT] block decoded: " + view);
          } catch (RuntimeException e) {
            System.out.println("[LeiosTestnetIT] block decode threw (Leios body): " + e);
          }
        }
      } catch (RuntimeException e) {
        System.out.println("[LeiosTestnetIT] block-fetch threw: " + e);
      }
    } finally {
      mux.close();
    }
  }
}
