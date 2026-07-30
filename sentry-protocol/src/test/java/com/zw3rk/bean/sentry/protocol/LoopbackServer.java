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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A real-localhost-socket fake peer for outbound capture tests. Unlike piped streams, a TCP socket
 * survives short-lived writer threads (e.g. our HandshakeServer, which exits after one response) —
 * so the full duplex bundle (handshake + keepalive + tx-submission + chain responders) can run
 * without the "Write end dead" fragility of {@code PipedInputStream}. It also exercises the real
 * provider transport path the production agent uses. Accepts repeatedly, wiring {@code setup} onto
 * each accepted connection's server-side {@link Mux}.
 */
public final class LoopbackServer implements AutoCloseable {

  /** Wires the fake peer's responders/initiators onto an accepted connection's mux. */
  public interface Setup {
    void wire(Mux serverMux);
  }

  private final ServerSocket server;
  private final AtomicBoolean running = new AtomicBoolean(true);
  private final CopyOnWriteArrayList<Mux> muxes = new CopyOnWriteArrayList<>();

  private LoopbackServer(ServerSocket server) {
    this.server = server;
  }

  public static LoopbackServer start(Setup setup) {
    try {
      ServerSocket s = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
      LoopbackServer peer = new LoopbackServer(s);
      Thread.ofVirtual()
          .name("loopback-accept")
          .start(
              () -> {
                while (peer.running.get()) {
                  try {
                    Socket socket = s.accept();
                    Mux mux =
                        new Mux(
                            new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
                    peer.muxes.add(mux);
                    mux.start();
                    setup.wire(mux);
                  } catch (IOException closed) {
                    return; // server closed → stop accepting
                  }
                }
              });
      return peer;
    } catch (IOException e) {
      throw new UncheckedIOException("starting loopback server", e);
    }
  }

  public PeerAddress address() {
    return new PeerAddress(server.getInetAddress().getHostAddress(), server.getLocalPort());
  }

  @Override
  public void close() {
    running.set(false);
    muxes.forEach(Mux::close);
    try {
      server.close();
    } catch (IOException ignored) {
      // best effort
    }
  }
}
