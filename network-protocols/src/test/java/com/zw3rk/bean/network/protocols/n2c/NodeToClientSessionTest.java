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
package com.zw3rk.bean.network.protocols.n2c;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localchainsync.LocalChainSyncServer;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryServer;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorHandler;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmitHandler;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

final class NodeToClientSessionTest {

  private static final long MAGIC = 42;
  private static final byte[] ACCEPTED_GEN_TX = genTx(6, "accepted");
  private static final byte[] REJECTED_GEN_TX = genTx(7, "rejected");
  private static final byte[] REJECT_REASON = new byte[] {(byte) 0x82, 0x00, (byte) 0xf6};
  private static final byte[] MONITORED_GEN_TX = genTx(6, "pending");
  private static final byte[] BLOCK = new byte[] {(byte) 0x82, 0x01, (byte) 0x80};
  private static final Point BLOCK_POINT = Point.at(10, new byte[] {1, 2, 3});

  @TempDir Path tempDir;

  @Test
  @Timeout(20)
  void acceptedSessionExposesAllTypedCapabilitiesAndPreservesRawBytes() throws Exception {
    try (TestNode node = TestNode.serving(tempDir.resolve("accepted.socket"), MAGIC);
        NodeToClientSession session = NodeToClientSession.connect(node.socketPath(), MAGIC)) {
      assertTrue(session.negotiatedVersion() >= NodeToClientHandshake.MIN_VERSION);
      assertEquals(MAGIC, session.networkMagic());

      byte[] query = new CborWriter().writeArrayHeader(1).writeUInt(5).toByteArray();
      NodeToClientSession.QueryResult.Success queryResult =
          assertInstanceOf(NodeToClientSession.QueryResult.Success.class, session.query(query));
      assertArrayEquals(query, queryResult.resultCbor());
      query[0] = 0;
      assertFalse(Arrays.equals(query, queryResult.resultCbor()), "query result is defensively held");

      NodeToClientSession.SubmissionResult.Accepted accepted =
          assertInstanceOf(
              NodeToClientSession.SubmissionResult.Accepted.class,
              session.submit(ACCEPTED_GEN_TX));
      assertArrayEquals(ACCEPTED_GEN_TX, accepted.genTxCbor());

      NodeToClientSession.SubmissionResult.Rejected rejected =
          assertInstanceOf(
              NodeToClientSession.SubmissionResult.Rejected.class,
              session.submit(REJECTED_GEN_TX));
      assertArrayEquals(REJECTED_GEN_TX, rejected.genTxCbor());
      assertArrayEquals(REJECT_REASON, rejected.reasonCbor());

      NodeToClientSession.Monitor monitor = session.monitor();
      assertEquals(99, monitor.acquire().slotNo());
      assertEquals(new NodeToClientSession.MempoolSize(1_000, 123, 1), monitor.size());
      assertArrayEquals(MONITORED_GEN_TX, monitor.nextTransaction().orElseThrow());
      assertTrue(monitor.nextTransaction().isEmpty());
      monitor.release();

      ChainSyncMessage.IntersectFound intersection =
          assertInstanceOf(
              ChainSyncMessage.IntersectFound.class,
              session.chainSync().findIntersect(List.of(Point.ORIGIN)));
      assertEquals(Point.ORIGIN, intersection.point());
      assertInstanceOf(ChainSyncMessage.RollBackward.class, session.chainSync().requestNext());
      ChainSyncMessage.RollForward forward =
          assertInstanceOf(ChainSyncMessage.RollForward.class, session.chainSync().requestNext());
      assertArrayEquals(new CborWriter().writeCborInCbor(BLOCK).toByteArray(), forward.header());
    }
  }

  @Test
  @Timeout(20)
  void queryFailureIsTypedAndReleasesTheSessionForTheNextQuery() throws Exception {
    try (TestNode node = TestNode.serving(tempDir.resolve("query.socket"), MAGIC);
        NodeToClientSession session = NodeToClientSession.connect(node.socketPath(), MAGIC)) {
      NodeToClientSession.QueryResult.Failure failed =
          assertInstanceOf(
              NodeToClientSession.QueryResult.Failure.class,
              session.query(new byte[] {(byte) 0xf6}));
      assertEquals(NodeToClientSession.QueryStage.QUERY, failed.stage());
      assertEquals(2, failed.code());

      byte[] next = new CborWriter().writeUInt(7).toByteArray();
      NodeToClientSession.QueryResult.Success succeeded =
          assertInstanceOf(NodeToClientSession.QueryResult.Success.class, session.query(next));
      assertArrayEquals(next, succeeded.resultCbor());
    }
  }

