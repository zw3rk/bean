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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * bean as a <b>dial-able Leios relay</b> over real TCP: a second node connects to our {@link
 * RelayServer}, negotiates the handshake, and pulls the Leios layer (LeiosNotify mux 18 +
 * LeiosFetch mux 19) served from a {@link LeiosRelayStore} — the same store the follow populates.
 * This exercises the full listening path (accept → mux → handshake → Leios responders), not just
 * the in-process loopback ({@link com.zw3rk.bean.network.protocols.leios} {@code
 * DemoLeiosRelayLoopbackTest}). Proves the served EB stays <b>byte-exact</b>: the dialing peer
 * recomputes its hash and it matches the offered point.
 */
final class RelayLeiosTcpTest {

  private static final long MAGIC = 164; // Leios testnet magic

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  @Timeout(30)
  void aPeerPullsTheLeiosLayerFromUsOverTcp(@TempDir Path dir) throws IOException {
    // The EB the relay holds (e.g. acquired while following): 3 tx references + their raw bodies.
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(h(1), 3),
                new DemoLeiosFetch.TxRef(h(2), 2),
                new DemoLeiosFetch.TxRef(h(3), 4)));
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());
    List<byte[]> txBodies =
        List.of(new byte[] {1, 2, 3}, new byte[] {4, 5}, new byte[] {6, 7, 8, 9});

    // Store-and-forward state: what the follow deposited, now re-served to dialing peers.
    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(point, eb); // → seeds a BlockOffer for each new subscriber
    store.putTxs(point, txBodies); // → seeds a BlockTxsOffer

    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    try (RelayServer relay =
        NodeAppLoopbackBind.relay(MAGIC, new ChainDbChainReader(chainDb)).leiosRelay(store)) {
      relay.start();

      try (Socket socket = new Socket()) {
        socket.connect(NodeAppLoopbackBind.address(relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();

        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
        assertInstanceOf(HandshakeResult.Accepted.class, handshake);

        // ---- LeiosNotify (18): drain the seeded offers, then observe a forwarded vote. ----
        MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
        notify.send(new DemoLeiosNotify.RequestNext().encode());
        DemoLeiosNotify.BlockOffer offer =
            assertInstanceOf(
                DemoLeiosNotify.BlockOffer.class, DemoLeiosNotify.decode(notify.receiveItem()));
        assertEquals(point.slot(), offer.point().slot());
        assertArrayEquals(point.ebHash(), offer.point().ebHash());

        notify.send(new DemoLeiosNotify.RequestNext().encode());
        assertInstanceOf(
            DemoLeiosNotify.BlockTxsOffer.class, DemoLeiosNotify.decode(notify.receiveItem()));

        // The subscription now exists (we received its seeded offers), so a vote forwarded onward
        // reaches this live peer.
        store.putVotes(List.of(new DemoLeiosNotify.Vote(point.ebHash(), 7, flaggedSig())));
        notify.send(new DemoLeiosNotify.RequestNext().encode());
        DemoLeiosNotify.Votes votes =
            assertInstanceOf(
                DemoLeiosNotify.Votes.class, DemoLeiosNotify.decode(notify.receiveItem()));
        assertEquals(1, votes.votes().size());
        assertEquals(48, votes.votes().get(0).signature().length);

        // ---- LeiosFetch (19): pull the EB body (byte-exact) + the tx bodies. ----
        MuxChannel fetch = mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
        fetch.send(new DemoLeiosFetch.BlockRequest(offer.point()).encode());
        DemoLeiosFetch.Block served =
            assertInstanceOf(
                DemoLeiosFetch.Block.class, DemoLeiosFetch.decode(fetch.receiveItem()));
        assertEquals(3, served.references().size());
        assertArrayEquals(offer.point().ebHash(), served.computeEbHash());

        fetch.send(
            new DemoLeiosFetch.BlockTxsRequest(offer.point(), DemoLeiosFetch.selectFirst(3))
                .encode());
        DemoLeiosFetch.BlockTxs txs =
            assertInstanceOf(
                DemoLeiosFetch.BlockTxs.class, DemoLeiosFetch.decode(fetch.receiveItem()));
        assertEquals(3, txs.txs().size());
        assertArrayEquals(new byte[] {1, 2, 3}, txs.txs().get(0));
        assertArrayEquals(new byte[] {6, 7, 8, 9}, txs.txs().get(2));

        fetch.send(new DemoLeiosFetch.Done().encode());
        mux.close();
      }
    } finally {
      chainDb.close();
    }
  }

  /** A 48-byte vote signature carrying the compressed-G1 flag, which the vote decoder requires. */
  private static byte[] flaggedSig() {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    return sig;
  }
}
