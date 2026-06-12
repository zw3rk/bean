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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.Semaphore;

/**
 * A Node-to-Node relay: it listens for inbound peers and serves each our chain. Per accepted
 * connection it muxes the socket, runs the handshake responder, and — once a version is agreed —
 * serves ChainSync and BlockFetch from the shared {@link ChainReader} and (when a {@link
 * TxConsumer} is configured) pulls the peer's mempool via the TxSubmission2 consumer (each protocol
 * on its own virtual thread). The connection is dropped when the peer disconnects (the mux closes
 * its channels) or the handshake is refused.
 *
 * <p>Each connection is its own mux, so a peer that purely initiates and a relay that purely
 * responds route correctly by mini-protocol id; full bidirectional (M-bit) operation on a single
 * connection is a later refinement.
 */
public final class RelayServer implements AutoCloseable {

  /**
   * Maximum simultaneous inbound connections (MUX-7). The accept loop refuses (and closes) further
   * sockets beyond this, so a connection-flood — each connection costing an ingress thread plus
   * per-protocol serving threads and reassembly buffers — cannot exhaust memory/threads. N2N is
   * unauthenticated, so this is the only gate on the inbound surface.
   */
  private static final int MAX_CONNECTIONS = 256;

  private final ServerSocket serverSocket;
  private final long networkMagic;
  private final ChainReader reader;
  private final TxConsumer txConsumer; // nullable: when set, pull peers' txs via TxSubmission2
  private final Semaphore connectionSlots = new Semaphore(MAX_CONNECTIONS);
  private volatile boolean running = true;

  public RelayServer(int port, long networkMagic, ChainReader reader) throws IOException {
    this(port, networkMagic, reader, null);
  }

  /**
   * As {@link #RelayServer(int, long, ChainReader)}, but also runs the TxSubmission2 consumer on
   * each peer — pulling the peer's mempool transactions into {@code txConsumer}.
   */
  public RelayServer(int port, long networkMagic, ChainReader reader, TxConsumer txConsumer)
      throws IOException {
    this.serverSocket = new ServerSocket(port);
    this.networkMagic = networkMagic;
    this.reader = reader;
    this.txConsumer = txConsumer;
  }

  /** The bound port (useful when constructed with port 0 for an ephemeral port). */
  public int port() {
    return serverSocket.getLocalPort();
  }

  /** Begin accepting connections on a virtual thread. */
  public void start() {
    Thread.ofVirtual().name("relay-accept").start(this::acceptLoop);
  }

  private void acceptLoop() {
    while (running) {
      Socket socket;
      try {
        socket = serverSocket.accept();
      } catch (IOException e) {
        if (!running || serverSocket.isClosed()) {
          return; // intentional shutdown (close() set running=false and closed the socket)
        }
        // A transient accept() error must not silently kill the relay: log and keep listening.
        System.err.println("relay: accept failed, continuing to listen: " + e);
        continue;
      }
      // MUX-7: bound concurrent connections. Beyond the cap, refuse (close) the socket rather than
      // spawning unbounded per-connection threads/buffers.
      if (!connectionSlots.tryAcquire()) {
        System.err.println("relay: at connection cap (" + MAX_CONNECTIONS + "), refusing peer");
        try {
          socket.close();
        } catch (IOException ignored) {
          // best-effort
        }
        continue;
      }
      Thread.ofVirtual().start(() -> serve(socket));
    }
  }

  private void serve(Socket socket) {
    Mux mux = null;
    try {
      socket.setTcpNoDelay(true);
      socket.setKeepAlive(true); // OS-level dead-peer detection (MUX-3, partial)
      mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
      mux.start();
      // We are the responder (server) on every mini-protocol: send M=1, receive the peer's M=0.
      HandshakeResult handshake =
          HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), networkMagic);
      if (handshake instanceof HandshakeResult.Accepted) {
        Thread chainSync =
            Thread.ofVirtual()
                .start(
                    new ChainSyncServer(mux.responderChannel(MiniProtocolId.CHAIN_SYNC), reader)
                        ::run);
        Thread blockFetch =
            Thread.ofVirtual()
                .start(
                    new BlockFetchServer(mux.responderChannel(MiniProtocolId.BLOCK_FETCH), reader)
                        ::run);
        // Always answer KeepAlive so peers' liveness probes are echoed and they do not drop us.
        Thread keepAlive =
            Thread.ofVirtual()
                .start(new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
        // When a tx sink is configured, also run the TxSubmission2 consumer (responder): pull the
        // peer's mempool transactions into it. The peer's provider (initiator) drives the supply.
        Thread txSubmission =
            txConsumer == null
                ? null
                : Thread.ofVirtual()
                    .start(
                        new TxSubmission2Server(
                                mux.responderChannel(MiniProtocolId.TX_SUBMISSION2), txConsumer)
                            ::run);
        chainSync.join(); // all return when the peer disconnects (mux channels close)
        blockFetch.join();
        keepAlive.join();
        if (txSubmission != null) {
          txSubmission.join();
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt(); // shutdown signal: preserve the interrupt status
    } catch (IOException e) {
      // A peer connection error (typically the peer disconnecting) — drop just this connection;
      // the finally closes the mux + socket. Do not interrupt this serving thread. A one-line trace
      // distinguishes a genuine I/O fault (e.g. a malformed message) from a clean disconnect.
      System.err.println(
          "relay peer connection dropped: "
              + (e.getMessage() != null ? e.getMessage() : e.toString()));
    } finally {
      if (mux != null) {
        mux.close();
      }
      try {
        socket.close();
      } catch (IOException ignored) {
        // already closing
      }
      connectionSlots.release(); // free the connection slot (MUX-7)
    }
  }

  @Override
  public void close() {
    running = false;
    try {
      serverSocket.close();
    } catch (IOException ignored) {
      // already closed
    }
  }
}
