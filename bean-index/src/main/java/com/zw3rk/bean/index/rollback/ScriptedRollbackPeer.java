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
package com.zw3rk.bean.index.rollback;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** TCP N2N peer that serves a scripted ChainSync rollback plus BlockFetch for the same block window. */
public final class ScriptedRollbackPeer implements AutoCloseable {

  private final ServerSocket serverSocket;
  private final long networkMagic;
  private final RollbackWindowChainReader reader;
  private final Point rollbackPoint;
  private final int forwardCount;
  private final long rollbackDelayMillis;
  private final Consumer<String> eventSink;
  private final Set<Mux> activeMuxes = ConcurrentHashMap.newKeySet();
  private volatile Thread acceptThread;

  public ScriptedRollbackPeer(
      int port,
      long networkMagic,
      RollbackWindowChainReader reader,
      Point rollbackPoint,
      int forwardCount,
      long rollbackDelayMillis,
      Consumer<String> eventSink)
      throws IOException {
    if (forwardCount < 1) {
      throw new IllegalArgumentException("forwardCount must be at least 1");
    }
    if (forwardCount >= reader.windowSize()) {
      throw new IllegalArgumentException(
          "forwardCount "
              + forwardCount
              + " exceeds rollback window forward blocks "
              + (reader.windowSize() - 1));
    }
    this.serverSocket = new ServerSocket(port);
    this.networkMagic = networkMagic;
    this.reader = reader;
    this.rollbackPoint = rollbackPoint;
    this.forwardCount = forwardCount;
    this.rollbackDelayMillis = rollbackDelayMillis;
    this.eventSink = eventSink;
  }

  public void start() {
    if (acceptThread != null) {
      return;
    }
    acceptThread =
        Thread.ofVirtual()
            .name("bean-index-rollback-peer-accept")
            .start(
                () -> {
                  while (!serverSocket.isClosed()) {
                    try {
                      Socket socket = serverSocket.accept();
                      Thread.ofVirtual()
                          .name("bean-index-rollback-peer-connection")
                          .start(() -> serve(socket));
                    } catch (IOException e) {
                      if (!serverSocket.isClosed()) {
                        System.err.println("[rollback-driver] accept failed: " + e.getMessage());
                      }
                    }
                  }
                });
  }

  public int port() {
    return serverSocket.getLocalPort();
  }

  private void serve(Socket socket) {
    Mux mux = null;
    try (socket) {
      socket.setTcpNoDelay(true);
      socket.setKeepAlive(true);
      mux =
          new Mux(
              new StreamBearer(socket.getInputStream(), socket.getOutputStream()),
              Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
              Mux.N2N_PROTOCOLS);
      mux.peerLabel("rollback " + socket.getRemoteSocketAddress());
      activeMuxes.add(mux);
      mux.start();
      HandshakeResult handshake =
          HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), networkMagic, 0);
      if (handshake instanceof HandshakeResult.Accepted) {
        Mux liveMux = mux;
        Thread chainSync =
            startResponder(
                liveMux,
                new ScriptedRollbackChainSyncServer(
                        liveMux.responderChannel(MiniProtocolId.CHAIN_SYNC),
                        reader,
                        rollbackPoint,
                        forwardCount,
                        rollbackDelayMillis,
                        eventSink)
                    ::run);
        Thread blockFetch =
            startResponder(
                liveMux,
                new BlockFetchServer(liveMux.responderChannel(MiniProtocolId.BLOCK_FETCH), reader)
                    ::run);
        Thread keepAlive =
            startResponder(
                liveMux,
                new KeepAliveServer(liveMux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
        chainSync.join();
        blockFetch.join();
        keepAlive.join();
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (IOException | RuntimeException e) {
      if (!serverSocket.isClosed()) {
        System.err.println("[rollback-driver] peer connection dropped: " + e.getMessage());
      }
    } finally {
      if (mux != null) {
        mux.close();
        activeMuxes.remove(mux);
      }
    }
  }

  private static Thread startResponder(Mux mux, Runnable body) {
    return Thread.ofVirtual()
        .start(
            () -> {
              try {
                body.run();
              } finally {
                mux.close();
              }
            });
  }

  @Override
  public void close() {
    try {
      serverSocket.close();
    } catch (IOException ignored) {
      // Closing the drill peer is best-effort cleanup.
    }
    for (Mux mux : activeMuxes) {
      mux.close();
    }
    Thread thread = acceptThread;
    if (thread != null) {
      thread.interrupt();
    }
  }
}
