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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import com.zw3rk.bean.network.protocols.LiveNetwork;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Live observation of the Leios <b>EB layer</b>: open the testnet's {@code LeiosNotify}
 * mini-protocol (mux 18) and drain real EB announcements, fetch offers, and committee votes —
 * decoded with the demo codec {@link DemoLeiosNotify} over the lenient {@link
 * MuxChannel#receiveItem()}. Proves bean follows the live Leios EB layer (not just the base Praos
 * chain). Opt-in; skipped if unreachable. Override via {@code -Dleios.relay.host/port/magic}.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class LeiosNotifyTestnetIT {

  private static final String HOST =
      System.getProperty("leios.relay.host", "leios-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("leios.relay.port", 3001);
  private static final long MAGIC = Long.getLong("leios.relay.magic", 164L);
  // One EB's notification burst (offer + txs-offer + a couple of votes) arrives quickly; capping
  // here keeps the probe fast. The relay then pauses ~one EB-interval before the next burst.
  private static final int MAX_MESSAGES = 4;

  @Test
  @Timeout(180)
  void observesLiveEbAnnouncementsAndVotes() {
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

      // Keep the connection warm (the relay drops a peer whose KeepAlive timer expires).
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
                  // connection closed or shutting down
                }
              });
      // Nudge the connection to "established" so the relay serves the Leios mini-protocols.
      new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC))
          .findIntersect(List.of(Point.ORIGIN));

      // LeiosNotify is mux id 18 on the testnet (raw-number channel; not in bean's enum).
      MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      int announcements = 0, offers = 0, txsOffers = 0, votes = 0;
      for (int i = 0; i < MAX_MESSAGES; i++) {
        notify.send(new DemoLeiosNotify.RequestNext().encode());
        DemoLeiosNotify msg;
        try {
          msg = DemoLeiosNotify.decode(notify.receiveItem());
        } catch (MuxException closed) {
          // The relay closed our lightweight probe connection; stop and report what we observed.
          System.out.println(
              "[LeiosNotifyIT] connection closed after " + i + " requests: " + closed.getMessage());
          break;
        }
        switch (msg) {
          case DemoLeiosNotify.BlockAnnouncement a -> {
            announcements++;
            System.out.println("[LeiosNotifyIT] announcement: " + a.announcement());
          }
          case DemoLeiosNotify.BlockOffer o -> {
            offers++;
            System.out.println("[LeiosNotifyIT] block offer: " + o.point() + " size=" + o.ebSize());
          }
          case DemoLeiosNotify.BlockTxsOffer o -> {
            txsOffers++;
            System.out.println("[LeiosNotifyIT] txs offer: " + o.point());
          }
          case DemoLeiosNotify.Votes v -> {
            votes += v.votes().size();
            if (!v.votes().isEmpty()) {
              var first = v.votes().get(0);
              System.out.println(
                  "[LeiosNotifyIT] votes: "
                      + v.votes().size()
                      + " (voter="
                      + first.voterId()
                      + " rb="
                      + HexFormat.of().formatHex(first.rbHash())
                      + ")");
            }
          }
          case DemoLeiosNotify.Done ignored -> {
            System.out.println("[LeiosNotifyIT] producer sent Done");
            i = MAX_MESSAGES;
          }
          case DemoLeiosNotify.RequestNext ignored -> {
            /* consumer-only message; ignore if echoed */
          }
          case DemoLeiosNotify.Quit ignored -> {
            /* rc-2026w41 only; the W36 decoder used here never yields it */
          }
          case DemoLeiosNotify.Canceled ignored -> {
            /* rc-2026w41 only; the W36 decoder used here never yields it */
          }
        }
      }
      System.out.printf(
          "[LeiosNotifyIT] observed: %d announcements, %d offers, %d txs-offers, %d votes%n",
          announcements, offers, txsOffers, votes);
      assertTrue(
          announcements + offers + txsOffers + votes > 0,
          "expected to observe at least one LeiosNotify message from the live testnet");
    } finally {
      running.set(false);
      mux.close();
    }
  }
}
