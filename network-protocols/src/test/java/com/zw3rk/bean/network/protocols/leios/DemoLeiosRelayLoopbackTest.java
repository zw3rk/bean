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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * bean as a <b>Leios relay</b> over loopback: bean's demo-wire <b>responders</b> ({@link
 * DemoLeiosFetchServer} on mux 19, {@link DemoLeiosNotifyServer} on mux 18) serve EB bodies +
 * transactions + notifications to a bean follower-client over a real TCP socket-pair mux. Proves
 * the serving side end-to-end (the live testnet won't dial us, but a peered relay would behave
 * exactly like this), including that a served EB stays <b>byte-exact</b> — the client recomputes
 * its hash and it matches the offered point.
 */
final class DemoLeiosRelayLoopbackTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  @Timeout(30)
  void beanServesTheLeiosLayerToAFollower() throws Exception {
    // The EB the relay holds: 3 tx references + their raw bodies, addressed by its real ebHash.
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(h(1), 3),
                new DemoLeiosFetch.TxRef(h(2), 2),
                new DemoLeiosFetch.TxRef(h(3), 4)));
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());
    List<byte[]> txBodies =
        List.of(new byte[] {1, 2, 3}, new byte[] {4, 5}, new byte[] {6, 7, 8, 9});

    // Store-and-forward relay state: what bean acquired (e.g. while following), now served onward.
    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(point, eb); // held → seeds a BlockOffer for a subscriber
    store.putTxs(point, txBodies); // held → seeds a BlockTxsOffer

    AtomicBoolean running = new AtomicBoolean(true);
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      MuxChannel fetchResponder = muxes.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      MuxChannel notifyResponder = muxes.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      // Subscribe this peer (seeded with offers for the held EB) before forwarding the vote, so the
      // vote arrives on its live stream after the seeded offers.
      DemoLeiosNotifyServer.Source notifySource = store.notificationSource();
      store.putVotes(List.of(new DemoLeiosNotify.Vote(point.ebHash(), 7, flaggedSig())));
      Thread.ofVirtual()
          .start(() -> new DemoLeiosFetchServer(fetchResponder, store).serve(running::get));
      Thread.ofVirtual()
          .start(
              () -> new DemoLeiosNotifyServer(notifyResponder, notifySource).serve(running::get));

      // ---- client (follower) side ----
      MuxChannel notify = muxes.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      notify.send(new DemoLeiosNotify.RequestNext().encode());
      DemoLeiosNotify.BlockOffer offer =
          assertInstanceOf(
              DemoLeiosNotify.BlockOffer.class, DemoLeiosNotify.decode(notify.receiveItem()));
      assertEquals(point.slot(), offer.point().slot());
      assertArrayEquals(point.ebHash(), offer.point().ebHash());

      notify.send(new DemoLeiosNotify.RequestNext().encode());
      assertInstanceOf(
          DemoLeiosNotify.BlockTxsOffer.class, DemoLeiosNotify.decode(notify.receiveItem()));
      notify.send(new DemoLeiosNotify.RequestNext().encode());
      DemoLeiosNotify.Votes votes =
          assertInstanceOf(
              DemoLeiosNotify.Votes.class, DemoLeiosNotify.decode(notify.receiveItem()));
      assertEquals(1, votes.votes().size());
      assertEquals(48, votes.votes().get(0).signature().length);

      MuxChannel fetch = muxes.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      fetch.send(new DemoLeiosFetch.BlockRequest(offer.point()).encode());
      DemoLeiosFetch.Block served =
          assertInstanceOf(DemoLeiosFetch.Block.class, DemoLeiosFetch.decode(fetch.receiveItem()));
      assertEquals(3, served.references().size());
      // Byte-exact: the served EB hashes back to the point bean offered it by.
      assertArrayEquals(offer.point().ebHash(), served.computeEbHash());

      fetch.send(
          new DemoLeiosFetch.BlockTxsRequest(offer.point(), DemoLeiosFetch.selectFirst(3))
              .encode());
      DemoLeiosFetch.BlockTxs txs =
          assertInstanceOf(
              DemoLeiosFetch.BlockTxs.class, DemoLeiosFetch.decode(fetch.receiveItem()));
      assertEquals(3, txs.txs().size());
      assertArrayEquals(new byte[] {1, 2, 3}, txs.txs().get(0));

      fetch.send(new DemoLeiosFetch.Done().encode());
      assertTrue(true, "relay served notify + fetch end-to-end");
    } finally {
      running.set(false);
    }
  }

  /** A 48-byte vote signature carrying the compressed-G1 flag, which the vote decoder requires. */
  private static byte[] flaggedSig() {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    return sig;
  }
}
