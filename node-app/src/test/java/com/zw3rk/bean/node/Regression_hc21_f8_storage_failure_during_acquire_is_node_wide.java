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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryServer;
import com.zw3rk.bean.storage.StorageException;
import com.zw3rk.bean.storage.StorageFailures;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC21 F8.6 (HARDEN review 2026-11-21): a storage failure is node-wide wherever it occurs (WS81
 * item 3, upstream {@code consensusRethrowPolicy}). A past-point acquire reads storage (the UTxO
 * pin, the chain store's headers), but only the Query path passed its failure to {@link
 * NodeFatal#failIfNodeWide}: a failure while acquiring ended the client's connection, and the node
 * ran on with a failing store. The fixture is {@code
 * Regression_ws81_storage_failure_serving_a_peer}'s.
 */
final class Regression_hc21_f8_storage_failure_during_acquire_is_node_wide {

  private static final int LOCAL_STATE_QUERY = 7;

  private final List<Integer> halts = new CopyOnWriteArrayList<>();
  private NodeFatal.Halter previousHalter;
  private Predicate<Throwable> previousClassifier;

  @BeforeEach
  void armAndClassify() {
    previousHalter = NodeFatal.arm(halts::add);
    previousClassifier = NodeFatal.classifyNodeWide(StorageFailures::isStorageFailure);
  }

  @AfterEach
  void restore() {
    NodeFatal.arm(previousHalter);
    NodeFatal.classifyNodeWide(previousClassifier);
  }

  /** (−) A storage failure while acquiring a point halts the node. */
  @Test
  @Timeout(30)
  void aStorageFailureWhileAcquiringHaltsTheNode() throws Exception {
    try (Muxes m = new Muxes()) {
      Thread.ofVirtual()
          .start(
              new LocalStateQueryServer(
                      m.server.responderChannel(LOCAL_STATE_QUERY), failing(diskReadFailed()))
                  ::run);
      MuxChannel lsq = m.client.channel(LOCAL_STATE_QUERY);
      lsq.send(LocalStateQuery.acquireVolatileTip());
      await(() -> !halts.isEmpty(), "the acquire's storage failure reaches NodeFatal");
      assertEquals(NodeFatal.EXIT_CODE, halts.get(0));
    }
  }

  /** (+) A failure that is not a storage failure still ends only the connection. */
  @Test
  @Timeout(30)
  void aNonStorageFailureWhileAcquiringEndsOnlyTheConnection() throws Exception {
    try (Muxes m = new Muxes()) {
      Thread server =
          Thread.ofVirtual()
              .start(
                  new LocalStateQueryServer(
                          m.server.responderChannel(LOCAL_STATE_QUERY),
                          failing(new IllegalStateException("no ledger state retained at x")))
                      ::run);
      MuxChannel lsq = m.client.channel(LOCAL_STATE_QUERY);
      lsq.send(LocalStateQuery.acquireVolatileTip());
      server.join(10_000);
      assertTrue(!server.isAlive(), "the server ended the connection");
      assertTrue(halts.isEmpty(), "not node-wide");
    }
  }

  /** A handler whose acquire throws {@code failure} (as a failing past-point capture does). */
  private static LocalStateQueryHandler failing(RuntimeException failure) {
    return new LocalStateQueryHandler() {
      @Override
      public byte[] answer(byte[] queryCbor) {
        throw new AssertionError("no query is sent");
      }

      @Override
      public Acquisition acquireSession(byte[] pointCbor, boolean immutableTip) {
        throw failure;
      }
    };
  }

  private static StorageException diskReadFailed() {
    return new StorageException(
        "reading block 7 failed", new IOException("injected: Input/output error"));
  }

  private static void await(BooleanSupplier cond, String what) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within 10 s: " + what);
      }
      Thread.sleep(20);
    }
  }

  private static final class Muxes implements AutoCloseable {
    final Mux client;
    final Mux server;
    private final ServerSocket listener;
    private final Socket clientSocket;
    private final Socket serverSocket;

    Muxes() throws IOException {
      listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      clientSocket = new Socket(listener.getInetAddress(), listener.getLocalPort());
      serverSocket = listener.accept();
      client =
          new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
      server =
          new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
      client.start();
      server.start();
    }

    @Override
    public void close() throws IOException {
      client.close();
      server.close();
      clientSocket.close();
      serverSocket.close();
      listener.close();
    }
  }
}
