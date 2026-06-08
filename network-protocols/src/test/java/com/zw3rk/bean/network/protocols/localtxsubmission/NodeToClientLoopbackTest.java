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
package com.zw3rk.bean.network.protocols.localtxsubmission;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end Node-to-Client over loopback: a client handshakes (N2C version, magic) then submits a
 * transaction via LocalTxSubmission and reads the verdict — the path {@code cardano-cli transaction
 * submit} drives. A magic mismatch refuses the handshake. The handler here stands in for the
 * mempool (accept non-empty, reject empty); the mempool integration is covered in node-app.
 */
final class NodeToClientLoopbackTest {

  private static final int HANDSHAKE = 0;
  private static final int LOCAL_TX_SUBMISSION = 6; // N2C mini-protocol id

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

  private void connect() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
  }

  @Test
  @Timeout(20)
  void clientHandshakesThenSubmitsAcceptedAndRejected() throws IOException {
    long magic = 42;
    connect();

    // Server: accept the handshake on the matching magic, then serve LocalTxSubmission. The
    // stand-in handler accepts a non-trivial tx item and rejects a tiny one (a one-byte CBOR-null
    // reason); the real mempool admission is exercised in node-app.
    LocalTxSubmitHandler handler =
        tx ->
            tx.length > 1
                ? LocalTxSubmitHandler.Verdict.accept()
                : LocalTxSubmitHandler.Verdict.reject(new byte[] {(byte) 0xF6}); // CBOR null
    Thread server =
        Thread.ofVirtual()
            .start(
                () -> {
                  NodeToClientHandshake.Result hs =
                      NodeToClientHandshake.respond(serverMux.responderChannel(HANDSHAKE), magic);
                  if (hs.accepted()) {
                    new LocalTxSubmissionServer(
                            serverMux.responderChannel(LOCAL_TX_SUBMISSION), handler)
                        .run();
                  }
                });

    NodeToClientHandshake.Result hs =
        NodeToClientHandshake.negotiate(clientMux.channel(HANDSHAKE), magic);
    assertTrue(hs.accepted(), "handshake accepted on the matching magic");
    assertTrue(hs.version() >= NodeToClientHandshake.MIN_VERSION);

    // A non-trivial tx item is accepted (both submissions are valid single CBOR items, as the wire
    // requires — here CBOR text strings stand in for the era-wrapped GenTx).
    LocalTxSubmissionMessage accepted =
        LocalTxSubmissionClient.submit(
            clientMux.channel(LOCAL_TX_SUBMISSION),
            new CborWriter().writeText("conway-tx").toByteArray());
    assertInstanceOf(LocalTxSubmissionMessage.AcceptTx.class, accepted);

    // A tiny tx item is rejected, carrying the server's reason verbatim.
    LocalTxSubmissionMessage rejected =
        LocalTxSubmissionClient.submit(
            clientMux.channel(LOCAL_TX_SUBMISSION), new CborWriter().writeText("").toByteArray());
    LocalTxSubmissionMessage.RejectTx reject =
        assertInstanceOf(LocalTxSubmissionMessage.RejectTx.class, rejected);
    assertArrayEquals(new byte[] {(byte) 0xF6}, reject.reason());

    LocalTxSubmissionClient.done(clientMux.channel(LOCAL_TX_SUBMISSION));
    server.interrupt();
  }

  @Test
  @Timeout(20)
  void refusesHandshakeOnNetworkMagicMismatch() throws IOException {
    connect();
    Thread.ofVirtual()
        .start(() -> NodeToClientHandshake.respond(serverMux.responderChannel(HANDSHAKE), 999));
    NodeToClientHandshake.Result hs =
        NodeToClientHandshake.negotiate(clientMux.channel(HANDSHAKE), 42);
    assertFalse(hs.accepted(), "a client on the wrong network magic is refused");
  }
}