  @Test
  @Timeout(20)
  void refusedHandshakeFailsAndClosesTheUnixSocket() throws Exception {
    try (TestNode node = TestNode.serving(tempDir.resolve("refused.socket"), MAGIC + 1)) {
      IOException refused =
          assertThrows(
              IOException.class, () -> NodeToClientSession.connect(node.socketPath(), MAGIC));
      assertTrue(refused.getMessage().contains("handshake refused"), refused::getMessage);
      assertTrue(node.awaitConnectionClosed(Duration.ofSeconds(3)));
    }
  }

  @Test
  @Timeout(20)
  void interruptingAStalledHandshakeCancelsAndClosesTheUnixSocket() throws Exception {
    AtomicReference<Throwable> outcome = new AtomicReference<>();
    AtomicBoolean interruptRestored = new AtomicBoolean();
    try (TestNode node = TestNode.stalling(tempDir.resolve("stalled.socket"))) {
      Thread connector =
          Thread.ofVirtual()
              .name("test-n2c-connect")
              .start(
                  () -> {
                    try {
                      NodeToClientSession.connect(node.socketPath(), MAGIC);
                      outcome.set(new AssertionError("stalled handshake unexpectedly completed"));
                    } catch (Throwable failure) {
                      outcome.set(failure);
                      interruptRestored.set(Thread.currentThread().isInterrupted());
                    }
                  });
      assertTrue(node.awaitAccepted(Duration.ofSeconds(3)));
      connector.interrupt();
      connector.join(3_000);

      assertFalse(connector.isAlive(), "interrupted connect must return");
      assertInstanceOf(InterruptedIOException.class, outcome.get());
      assertTrue(interruptRestored.get(), "connect restores the caller's interrupt status");
      assertTrue(node.awaitConnectionClosed(Duration.ofSeconds(3)));
    }
  }

  @Test
  @Timeout(20)
  void missingSocketFailsAndCloseIsIdempotentAndFailClosed() throws Exception {
    assertThrows(
        IOException.class,
        () -> NodeToClientSession.connect(tempDir.resolve("missing.socket"), MAGIC));

    try (TestNode node = TestNode.serving(tempDir.resolve("close.socket"), MAGIC)) {
      NodeToClientSession session = NodeToClientSession.connect(node.socketPath(), MAGIC);
      session.close();
      session.close();
      assertTrue(session.isClosed());
      assertThrows(
          IllegalStateException.class,
          () -> session.query(new CborWriter().writeUInt(1).toByteArray()));
      assertThrows(IllegalStateException.class, () -> session.submit(ACCEPTED_GEN_TX));
      assertThrows(IllegalStateException.class, () -> session.monitor().acquire());
      assertTrue(node.awaitConnectionClosed(Duration.ofSeconds(3)));
    }
  }

  @Test
  void exportedSignaturesDoNotLeakRawTransportHandshakeOrProtocolMessages() {
    assertTrue(Modifier.isPublic(NodeToClientSession.class.getModifiers()));
    assertTrue(Modifier.isFinal(NodeToClientSession.class.getModifiers()));

    Set<String> forbiddenPrefixes =
        Set.of(
            "com.zw3rk.bean.network.mux.",
            "com.zw3rk.bean.network.protocols.handshake.",
            "com.zw3rk.bean.network.protocols.localstatequery.",
            "com.zw3rk.bean.network.protocols.localtxmonitor.",
            "com.zw3rk.bean.network.protocols.localtxsubmission.");
    Predicate<Class<?>> forbidden =
        type -> forbiddenPrefixes.stream().anyMatch(type.getName()::startsWith);

    List<Class<?>> surface = new ArrayList<>();
    surface.add(NodeToClientSession.class);
    surface.addAll(List.of(NodeToClientSession.class.getClasses()));
    for (Class<?> type : surface) {
      for (Method method : type.getDeclaredMethods()) {
        if (Modifier.isPublic(method.getModifiers())) {
          assertTypeBoundary(method.getGenericReturnType(), forbidden, method.toString());
          for (Type parameter : method.getGenericParameterTypes()) {
            assertTypeBoundary(parameter, forbidden, method.toString());
          }
        }
      }
      for (Constructor<?> constructor : type.getDeclaredConstructors()) {
        if (Modifier.isPublic(constructor.getModifiers())) {
          for (Type parameter : constructor.getGenericParameterTypes()) {
            assertTypeBoundary(parameter, forbidden, constructor.toString());
          }
        }
      }
    }
  }

