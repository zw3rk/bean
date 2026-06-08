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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryServer;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmitHandler;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The Node-to-Client server: a local node socket (a Unix domain socket) that a local client such as
 * {@code cardano-cli} connects to. Per accepted connection it muxes the socket, runs the N2C
 * handshake responder, and — once a version is agreed — serves LocalTxSubmission, unwrapping each
 * submitted GenTx and admitting it to the shared {@link Mempool} (so it can then be forged and
 * diffused over N2N). Each connection and each mini-protocol runs on its own virtual thread.
 *
 * <p>N2C numbers its mini-protocols independently of N2N: Handshake = 0, LocalTxSubmission = 6.
 */
public final class NodeToClientServer implements AutoCloseable {

  /** N2C mini-protocol ids. */
  private static final int HANDSHAKE = 0;

  private static final int LOCAL_TX_SUBMISSION = 6;

  private static final int LOCAL_STATE_QUERY = 7;

  private static final int LOCAL_TX_MONITOR = 9;

  private final ServerSocketChannel serverChannel;
  private final Path socketPath;
  private final long networkMagic;
  private final Mempool mempool;
  private final LocalStateQueryHandler queryHandler;
  private volatile boolean running = true;

  /** Serve submission only; LocalStateQuery rejects every query (for a submit-only node). */
  public NodeToClientServer(Path socketPath, long networkMagic, Mempool mempool)
      throws IOException {
    this(
        socketPath,
        networkMagic,
        mempool,
        q -> {
          throw new IllegalStateException("no LocalStateQuery handler configured");
        });
  }

  public NodeToClientServer(
      Path socketPath, long networkMagic, Mempool mempool, LocalStateQueryHandler queryHandler)
      throws IOException {
    this.socketPath = socketPath;
    this.networkMagic = networkMagic;
    this.mempool = mempool;
    this.queryHandler = queryHandler;
    Files.deleteIfExists(socketPath); // a stale socket from a previous run would block the bind
    this.serverChannel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
    serverChannel.bind(UnixDomainSocketAddress.of(socketPath));
  }

  /** The Unix socket path clients (and {@code cardano-cli --socket-path}) connect to. */
  public Path socketPath() {
    return socketPath;
  }

  /** Begin accepting local-client connections on a virtual thread. */
  public void start() {
    Thread.ofVirtual().name("n2c-accept").start(this::acceptLoop);
  }

  private void acceptLoop() {
    while (running) {
      SocketChannel channel;
      try {
        channel = serverChannel.accept();
      } catch (IOException e) {
        if (!running || !serverChannel.isOpen()) {
          return; // intentional shutdown
        }
        System.err.println("n2c: accept failed, continuing to listen: " + e);
        continue;
      }
      Thread.ofVirtual().start(() -> serve(channel));
    }
  }

  private void serve(SocketChannel channel) {
    Mux mux = null;
    try {
      mux =
          new Mux(
              new StreamBearer(
                  Channels.newInputStream(channel), Channels.newOutputStream(channel)));
      mux.start();
      NodeToClientHandshake.Result handshake =
          NodeToClientHandshake.respond(mux.responderChannel(HANDSHAKE), networkMagic);
      if (handshake.accepted()) {
        // A client uses LocalTxSubmission (submit) or LocalStateQuery (query) — usually one per
        // connection; serve both on virtual threads and wait. Each returns when the peer
        // disconnects (the mux closes every channel), mirroring the N2N RelayServer.
        Mux ready = mux;
        Thread submission =
            Thread.ofVirtual()
                .start(
                    new LocalTxSubmissionServer(
                            ready.responderChannel(LOCAL_TX_SUBMISSION), this::admit)
                        ::run);
        Thread stateQuery =
            Thread.ofVirtual()
                .start(
                    new LocalStateQueryServer(
                            ready.responderChannel(LOCAL_STATE_QUERY), queryHandler)
                        ::run);
        Thread txMonitor =
            Thread.ofVirtual()
                .start(
                    new LocalTxMonitorServer(
                            ready.responderChannel(LOCAL_TX_MONITOR), new MempoolTxMonitor(mempool))
                        ::run);
        submission.join();
        stateQuery.join();
        txMonitor.join();
      }
    } catch (RuntimeException dropped) {
      // a client error / disconnect: drop just this connection (the finally cleans up)
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt(); // shutdown signal: preserve the interrupt status
    } finally {
      if (mux != null) {
        mux.close();
      }
      try {
        channel.close();
      } catch (IOException ignored) {
        // already closing
      }
    }
  }

  /** Unwrap a submitted GenTx and admit it to the mempool, mapping the outcome to the protocol. */
  private LocalTxSubmitHandler.Verdict admit(byte[] genTx) {
    byte[] standaloneTx = GenTx.extractStandaloneTx(genTx);
    Mempool.Result result = mempool.admit(standaloneTx);
    if (result instanceof Mempool.Accepted) {
      return LocalTxSubmitHandler.Verdict.accept();
    }
    String reason = result instanceof Mempool.Rejected r ? r.reason() : "rejected";
    // The reject reason should be the era's ApplyTxErr; until that is modelled we carry the
    // human-readable reason as a CBOR text string (the accept path — a valid tx — is unaffected).
    return LocalTxSubmitHandler.Verdict.reject(new CborWriter().writeText(reason).toByteArray());
  }

  @Override
  public void close() {
    running = false;
    try {
      serverChannel.close();
    } catch (IOException ignored) {
      // already closed
    }
    try {
      Files.deleteIfExists(socketPath);
    } catch (IOException ignored) {
      // best-effort cleanup
    }
  }
}
