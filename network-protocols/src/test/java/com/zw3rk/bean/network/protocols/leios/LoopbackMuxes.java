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
package com.zw3rk.bean.network.protocols.leios;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * A connected pair of {@link Mux}es over a <b>loopback TCP socket pair</b> — the same bearer the
 * real node uses ({@code Mux.connectTcp}). Used by the Leios driver loopback tests instead of
 * {@code PipedInputStream}: piped streams track the writer <em>thread</em> and throw {@code "Write
 * end dead"} once it terminates, which a driver that correctly ends on {@code Done} (a short-lived
 * thread) trips when test classes run together. TCP buffers in the kernel and gives a clean EOF on
 * close, so it is robust to writer-thread lifecycle.
 */
final class LoopbackMuxes implements AutoCloseable {

  final Mux client;
  final Mux server;
  private final ServerSocket listener;
  private final Socket clientSocket;
  private final Socket serverSocket;

  LoopbackMuxes() throws IOException {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    clientSocket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    serverSocket = listener.accept();
    clientSocket.setTcpNoDelay(true);
    serverSocket.setTcpNoDelay(true);
    client =
        new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
    server =
        new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
    client.start();
    server.start();
  }

  @Override
  public void close() {
    client.close();
    server.close();
    closeQuietly(clientSocket);
    closeQuietly(serverSocket);
    closeQuietly(listener);
  }

  private static void closeQuietly(java.io.Closeable c) {
    try {
      c.close();
    } catch (IOException ignored) {
      // best-effort teardown
    }
  }
}
