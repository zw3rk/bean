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
package com.zw3rk.bean.network.protocols.localstatequery;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * I0 (n2c-staking-queries) — an unsupported / failing query must not hang the client. It must
 * <b>also</b> never answer with {@code MsgFailure}: that message is only a legal reply to {@code
 * MsgAcquire}/{@code MsgReAcquire} in the pinned {@code Ouroboros.Network.Protocol.LocalStateQuery}
 * state machine, never to {@code MsgQuery}. An earlier version of this class sent {@code MsgFailure}
 * ({@code [2, 2]}) here, which fixed the hang but broke wire compatibility: a real {@code
 * cardano-cli}, in {@code SingQuerying} awaiting {@code MsgResult}, rejects that out-of-turn message
 * with a codec {@code DeserialiseFailure} ("{@code codecLocalStateQuery (SingQuerying) unexpected
 * key (2, 2)}") — the live failure {@code query kes-period-info} hit against bean. There is no
 * legal in-band reply for an unserved query, so the server now ends the whole N2C connection
 * instead (see {@code LocalStateQueryServer}'s class javadoc): the client's blocked {@code
 * receive()} fails fast with a clear "connection closed" ({@link MuxException}), never a hang and
 * never an invalid wire message. The {@code @Timeout} is the original regression guard: a hang
 * fails the test instead of stalling the suite.
 */
final class LocalStateQueryFailureTest {

  private static final int LOCAL_STATE_QUERY = 7; // N2C mini-protocol id

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  @Test
  @Timeout(20)
  void unsupportedQueryEndsTheConnectionNotAHang() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    // The handler rejects every query — standing in for a query tag the node does not serve.
    Thread server =
        Thread.ofVirtual()
            .start(
                new LocalStateQueryServer(
                        serverMux.responderChannel(LOCAL_STATE_QUERY),
                        q -> {
                          throw new UnsupportedOperationException("unsupported query");
                        })
                    ::run);

    MuxChannel channel = clientMux.channel(LOCAL_STATE_QUERY);

    // Acquire the volatile tip — always succeeds.
    channel.send(LocalStateQuery.acquireVolatileTip());
    assertInstanceOf(
        LocalStateQueryMessage.Acquired.class, channel.receive(LocalStateQuery::decode));

    // A query the handler cannot answer: the server must end the connection (never MsgFailure —
    // that would be the invalid [2, 2] a real cardano-cli's codec rejects), so the client's
    // receive() fails fast with MuxException rather than blocking forever (the @Timeout guard).
    byte[] q = new CborWriter().writeArrayHeader(1).writeUInt(99).toByteArray();
    channel.send(LocalStateQuery.query(q));
    assertThrows(MuxException.class, () -> channel.receive(LocalStateQuery::decode));

    server.interrupt();
  }

  @Test
  @Timeout(20)
  void unsupportedQueryClosesTheWholeMuxNotJustLsq() throws IOException, InterruptedException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    Thread server =
        Thread.ofVirtual()
            .start(
                new LocalStateQueryServer(
                        serverMux.responderChannel(LOCAL_STATE_QUERY),
                        q -> {
                          throw new UnsupportedOperationException("unsupported query");
                        })
                    ::run);

    MuxChannel channel = clientMux.channel(LOCAL_STATE_QUERY);
    channel.send(LocalStateQuery.acquireVolatileTip());
    assertInstanceOf(
        LocalStateQueryMessage.Acquired.class, channel.receive(LocalStateQuery::decode));
    byte[] q = new CborWriter().writeArrayHeader(1).writeUInt(99).toByteArray();
    channel.send(LocalStateQuery.query(q));

    // An unserved query has no legal per-mini-protocol failure reply (n2c mini-protocols share one
    // mux with no peer-visible "this protocol alone is done" signal — see MuxChannel#mux()), so the
    // server tears down the whole connection: every other mini-protocol on it becomes unusable too,
    // not just LocalStateQuery. A cardano-cli invocation drives exactly one N2C mini-protocol per
    // connection, so this matches how a real, version-compliant peer would already have to behave.
    server.join(5_000);
    assertTrue(serverMux.isClosed(), "an unserved query closes the whole responder mux");
  }
}
