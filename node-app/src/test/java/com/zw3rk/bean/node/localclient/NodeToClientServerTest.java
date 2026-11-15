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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionMessage;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end Node-to-Client over a real Unix domain socket: the {@link NodeToClientServer} binds a
 * socket; a client connects, runs the N2C handshake, and submits a Conway transaction via
 * LocalTxSubmission — the path {@code cardano-cli transaction submit --socket-path …} drives. The
 * transaction must be accepted and land in the shared mempool.
 */
final class NodeToClientServerTest {

  private static final int HANDSHAKE = 0;
  private static final int LOCAL_TX_SUBMISSION = 6;

  /**
   * A standalone Conway tx [body, wits, true, null] with an empty witness set (relaxed-admissible).
   */
  private static byte[] standaloneConwayTx() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(new byte[32])
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0)) // a 29-byte address
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  @Timeout(30)
  void submitsAConwayTransactionOverTheUnixSocketIntoTheMempool() throws Exception {
    long magic = 42;
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    // A short path: Unix socket paths are length-limited (~104 bytes), so avoid a deep temp dir.
    Path socket = Path.of("/tmp", "cb-n2c-" + System.nanoTime() + ".sock");

    try (NodeToClientServer server = new NodeToClientServer(socket, magic, mempool)) {
      server.start();
      try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
        channel.connect(UnixDomainSocketAddress.of(socket));
        Mux mux =
            new Mux(
                new StreamBearer(
                    Channels.newInputStream(channel), Channels.newOutputStream(channel)));
        mux.start();

        NodeToClientHandshake.Result handshake =
            NodeToClientHandshake.negotiate(mux.channel(HANDSHAKE), magic);
        assertTrue(handshake.accepted(), "the node accepts the local client's handshake");

        byte[] genTx = GenTx.wrapConway(standaloneConwayTx());
        LocalTxSubmissionMessage verdict =
            LocalTxSubmissionClient.submit(mux.channel(LOCAL_TX_SUBMISSION), genTx);

        assertInstanceOf(
            LocalTxSubmissionMessage.AcceptTx.class,
            verdict,
            "a well-formed Conway tx is accepted over LocalTxSubmission");
        assertEquals(1, mempool.size(), "and it lands in the node's mempool");

        LocalTxSubmissionClient.done(mux.channel(LOCAL_TX_SUBMISSION));
        mux.close();
      }
    }
  }

  /**
   * HS-1: a client that connects but never completes the handshake must be dropped after the
   * handshake timeout — not pin an N2C slot indefinitely. Without the watchdog this hangs until the
   * {@code @Timeout} fires.
   */
  @Test
  @Timeout(15)
  void silentClientDroppedAfterHandshakeTimeout() throws Exception {
    Path socket = Path.of("/tmp", "cb-n2c-hs-" + System.nanoTime() + ".sock");
    try (NodeToClientServer server =
        new NodeToClientServer(socket, 42, Mempool.witnessesValid(1 << 20))) {
      server.handshakeTimeoutMillis(300); // shorten for the test
      server.start();
      try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
        channel.connect(UnixDomainSocketAddress.of(socket));
        // Send nothing. The server must close us after the handshake timeout, so this blocking read
        // returns EOF (-1) rather than parking forever.
        int eof = channel.read(ByteBuffer.allocate(1));
        assertEquals(-1, eof, "a silent client must be dropped (EOF) after the handshake timeout");
      }
    }
  }
}