  private static void assertTypeBoundary(
      Type type, Predicate<Class<?>> forbidden, String declaration) {
    if (type instanceof Class<?> klass) {
      assertFalse(forbidden.test(klass), () -> declaration + " leaks " + klass.getName());
      if (klass.isArray()) {
        assertTypeBoundary(klass.getComponentType(), forbidden, declaration);
      }
    } else if (type instanceof ParameterizedType parameterized) {
      assertTypeBoundary(parameterized.getRawType(), forbidden, declaration);
      for (Type argument : parameterized.getActualTypeArguments()) {
        assertTypeBoundary(argument, forbidden, declaration);
      }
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
    private static final int LOCAL_CHAIN_SYNC = 5;
    private static final int LOCAL_TX_SUBMISSION = 6;
    private static final int LOCAL_STATE_QUERY = 7;
    private static final int LOCAL_TX_MONITOR = 9;

    private final Path socketPath;
    private final ServerSocketChannel listener;
    private final long networkMagic;
    private final boolean stall;
    private final CountDownLatch accepted = new CountDownLatch(1);
    private final CountDownLatch connectionClosed = new CountDownLatch(1);
    private final AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    private final Thread acceptThread;
    private volatile Mux serverMux;

    static TestNode serving(Path socketPath, long networkMagic) throws IOException {
      return new TestNode(socketPath, networkMagic, false);
    }

    static TestNode stalling(Path socketPath) throws IOException {
      return new TestNode(socketPath, MAGIC, true);
    }

    private TestNode(Path socketPath, long networkMagic, boolean stall) throws IOException {
      this.socketPath = socketPath;
      this.networkMagic = networkMagic;
      this.stall = stall;
      Files.deleteIfExists(socketPath);
      listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
      listener.bind(UnixDomainSocketAddress.of(socketPath));
      acceptThread =
          Thread.ofVirtual().name("test-n2c-server").start(this::acceptAndServe);
    }

    Path socketPath() {
      return socketPath;
    }

    boolean awaitAccepted(Duration timeout) throws InterruptedException {
      return accepted.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    boolean awaitConnectionClosed(Duration timeout) throws InterruptedException {
      boolean closed = connectionClosed.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
      Throwable failure = serverFailure.get();
      if (failure != null) {
        throw new AssertionError("test N2C server failed", failure);
      }
      return closed;
    }

    private void acceptAndServe() {
      try (SocketChannel socket = listener.accept()) {
        accepted.countDown();
        if (stall) {
          ByteBuffer sink = ByteBuffer.allocate(256);
          while (socket.read(sink) >= 0) {
            sink.clear();
          }
          return;
        }

        serverMux =
            new Mux(
                new StreamBearer(
                    Channels.newInputStream(socket), Channels.newOutputStream(socket)),
                Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
                Mux.N2C_PROTOCOLS);
        serverMux.start();
        NodeToClientHandshake.Result handshake =
            NodeToClientHandshake.respond(serverMux.responderChannel(HANDSHAKE), networkMagic);
        if (!handshake.accepted()) {
          return;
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
        startResponder(
            new LocalTxMonitorServer(
                    serverMux.responderChannel(LOCAL_TX_MONITOR),
                    () ->
                        new LocalTxMonitorHandler.Snapshot(
                            99,
                            List.of(MONITORED_GEN_TX),
                            List.of(new byte[] {1}),
                            1_000,
                            123))
                ::run);
        startResponder(
            new LocalChainSyncServer(
                    serverMux.responderChannel(LOCAL_CHAIN_SYNC), new SingleBlockReader())
                ::run);

        while (!serverMux.isClosed()) {
          Thread.sleep(5);
        }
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
  }

  private static final class SingleBlockReader implements ChainReader {

    @Override
    public Tip tip() {
      return new Tip(BLOCK_POINT, 1);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return points.contains(Point.ORIGIN) ? Optional.of(Point.ORIGIN) : Optional.empty();
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return cursor.equals(Point.ORIGIN)
          ? Optional.of(new ServedHeader(BLOCK_POINT, new byte[] {1}))
          : Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return point.equals(BLOCK_POINT) ? Optional.of(BLOCK) : Optional.empty();
    }
  }
}
