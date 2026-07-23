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
package com.zw3rk.bean.index.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryMessage;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmitHandler;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

final class N2cClientTest {

  private static final long MAGIC = 42;
  private static final byte[] ACCEPTED_GEN_TX = genTx(6, "accepted");
  private static final byte[] REJECTED_GEN_TX = genTx(7, "rejected");
  private static final byte[] REJECT_REASON = new byte[] {(byte) 0x82, 0x00, (byte) 0xf6};

  @TempDir Path tempDir;

  @Test
  void ownsOnlyTheSharedNodeToClientSession() {
    List<Field> instanceFields =
        Arrays.stream(N2cClient.class.getDeclaredFields())
            .filter(field -> !Modifier.isStatic(field.getModifiers()))
            .toList();

    assertEquals(1, instanceFields.size(), "index adapter must not duplicate N2C lifecycle state");
    assertEquals(
        NodeToClientSession.class,
        instanceFields.getFirst().getType(),
        "the zw3rk facade must own the socket, mux, and handshake");
  }

  @Test
  @Timeout(20)
  void preservesNegotiatedVersionQueryAndSubmissionBytes() throws Exception {
    try (TestNode node = TestNode.serving(tempDir.resolve("serving.socket"), MAGIC);
        N2cClient client = N2cClient.connect(node.socketPath(), MAGIC)) {
      assertEquals(NodeToClientHandshake.MAX_VERSION, client.negotiatedVersion());

      byte[] query = new CborWriter().writeArrayHeader(1).writeUInt(5).toByteArray();
      assertArrayEquals(query, client.query(query));

      assertEquals(Optional.empty(), client.submitTx(ACCEPTED_GEN_TX));
      Optional<byte[]> rejected = client.submitTx(REJECTED_GEN_TX);
      assertTrue(rejected.isPresent());
      assertArrayEquals(REJECT_REASON, rejected.orElseThrow());
    }
  }

  @Test
  @Timeout(20)
  void preservesQueryFailureStageAndMessageThenReleases() throws Exception {
    try (TestNode node = TestNode.serving(tempDir.resolve("query-failure.socket"), MAGIC);
        N2cClient client = N2cClient.connect(node.socketPath(), MAGIC)) {
      IllegalStateException failure =
          assertThrows(IllegalStateException.class, () -> client.query(new byte[] {(byte) 0xf6}));
      assertEquals("LSQ query failed (code 2)", failure.getMessage());

      byte[] next = new CborWriter().writeUInt(7).toByteArray();
      assertArrayEquals(next, client.query(next), "failed query must still release the LSQ state");
    }
  }

  @Test
  @Timeout(20)
  void preservesAcquireFailureStageAndMessage() throws Exception {
    try (TestNode node = TestNode.acquireFailure(tempDir.resolve("acquire-failure.socket"))) {
      try (N2cClient client = N2cClient.connect(node.socketPath(), MAGIC)) {
        IllegalStateException failure =
            assertThrows(
                IllegalStateException.class,
                () -> client.query(new CborWriter().writeUInt(1).toByteArray()));
        assertEquals("LSQ acquire failed (code 1)", failure.getMessage());
      }
      assertTrue(node.awaitConnectionClosed(Duration.ofSeconds(3)));
    }
  }

  @Test
  @Timeout(20)
  void closeIsIdempotentAndClosesTheSessionSocket() throws Exception {
    try (TestNode node = TestNode.serving(tempDir.resolve("close.socket"), MAGIC)) {
      N2cClient client = N2cClient.connect(node.socketPath(), MAGIC);
      client.close();
      client.close();
      assertTrue(node.awaitConnectionClosed(Duration.ofSeconds(3)));
    }
  }

