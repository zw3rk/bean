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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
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
 * N2N half of the version-query probe ({@code cardano-cli ping} sends it): a {@code
 * MsgProposeVersions} whose greatest common version carries the {@code query} flag must be
 * answered with {@code MsgQueryReply} (our version table) and must not become a session. This is
 * the responder path the healthcheck's {@code cardano-cli ping} exercises (N2N-11 in {@link
 * HandshakeServer#decide}); the N2C half is covered by {@link Regression_n_hs_n2c_query_reply}.
 */
final class Regression_n_hs_n2n_query_reply {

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

  /** A MsgProposeVersions for N2N {@code [MIN_VERSION, MAX_VERSION]} on {@link #MAGIC}. */
  private static byte[] proposal(boolean query) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(0);
    w.writeMapHeader(HandshakeClient.MAX_VERSION - Handshake.MIN_VERSION + 1);
    for (int v = Handshake.MIN_VERSION; v <= HandshakeClient.MAX_VERSION; v++) {
      w.writeUInt(v);
      Handshake.writeVersionData(
          w,
          v,
          new VersionData(MAGIC, false, Handshake.PEER_SHARING_DISABLED, query));
    }
    return w.toByteArray();
  }

  private CompletableFuture<HandshakeResult> serve() {
    return CompletableFuture.supplyAsync(
        () -> HandshakeServer.respond(serverMux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC),
        runnable -> Thread.ofVirtual().start(runnable));
  }

  /** (−) query=true: the reply is MsgQueryReply with our table, and no session is accepted. */
  @Test
  @Timeout(20)
  void aVersionQueryGetsTheVersionTableAndNoSession() {
    CompletableFuture<HandshakeResult> server = serve();
    clientMux.channel(MiniProtocolId.HANDSHAKE).send(proposal(true));
    byte[] reply = clientMux.channel(MiniProtocolId.HANDSHAKE).receiveItem();

    assertArrayEquals(
        Handshake.queryReply(MAGIC, Handshake.MIN_VERSION, HandshakeClient.MAX_VERSION),
        reply,
        "a version query must be answered with MsgQueryReply");
    HandshakeResult.Refused refused =
        assertInstanceOf(HandshakeResult.Refused.class, server.join());
    assertTrue(
        refused.queryReply(),
        "a version query must not become a session (the server would start its mini-protocols)");
  }

  /** (+) query=false: the ordinary handshake still accepts the highest common version. */
  @Test
  @Timeout(20)
  void anOrdinaryProposalIsStillAccepted() {
    CompletableFuture<HandshakeResult> server = serve();
    HandshakeResult client =
        HandshakeClient.negotiate(clientMux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
    assertInstanceOf(HandshakeResult.Accepted.class, client);
    HandshakeResult.Accepted accepted =
        assertInstanceOf(HandshakeResult.Accepted.class, server.join());
    assertTrue(
        accepted.version() == HandshakeClient.MAX_VERSION,
        "the ordinary handshake accepts the highest common version");
  }
}
