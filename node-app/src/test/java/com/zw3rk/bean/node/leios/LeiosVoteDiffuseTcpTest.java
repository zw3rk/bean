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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.sodium.Bls12381;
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
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.math.BigInteger;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Participation Level 2 acceptance, end-to-end over real TCP: bean <b>casts</b> a committee vote
 * with its BLS voting key ({@link LeiosVoteCaster}) and <b>diffuses</b> it through a listening
 * {@link RelayServer} (LeiosNotify mux 18); a dialing peer receives the vote and (a) applies the
 * same structural check the live testnet does — the signature is a valid prime-order G1 point — and
 * (b) <b>fully verifies</b> it under bean's published voting public key. This is the whole
 * bean-code Level 2 path (sign → diffuse → a peer accepts); real committee membership + on-chain
 * key registration are the remaining external gates.
 */
final class LeiosVoteDiffuseTcpTest {

  private static final long MAGIC = 164; // Leios testnet magic
  private static final BigInteger SK = BlsVote.secretKeyFromSeed("bean-diffuse-voter".getBytes());

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  @Timeout(30)
  void beanCastsAVoteAPeerReceivesAndVerifies(@TempDir Path dir) throws IOException {
    LeiosVoteCaster caster = new LeiosVoteCaster(SK, 11);

    // Seed an EB so a new subscriber gets a BlockOffer to drain — that proves its subscription is
    // live before we cast, making the vote's arrival deterministic (votes are not seeded, only
    // broadcast to current subscribers).
    DemoLeiosFetch.Block eb = new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(h(1), 3)));
    DemoPoint point = new DemoPoint(7000, eb.computeEbHash());
    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(point, eb);

    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    try (RelayServer relay =
        NodeAppLoopbackBind.relay(MAGIC, new ChainDbChainReader(chainDb)).leiosRelay(store)) {
      relay.start();

      try (Socket socket = new Socket()) {
        socket.connect(NodeAppLoopbackBind.address(relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));

        MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
        // Drain the seeded BlockOffer — now the relay-side subscription is registered.
        notify.send(new DemoLeiosNotify.RequestNext().encode());
        assertInstanceOf(
            DemoLeiosNotify.BlockOffer.class, DemoLeiosNotify.decode(notify.receiveItem()));

        // bean casts its committee vote binding the announcing RB header hash (respin) and
        // diffuses it to subscribers.
        byte[] announcingRb = h(9);
        DemoLeiosNotify.Vote cast = caster.castFor(announcingRb).orElseThrow();
        store.putVotes(List.of(cast));

        // The peer receives bean's vote on its live notification stream.
        notify.send(new DemoLeiosNotify.RequestNext().encode());
        DemoLeiosNotify.Votes votes =
            assertInstanceOf(
                DemoLeiosNotify.Votes.class, DemoLeiosNotify.decode(notify.receiveItem()));
        assertEquals(1, votes.votes().size());
        DemoLeiosNotify.Vote received = votes.votes().get(0);
        assertEquals(11, received.voterId());
        assertArrayEquals(announcingRb, received.rbHash());

        // (a) The live-relay structural check: the signature is a valid prime-order G1 point.
        assertEquals(48, received.signature().length);
        Bls12381.g1Uncompress(received.signature()); // throws otherwise

        // (b) Full verification under bean's published voting public key (demo-wire scheme).
        assertTrue(
            BlsVote.verifyDemoVote(
                caster.publicKey(),
                LeiosVoteCaster.signableMessage(received.rbHash()),
                received.signature()),
            "the diffused vote must verify under bean's voting public key");
        mux.close();
      }
    } finally {
      chainDb.close();
    }
  }
}
