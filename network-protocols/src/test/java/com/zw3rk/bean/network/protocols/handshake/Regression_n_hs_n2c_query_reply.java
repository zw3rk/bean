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
package com.zw3rk.bean.network.protocols.handshake;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N-HS (2026-09-18 review, Medium), N2C half: {@link NodeToClientHandshake#respond} discarded the
 * {@code query} flag of the client's version data and accepted, so a version probe ({@code
 * cardano-cli ping --query-versions}-style) opened a full local session and the node started every
 * N2C mini-protocol for it. ouroboros-network's {@code handshakeServerPeer} answers a proposal
 * whose agreed data has {@code query = True} with {@code MsgQueryReply [3, versionTable]} (its own
 * version table) and ends in {@code HandshakeQueryResult}, which runs no mini-protocol. The N2N
 * responder already does this ({@link HandshakeServer#decide}, N2N-11).
 */
final class Regression_n_hs_n2c_query_reply {

  private static final int HANDSHAKE = 0;
  private static final long MAGIC = 42;

  private Mux clientMux;
  private Mux serverMux;

  @BeforeEach
  void connect() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
  }

  @AfterEach
  void tearDown() {
    clientMux.close();
    serverMux.close();
  }

  /** A MsgProposeVersions for N2C v16..v24 on {@link #MAGIC} with the given {@code query} flag. */
  private static byte[] proposal(boolean query) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(0).writeMapHeader(9);
    for (int v = 16; v <= 24; v++) {
      w.writeUInt(0x8000 | v).writeArrayHeader(2).writeUInt(MAGIC).writeBool(query);
    }
    return w.toByteArray();
  }

  private CompletableFuture<NodeToClientHandshake.Result> serve() {
    return CompletableFuture.supplyAsync(
        () -> NodeToClientHandshake.respond(serverMux.responderChannel(HANDSHAKE), MAGIC),
        runnable -> Thread.ofVirtual().start(runnable));
  }

  /** (−) query=true: the reply is MsgQueryReply with our table, and no session is accepted. */
  @Test
  @Timeout(20)
  void aVersionQueryGetsTheVersionTableAndNoSession() {
    CompletableFuture<NodeToClientHandshake.Result> server = serve();
    clientMux.channel(HANDSHAKE).send(proposal(true));
    byte[] reply = clientMux.channel(HANDSHAKE).receiveItem();

    // The reply table is ours: v16..v24 since cardano-node 12.0.0 released NodeToClientV_24
    // (ouroboros-consensus #2612) — nine entries, 0x8000|24 = 32792 the greatest.
    CborWriter expected = new CborWriter().writeArrayHeader(2).writeUInt(3).writeMapHeader(9);
    for (int v = 16; v <= 24; v++) {
      expected.writeUInt(0x8000 | v).writeArrayHeader(2).writeUInt(MAGIC).writeBool(false);
    }
    assertArrayEquals(
        expected.toByteArray(), reply, "a version query must be answered with MsgQueryReply");
    assertFalse(
        server.join().accepted(),
        "a version query must not become a session (the server would start its mini-protocols)");
  }

  /** (+) query=false: the ordinary handshake still accepts the highest common version. */
  @Test
  @Timeout(20)
  void anOrdinaryProposalIsStillAccepted() {
    CompletableFuture<NodeToClientHandshake.Result> server = serve();
    clientMux.channel(HANDSHAKE).send(proposal(false));
    NodeToClientHandshake.Result client =
        clientMux.channel(HANDSHAKE).receive(NodeToClientHandshake::decodeResponse);
    assertTrue(client.accepted());
    assertEquals(24, client.version(), "the greatest common version is the released V24");
    assertTrue(server.join().accepted());
  }
}
