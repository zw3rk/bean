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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import com.zw3rk.bean.network.protocols.LiveNetwork;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Full live follow of the Leios testnet — bean <b>properly follows the network</b>: it (1) follows
 * the <b>RB chain forward</b>, decoding each Dijkstra (Leios) ranking-block header (now parsed via
 * the Praos layout) and block-fetching it; and (2) follows the <b>EB layer</b> — discovers an EB
 * via {@code LeiosNotify} (mux 18), downloads its body (transaction references), and then pulls the
 * actual transaction bodies via {@code LeiosFetch} (mux 19) {@code BlockTxsRequest}/{@code
 * BlockTxs} (TxBitmaps selection). Mocked/throwaway demo wire against the prototype testnet (magic
 * 164). Opt-in; skipped if unreachable. Override via {@code -Dleios.relay.host/port/magic}.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class LeiosFollowTestnetIT {

  private static final String HOST =
      System.getProperty("leios.relay.host", "leios-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("leios.relay.port", 3001);
  private static final long MAGIC = Long.getLong("leios.relay.magic", 164L);

  @Test
  @Timeout(180)
  void followsRbChainAndEbLayer() {
    Mux mux;
    try {
      mux = Mux.connectTcp(HOST, PORT, 10_000);
    } catch (RuntimeException unreachable) {
      Assumptions.abort("Leios testnet relay unreachable: " + unreachable.getMessage());
      return;
    }
    AtomicBoolean running = new AtomicBoolean(true);
    try {
      HandshakeResult hs = HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
      assertInstanceOf(HandshakeResult.Accepted.class, hs, () -> "handshake refused: " + hs);
      KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
      keepAlive.probe(0x1234);
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  while (running.get()) {
                    Thread.sleep(15_000);
                    if (running.get()) {
                      keepAlive.probe(0x1234);
                    }
                  }
                } catch (InterruptedException | RuntimeException ignored) {
                  // connection closed / shutting down
                }
              });

      // ---- (2) EB layer: drain LeiosNotify until we have both an EB body offer (key 2) and a
      // tx-body offer (key 3). The relay only serves LeiosFetch BlockTxs for an EB it has *offered
      // txs* for (the offer-driven missingEbTxs flow), so we must learn a BlockTxsOffer point. ----
      MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      DemoPoint offerPoint = null;
      DemoPoint txOfferPoint = null;
      int votesSeen = 0;
      for (int i = 0;
          i < 50 && (offerPoint == null || txOfferPoint == null || votesSeen == 0);
          i++) {
        notify.send(new DemoLeiosNotify.RequestNext().encode());
        switch (DemoLeiosNotify.decode(notify.receiveItem())) {
          case DemoLeiosNotify.BlockOffer bo -> {
            if (offerPoint == null) {
              offerPoint = bo.point();
              System.out.println(
                  "[LeiosFollowIT] EB offer: " + bo.point() + " size=" + bo.ebSize());
            }
          }
          case DemoLeiosNotify.BlockTxsOffer to -> {
            if (txOfferPoint == null) {
              txOfferPoint = to.point();
              System.out.println("[LeiosFollowIT] EB tx-offer: " + to.point());
            }
          }
          case DemoLeiosNotify.Votes vs -> {
            // Committee votes: each [slot, ebHash(32), word16 voterId, sig]. Structurally validate
            // so
            // we know bean decodes the full vote stream. NOTE (verified live): the signature is
            // 48 bytes — BLS12-381 G1 compressed (min-sig), NOT the 64-byte Ed25519 the older
            // LeiosDemoTypes snapshot suggested. The live testnet uses BLS votes.
            for (DemoLeiosNotify.Vote v : vs.votes()) {
              assertEquals(32, v.rbHash().length, "vote rbHash is a 32-byte Blake2b-256");
              assertEquals(
                  48, v.signature().length, "vote signature is a 48-byte BLS12-381 G1 (min-sig)");
              assertTrue(v.voterId() >= 0, "voterId is a word16 seat index");
            }
            votesSeen += vs.votes().size();
          }
          default -> {
            /* announcement / done */
          }
        }
      }
      assertTrue(offerPoint != null, "expected a LeiosNotify block offer from the testnet");
      assertTrue(votesSeen > 0, "expected committee votes from the testnet");
      System.out.println(
          "[LeiosFollowIT] committee votes received + structurally valid: " + votesSeen);

      // (2a) Fetch the EB body (transaction references) for the offered EB.
      MuxChannel fetch = mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      fetch.send(new DemoLeiosFetch.BlockRequest(offerPoint).encode());
      DemoLeiosFetch.Block eb =
          assertInstanceOf(DemoLeiosFetch.Block.class, DemoLeiosFetch.decode(fetch.receiveItem()));
      System.out.printf(
          "[LeiosFollowIT] fetched EB body: %d tx references, %d total tx bytes%n",
          eb.references().size(), eb.totalTxBytes());
      // Byte-exact compatibility: bean computes the EB hash (Blake2b256 over the verbatim eb map
      // bytes it preserved) and it must equal the ebHash the relay addressed the EB by.
      System.out.printf(
          "[LeiosFollowIT] ebHash offered=%s computed=%s%n",
          hex8(offerPoint.ebHash()), hex8(eb.computeEbHash()));
      assertArrayEquals(
          offerPoint.ebHash(),
          eb.computeEbHash(),
          "bean's computed EB hash must equal the offered point's ebHash");
      System.out.println("[LeiosFollowIT] EB hash verified byte-exact against the offered point");

      // ---- (3) EB transaction bodies: for a tx-offered EB, fetch its body to learn the tx count,
      // then download (up to) the first 64 tx bodies via TxBitmaps selection. ----
      assertTrue(txOfferPoint != null, "expected a LeiosNotify BlockTxsOffer from the testnet");
      fetch.send(new DemoLeiosFetch.BlockRequest(txOfferPoint).encode());
      DemoLeiosFetch.Block txEb =
          assertInstanceOf(DemoLeiosFetch.Block.class, DemoLeiosFetch.decode(fetch.receiveItem()));
      int want = Math.min(txEb.references().size(), 64);
      assertTrue(want > 0, "tx-offered EB has at least one tx");
      fetch.send(
          new DemoLeiosFetch.BlockTxsRequest(txOfferPoint, DemoLeiosFetch.selectFirst(want))
              .encode());
      DemoLeiosFetch.BlockTxs txs =
          assertInstanceOf(
              DemoLeiosFetch.BlockTxs.class, DemoLeiosFetch.decode(fetch.receiveItem()));
      long bytes = txs.txs().stream().mapToLong(t -> t.length).sum();
      System.out.printf(
          "[LeiosFollowIT] fetched EB tx bodies: %d/%d txs, %d bytes%n",
          txs.txs().size(), want, bytes);
      assertTrue(!txs.txs().isEmpty(), "expected at least one tx body for the tx-offered EB");
      // EB-tx integrity (the step before *applying* an EB): each downloaded tx hashes (Blake2b-256
      // of its full bytes — IOG's tx_hash convention) to its EB reference. selectFirst preserves
      // index order, so downloaded tx[i] is reference[i].
      for (int i = 0; i < txs.txs().size(); i++) {
        byte[] txHash = com.zw3rk.bean.crypto.Blake2b.hash256(txs.txs().get(i));
        assertArrayEquals(
            txEb.references().get(i).txHash(),
            txHash,
            "downloaded EB tx[" + i + "] must hash to its EB reference (IOG full-tx-hash)");
      }
      System.out.println(
          "[LeiosFollowIT] EB tx bodies verified: each hashes to its EB reference (Blake2b-256)");

      // ---- (1) RB chain: follow forward, decoding each Dijkstra header + fetching the block ----
      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      Tip tip =
          assertInstanceOf(
                  ChainSyncMessage.IntersectFound.class,
                  cs.findIntersect(List.of(Point.ORIGIN)),
                  () -> "no origin")
              .tip();
      cs.findIntersect(List.of(tip.point()));
      cs.requestNext(); // RollBackward to the tip
      BlockFetchClient bf = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
      long prevBlockNo = tip.blockNo();
      int followed = 0;
      for (int i = 0; i < 3 && followed < 1; i++) {
        if (cs.requestNext() instanceof ChainSyncMessage.RollForward rf) {
          BlockHeader hdr = BlockHeader.decode(rf.header());
          assertEquals(BlockHeader.DIJKSTRA_ERA, hdr.eraIndex(), "testnet RBs are Dijkstra-era");
          assertTrue(hdr.blockNo() > prevBlockNo, "block number advances");
          Point p = Point.at(hdr.slot(), hdr.headerHash());
          List<byte[]> blocks = bf.fetchRange(p, p);
          System.out.printf(
              "[LeiosFollowIT] followed RB blockNo=%d slot=%d (%d bytes fetched)%n",
              hdr.blockNo(), hdr.slot(), blocks.isEmpty() ? 0 : blocks.get(0).length);
          prevBlockNo = hdr.blockNo();
          followed++;
        }
      }
      assertTrue(followed >= 1, "followed at least one Dijkstra ranking block forward");
    } finally {
      running.set(false);
      mux.close();
    }
  }

  private static String hex8(byte[] b) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < Math.min(8, b.length); i++) {
      sb.append(String.format("%02x", b[i]));
    }
    return sb + "…";
  }
}