  private static byte[] genTx(int era, String body) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(era)
        .writeCborInCbor(new CborWriter().writeText(body).toByteArray())
        .toByteArray();
  }

  private static final class TestNode implements AutoCloseable {

    private static final int HANDSHAKE = 0;
    private static final int LOCAL_TX_SUBMISSION = 6;
    private static final int LOCAL_STATE_QUERY = 7;

    private final Path socketPath;
    private final ServerSocketChannel listener;
    private final Mode mode;
    private final CountDownLatch connectionClosed = new CountDownLatch(1);
    private final AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    private final Thread acceptThread;
    private volatile Mux serverMux;

    static TestNode serving(Path socketPath, long networkMagic) throws IOException {
      return new TestNode(socketPath, networkMagic, Mode.SERVING);
    }

    static TestNode acquireFailure(Path socketPath) throws IOException {
      return new TestNode(socketPath, MAGIC, Mode.ACQUIRE_FAILURE);
    }

    private TestNode(Path socketPath, long networkMagic, Mode mode) throws IOException {
      this.socketPath = socketPath;
      this.mode = mode;
      Files.deleteIfExists(socketPath);
      listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
      listener.bind(UnixDomainSocketAddress.of(socketPath));
      acceptThread =
          Thread.ofVirtual().name("index-n2c-test-node").start(() -> acceptAndServe(networkMagic));
    }

    Path socketPath() {
      return socketPath;
    }

    boolean awaitConnectionClosed(Duration timeout) throws InterruptedException {
      boolean closed = connectionClosed.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
      Throwable failure = serverFailure.get();
      if (failure != null) {
        throw new AssertionError("test N2C server failed", failure);
      }
      return closed;
    }

    private void acceptAndServe(long networkMagic) {
      try (SocketChannel socket = listener.accept()) {
        serverMux =
            new Mux(
                new StreamBearer(Channels.newInputStream(socket), Channels.newOutputStream(socket)),
                Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
                Mux.N2C_PROTOCOLS);
        serverMux.start();
        NodeToClientHandshake.Result handshake =
            NodeToClientHandshake.respond(serverMux.responderChannel(HANDSHAKE), networkMagic);
        if (!handshake.accepted()) {
          awaitMuxClose();
          return;
        }

        if (mode == Mode.ACQUIRE_FAILURE) {
          var queryChannel = serverMux.responderChannel(LOCAL_STATE_QUERY);
          LocalStateQueryMessage acquire = queryChannel.receive(LocalStateQuery::decode);
          if (!(acquire instanceof LocalStateQueryMessage.Acquire)) {
            throw new ProtocolException("expected strict LSQ Acquire, got " + acquire);
          }
          queryChannel.send(LocalStateQuery.failure(1));
          try {
            LocalStateQueryMessage unexpected = queryChannel.receive(LocalStateQuery::decode);
            throw new ProtocolException(
                "client advanced LSQ agency after Acquire failure: " + unexpected);
          } catch (MuxException expectedClose) {
            return;
          }
        }

        startResponder(
            new LocalTxSubmissionServer(
                    serverMux.responderChannel(LOCAL_TX_SUBMISSION),
                    tx ->
                        Arrays.equals(tx, ACCEPTED_GEN_TX)
                            ? LocalTxSubmitHandler.Verdict.accept()
                            : LocalTxSubmitHandler.Verdict.reject(REJECT_REASON))
                ::run);
        startResponder(
            new LocalStateQueryServer(
                    serverMux.responderChannel(LOCAL_STATE_QUERY),
                    query -> {
                      if (Arrays.equals(query, new byte[] {(byte) 0xf6})) {
                        throw new IllegalArgumentException("unsupported synthetic query");
                      }
                      return query.clone();
                    })
                ::run);
        awaitMuxClose();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (IOException expectedOnClose) {
        if (listener.isOpen()) {
          serverFailure.compareAndSet(null, expectedOnClose);
        }
      } catch (RuntimeException failure) {
        serverFailure.compareAndSet(null, failure);
      } finally {
        connectionClosed.countDown();
      }
    }

    private static void startResponder(Runnable responder) {
      Thread.ofVirtual().start(responder);
    }

    private void awaitMuxClose() throws InterruptedException {
      while (!serverMux.isClosed()) {
        Thread.sleep(5);
      }
    }

    @Override
    public void close() throws Exception {
      if (serverMux != null) {
        serverMux.close();
      }
      listener.close();
      acceptThread.interrupt();
      acceptThread.join(3_000);
      Files.deleteIfExists(socketPath);
      Throwable failure = serverFailure.get();
      if (failure != null) {
        throw new AssertionError("test N2C server failed", failure);
      }
    }

    private enum Mode {
      SERVING,
      ACQUIRE_FAILURE
    }
  }
}
