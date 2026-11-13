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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Phase 2 of the M3 cross-check: cardano-bean <em>consumes</em> a stock cardano-node's output. It
 * connects to the local private Conway devnet (see {@code scripts/devnet/}), chain-syncs a real
 * block header, and runs it through {@link HeaderValidator} — proving our era-wrapper/CBOR decode
 * and the KES + VRF + opcert + leadership checks all agree with a real node, byte-for-byte.
 *
 * <p>Skipped when the devnet is unreachable. The full leadership/VRF check needs the epoch nonce
 * the node is using; pass it (from {@code cardano-cli query protocol-state}'s {@code epochNonce})
 * as {@code -Ddevnet.epoch.nonce=<hex>} — without it the test still asserts connectivity + a Conway
 * decode. Run: {@code nix develop -c gradle :node-app:integrationTest --tests '*DevnetValidateIT*'
 * -Ddevnet.epoch.nonce=<hex>} with the devnet running ({@code scripts/devnet/run.sh}).
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class DevnetValidateIT {

  private static final String HOST = System.getProperty("devnet.host", "127.0.0.1");
  private static final int PORT = Integer.getInteger("devnet.port", 3001);
  private static final long MAGIC = Long.getLong("devnet.magic", 42L);
  private static final long SLOTS_PER_KES_PERIOD = 129_600; // devnet shelley genesis

  @Test
  @Timeout(60)
  void validatesARealDevnetConwayHeader() {
    byte[] ns8Header = null;
    int negotiated = 0;
    try (Mux mux = Mux.connectTcp(HOST, PORT, 10_000)) {
      HandshakeResult handshake =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
      Assumptions.assumeTrue(
          handshake instanceof HandshakeResult.Accepted, "handshake refused: " + handshake);
      negotiated = ((HandshakeResult.Accepted) handshake).version();

      // Sync from origin and take the first block the node rolls forward to.
      ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      chainSync.findIntersect(List.of(Point.ORIGIN));
      for (int i = 0; i < 100 && ns8Header == null; i++) {
        if (chainSync.requestNext() instanceof ChainSyncMessage.RollForward forward) {
          ns8Header = forward.header();
        }
      }
    } catch (MuxException unreachable) {
      Assumptions.abort(
          "devnet unreachable on " + HOST + ":" + PORT + " — " + unreachable.getMessage());
      return;
    }

    assertNotNull(ns8Header, "the devnet should roll forward a real block header");
    assertTrue(negotiated >= 7, "should negotiate a sane N2N version");
    BlockHeader header = BlockHeader.decode(ns8Header);
    assertTrue(header.isConway(), "the devnet produces Conway-era blocks");
    System.out.println(
        "[DevnetValidateIT] negotiated v"
            + negotiated
            + ", real Conway header at slot "
            + header.slot());

    // Full leadership/VRF validation needs the epoch nonce the node is using.
    String nonceHex = System.getProperty("devnet.epoch.nonce");
    Assumptions.assumeTrue(
        nonceHex != null && !nonceHex.isBlank(),
        "set -Ddevnet.epoch.nonce=<epochNonce from `cardano-cli query protocol-state`> to"
            + " validate");
    byte[] epochNonce = HexFormat.of().parseHex(nonceHex.trim());
    // sigma = 1 (the sole pool holds all active stake): a safe upper bound that admits a real
    // leader.
    assertTrue(
        HeaderValidator.verify(
            header.rawHeader(), epochNonce, Ratio.of(1, 1), Ratio.of(1, 10), SLOTS_PER_KES_PERIOD),
        "cardano-bean validates a real cardano-node-forged Conway header (opcert + KES + VRF +"
            + " leadership)");
  }
}
