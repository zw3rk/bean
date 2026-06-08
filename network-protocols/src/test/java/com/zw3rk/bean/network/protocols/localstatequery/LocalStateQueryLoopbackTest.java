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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end LocalStateQuery over loopback: a client acquires the tip, issues two queries and reads
 * the results, then releases and closes — the shape {@code cardano-cli query} drives. The handler
 * stands in for the node's query dispatcher (it echoes the query back as the result), so the test
 * pins the protocol state machine (Acquire→Acquired, Query→Result ×N, Release, Done) independently of
 * the per-query encodings.
 */
final class LocalStateQueryLoopbackTest {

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
  void acquireQueryQueryReleaseDone() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    // The handler echoes each query's bytes back as the result — enough to prove routing + framing.
    Thread server =
        Thread.ofVirtual()
            .start(
                new LocalStateQueryServer(
                        serverMux.responderChannel(LOCAL_STATE_QUERY), queryCbor -> queryCbor)
                    ::run);

    MuxChannel channel = clientMux.channel(LOCAL_STATE_QUERY);

    // Acquire the volatile tip.
    channel.send(LocalStateQuery.acquireVolatileTip());
    assertInstanceOf(
        LocalStateQueryMessage.Acquired.class, channel.receive(LocalStateQuery::decode));

    // Two queries in the one acquired state; each result echoes the query.
    byte[] q1 = new CborWriter().writeText("query-one").toByteArray();
    channel.send(LocalStateQuery.query(q1));
    LocalStateQueryMessage r1 = channel.receive(LocalStateQuery::decode);
    assertArrayEquals(q1, assertInstanceOf(LocalStateQueryMessage.Result.class, r1).resultCbor());

    byte[] q2 = new CborWriter().writeArrayHeader(0).toByteArray();
    channel.send(LocalStateQuery.query(q2));
    LocalStateQueryMessage r2 = channel.receive(LocalStateQuery::decode);
    assertArrayEquals(q2, assertInstanceOf(LocalStateQueryMessage.Result.class, r2).resultCbor());

    // Release the state and close the protocol.
    channel.send(LocalStateQuery.release());
    channel.send(LocalStateQuery.done());
    server.interrupt();
  }
}
