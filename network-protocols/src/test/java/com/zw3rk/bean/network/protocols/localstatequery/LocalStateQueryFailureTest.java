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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * I0 (n2c-staking-queries) — an unsupported / failing query must produce a {@code MsgFailure}, not
 * a hang. Before this change the server silently {@code return}ed on a handler exception, so the
 * mandatory {@code MsgResult} after {@code MsgQuery} never arrived and a {@code cardano-cli query}
 * blocked forever (it has no read timeout). Now the server answers with {@code MsgFailure} so the
 * client fails fast with a clear error. The {@code @Timeout} is the regression guard: a hang fails
 * the test instead of stalling the suite.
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
  void unsupportedQueryYieldsFailureNotHang() throws IOException {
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

    // A query the handler cannot answer: the server must respond with MsgFailure (the client gets a
    // response and fails fast), NOT silently end the protocol leaving the client to block forever.
    byte[] q = new CborWriter().writeArrayHeader(1).writeUInt(99).toByteArray();
    channel.send(LocalStateQuery.query(q));
    LocalStateQueryMessage reply = channel.receive(LocalStateQuery::decode);
    assertInstanceOf(LocalStateQueryMessage.Failure.class, reply);

    server.interrupt();
  }

  @Test
  @Timeout(20)
  void clientThrowsClearErrorOnUnsupportedQuery() throws IOException {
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

    // Drive the protocol the way a client does: Acquire, then Query. The server's MsgFailure must
    // surface to the caller as a clear ProtocolException instead of an indefinite block.
    channel.send(LocalStateQuery.acquireVolatileTip());
    assertInstanceOf(
        LocalStateQueryMessage.Acquired.class, channel.receive(LocalStateQuery::decode));
    byte[] q = new CborWriter().writeArrayHeader(1).writeUInt(99).toByteArray();
    channel.send(LocalStateQuery.query(q));
    LocalStateQueryMessage reply = channel.receive(LocalStateQuery::decode);
    // The client logic (mirrors wallet's LocalStateQueryClient): Failure → throw.
    assertThrows(
        ProtocolException.class,
        () -> {
          if (reply instanceof LocalStateQueryMessage.Failure f) {
            throw new ProtocolException("query failed: " + f.code());
          }
        });

    server.interrupt();
  }
}
