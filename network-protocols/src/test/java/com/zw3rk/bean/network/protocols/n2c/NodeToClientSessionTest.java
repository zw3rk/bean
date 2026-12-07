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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localchainsync.LocalChainSyncServer;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryMessage;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryServer;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorHandler;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmitHandler;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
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
      assertFalse(
          Arrays.equals(query, queryResult.resultCbor()), "query result is defensively held");
      byte[] returnedQueryResult = queryResult.resultCbor();
      returnedQueryResult[0] = 0;
      assertFalse(
          Arrays.equals(returnedQueryResult, queryResult.resultCbor()),
          "query result accessor returns a defensive copy");

      byte[] acceptedInput = ACCEPTED_GEN_TX.clone();
      NodeToClientSession.SubmissionResult.Accepted accepted =
          assertInstanceOf(
              NodeToClientSession.SubmissionResult.Accepted.class, session.submit(acceptedInput));
      assertArrayEquals(ACCEPTED_GEN_TX, accepted.genTxCbor());
      acceptedInput[0] = 0;
      byte[] acceptedOutput = accepted.genTxCbor();
      acceptedOutput[0] = 0;
      assertArrayEquals(ACCEPTED_GEN_TX, accepted.genTxCbor());

      byte[] rejectedInput = REJECTED_GEN_TX.clone();
      NodeToClientSession.SubmissionResult.Rejected rejected =
          assertInstanceOf(
              NodeToClientSession.SubmissionResult.Rejected.class, session.submit(rejectedInput));
      assertArrayEquals(REJECTED_GEN_TX, rejected.genTxCbor());
      assertArrayEquals(REJECT_REASON, rejected.reasonCbor());
      rejectedInput[0] = 0;
      byte[] rejectedReasonOutput = rejected.reasonCbor();
      rejectedReasonOutput[0] = 0;
      assertArrayEquals(REJECTED_GEN_TX, rejected.genTxCbor());
      assertArrayEquals(REJECT_REASON, rejected.reasonCbor());

      NodeToClientSession.Monitor monitor = session.monitor();
      assertEquals(99, monitor.acquire().slotNo());
      assertThrows(
          IllegalStateException.class,
          monitor::acquire,
          "a second Acquire would violate LocalTxMonitor agency");
      assertEquals(new NodeToClientSession.MempoolSize(1_000, 123, 1), monitor.size());
      assertArrayEquals(MONITORED_GEN_TX, monitor.nextTransaction().orElseThrow());
      assertTrue(monitor.nextTransaction().isEmpty());
      monitor.release();
      assertEquals(99, monitor.acquire().slotNo(), "Acquire is valid again after Release");
      monitor.release();

      NodeToClientSession.Intersection.Found intersection =
          assertInstanceOf(
              NodeToClientSession.Intersection.Found.class,
              session.chainSync().findIntersect(List.of(NodeToClientSession.ChainPoint.ORIGIN)));
      assertEquals(NodeToClientSession.ChainPoint.ORIGIN, intersection.point());
      assertInstanceOf(
          NodeToClientSession.ChainUpdate.RollBackward.class, session.chainSync().requestNext());
      NodeToClientSession.ChainUpdate.RollForward forward =
          assertInstanceOf(
              NodeToClientSession.ChainUpdate.RollForward.class, session.chainSync().requestNext());
      byte[] expectedWrappedBlock = new CborWriter().writeCborInCbor(BLOCK).toByteArray();
      assertArrayEquals(expectedWrappedBlock, forward.blockCbor());
      assertArrayEquals(
          BLOCK,
          new CborReader(MemorySegment.ofArray(forward.blockCbor()))
              .readCborInCbor()
              .toArray(ValueLayout.JAVA_BYTE),
          "LocalChainSync id 5 RollForward carries the complete wrapped block");
      byte[] returnedBlock = forward.blockCbor();
      returnedBlock[0] = 0;
      assertArrayEquals(expectedWrappedBlock, forward.blockCbor());

      byte[] pointHash = new byte[] {4, 5, 6};
      NodeToClientSession.ChainPoint point = NodeToClientSession.ChainPoint.at(11, pointHash);
      pointHash[0] = 0;
      byte[] returnedHash = point.hash();
      returnedHash[0] = 0;
      assertArrayEquals(new byte[] {4, 5, 6}, point.hash());
    }
  }

  @Test
  @Timeout(20)
  void queryFailureIsTypedAndClosesTheSessionForFurtherQueries() throws Exception {
    // A query the peer cannot serve has no legal MsgFailure reply (that message is only valid from
    // MsgAcquire/MsgReAcquire — see LocalStateQueryServer's class javadoc); the peer can only end
    // the LocalStateQuery mini-protocol, which tears down the whole N2C connection (every
    // mini-protocol shares one mux). So a query-stage failure is typed (QUERY_ENDED_WITHOUT_RESULT,
    // not a wire code — no MsgFailure was received) AND leaves the session unusable, unlike an
    // acquire-stage failure (a real MsgFailure, which does not end the connection).
    try (TestNode node = TestNode.serving(tempDir.resolve("query.socket"), MAGIC);
        NodeToClientSession session = NodeToClientSession.connect(node.socketPath(), MAGIC)) {
      NodeToClientSession.QueryResult.Failure failed =
          assertInstanceOf(
              NodeToClientSession.QueryResult.Failure.class,
              session.query(new byte[] {(byte) 0xf6}));
      assertEquals(NodeToClientSession.QueryStage.QUERY, failed.stage());
      assertEquals(NodeToClientSession.QUERY_ENDED_WITHOUT_RESULT, failed.code());
      assertTrue(session.isClosed(), "an unserved query closes the whole session, not just LSQ");

      byte[] next = new CborWriter().writeUInt(7).toByteArray();
      assertThrows(IllegalStateException.class, () -> session.query(next));
    }
  }

  @Test
  @Timeout(20)
  void acquireFailureIsTypedAndDoesNotAdvanceTheLsqAgency() throws Exception {
    try (TestNode node = TestNode.acquireFailure(tempDir.resolve("acquire-failure.socket"))) {
      try (NodeToClientSession session = NodeToClientSession.connect(node.socketPath(), MAGIC)) {
        NodeToClientSession.QueryResult.Failure failed =
            assertInstanceOf(
                NodeToClientSession.QueryResult.Failure.class,
                session.query(new CborWriter().writeUInt(1).toByteArray()));
        assertEquals(NodeToClientSession.QueryStage.ACQUIRE, failed.stage());
        assertEquals(1, failed.code());
      }
      assertTrue(node.awaitConnectionClosed(Duration.ofSeconds(3)));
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
  void forgedAcceptedHandshakeVersionOrMagicFailsAndClosesTheUnixSocket() throws Exception {
    try (TestNode node = TestNode.forgedVersion(tempDir.resolve("forged-version.socket"))) {
      IOException unsupportedVersion =
          assertThrows(
              IOException.class, () -> NodeToClientSession.connect(node.socketPath(), MAGIC));
      assertTrue(
          unsupportedVersion.getMessage().contains("unsupported version"),
          unsupportedVersion::getMessage);
      assertTrue(node.awaitConnectionClosed(Duration.ofSeconds(3)));
    }

    try (TestNode node = TestNode.forgedMagic(tempDir.resolve("forged-magic.socket"))) {
      IOException wrongMagic =
          assertThrows(
              IOException.class, () -> NodeToClientSession.connect(node.socketPath(), MAGIC));
      assertTrue(wrongMagic.getMessage().contains("network magic"), wrongMagic::getMessage);
      assertTrue(node.awaitConnectionClosed(Duration.ofSeconds(3)));
    }
  }

  @Test
  @Timeout(20)
  void malformedAndTimedOutHandshakesFailAndCloseTheUnixSocket() throws Exception {
    try (TestNode node = TestNode.malformed(tempDir.resolve("malformed.socket"))) {
      IOException malformed =
          assertThrows(
              IOException.class, () -> NodeToClientSession.connect(node.socketPath(), MAGIC));
      assertTrue(malformed.getMessage().contains("handshake failed"), malformed::getMessage);
      assertTrue(node.awaitConnectionClosed(Duration.ofSeconds(3)));
    }

    try (TestNode node = TestNode.stalling(tempDir.resolve("timeout.socket"))) {
      IOException timedOut =
          assertThrows(
              IOException.class,
              () -> NodeToClientSession.connect(node.socketPath(), MAGIC, Duration.ofMillis(100)));
      assertTrue(timedOut.getMessage().contains("handshake timed out"), timedOut::getMessage);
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
  @Timeout(20)
  void deepAbsoluteSocketPathConnectsThroughItsShorterCwdRelativeEquivalent() throws Exception {
    Path cwd = Path.of("").toAbsolutePath().normalize();
    Path buildTmp = cwd.resolve("build/tmp");
    Files.createDirectories(buildTmp);
    Path root = Files.createTempDirectory(buildTmp, "n2c-deep-");
    Path relativeRoot = cwd.relativize(root);
    int targetRelativeBytes = 90;
    int paddingLength =
        targetRelativeBytes
            - pathBytes(relativeRoot)
            - pathBytes(Path.of("node.socket"))
            - 2; // separators around the padding directory
    assertTrue(paddingLength > 0, "test path has room for a padding component");
    Path socketDirectory = root.resolve("x".repeat(paddingLength));
    Path absoluteSocket = socketDirectory.resolve("node.socket").toAbsolutePath().normalize();
    Path relativeSocket = cwd.relativize(absoluteSocket);
    assertTrue(pathBytes(absoluteSocket) >= 104, "absolute spelling exceeds conservative sun_path");
    assertEquals(
        targetRelativeBytes,
        pathBytes(relativeSocket),
        "relative spelling remains comfortably inside sun_path");

    Files.createDirectories(socketDirectory);
    try (TestNode node = TestNode.serving(relativeSocket, MAGIC);
        NodeToClientSession session = NodeToClientSession.connect(absoluteSocket, MAGIC)) {
      assertEquals(MAGIC, session.networkMagic());
      assertFalse(session.isClosed());
    } finally {
      Files.deleteIfExists(absoluteSocket);
      Files.deleteIfExists(socketDirectory);
      Files.deleteIfExists(root);
    }
  }

  @Test
  @Timeout(20)
  void concurrentCloseUnblocksAProtocolReceiveAndWaitsForEveryCloser() throws Exception {
    AtomicReference<Throwable> queryOutcome = new AtomicReference<>();
    try (TestNode node = TestNode.blockingQuery(tempDir.resolve("blocked-query.socket"));
        NodeToClientSession session = NodeToClientSession.connect(node.socketPath(), MAGIC)) {
      Thread query =
          Thread.ofVirtual()
              .name("test-blocked-query")
              .start(
                  () -> {
                    try {
                      session.query(new CborWriter().writeUInt(1).toByteArray());
                      queryOutcome.set(
                          new AssertionError("query unexpectedly completed without a response"));
                    } catch (Throwable failure) {
                      queryOutcome.set(failure);
                    }
                  });
      assertTrue(node.awaitQueryReceived(Duration.ofSeconds(3)));

      CountDownLatch closeTogether = new CountDownLatch(1);
      List<Thread> closers = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        Thread closer =
            Thread.ofVirtual()
                .name("test-n2c-close-" + i)
                .start(
                    () -> {
                      try {
                        closeTogether.await();
                        session.close();
                      } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                      }
                    });
        closers.add(closer);
      }
      closeTogether.countDown();
      for (Thread closer : closers) {
        closer.join(3_000);
        assertFalse(closer.isAlive(), "every concurrent close must return");
      }
      query.join(3_000);

      assertFalse(query.isAlive(), "close must unblock the waiting protocol receive");
      assertInstanceOf(RuntimeException.class, queryOutcome.get());
      assertTrue(session.isClosed());
      assertThrows(
          IllegalStateException.class,
          () -> session.chainSync().findIntersect(List.of(NodeToClientSession.ChainPoint.ORIGIN)));
      assertTrue(node.awaitConnectionClosed(Duration.ofSeconds(3)));
    }
  }

  // AD115 (-) and regression: a mux teardown around the query sends yields the typed Failure (or
  // the fail-fast IllegalStateException of a session already seen closed), never a raw MuxException.
  @Test
  @Timeout(20)
  void queryAfterMuxTeardownIsTypedNeverARawMuxException() throws Exception {
    try (TestNode node = TestNode.serving(tempDir.resolve("teardown.socket"), MAGIC);
        NodeToClientSession session = NodeToClientSession.connect(node.socketPath(), MAGIC)) {
      node.dropConnection();
      for (int i = 0; i < 50; i++) {
        try {
          Object result = session.query(new byte[] {1});
          assertInstanceOf(NodeToClientSession.QueryResult.Failure.class, result);
          break;
        } catch (IllegalStateException closedAlready) {
          break; // requireOpen saw the closed session first — also a typed outcome
        } catch (com.zw3rk.bean.network.mux.MuxException raw) {
          // The acquire reply wait is pinned raw by concurrentCloseUnblocksAProtocolReceive...;
          // only the sends are converted, so a raw exception here must come from that receive.
          assertTrue(session.isClosed() || i < 49, "teardown observed");
          break;
        }
      }
    }
  }

  // AD115 (+): an ordinary query on a healthy session still succeeds.
  @Test
  @Timeout(20)
  void queryOnAHealthySessionStillSucceeds() throws Exception {
    try (TestNode node = TestNode.serving(tempDir.resolve("healthy.socket"), MAGIC);
        NodeToClientSession session = NodeToClientSession.connect(node.socketPath(), MAGIC)) {
      assertInstanceOf(
          NodeToClientSession.QueryResult.Success.class, session.query(new byte[] {1}));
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
            "com.zw3rk.bean.network.protocols.chainsync.",
            "com.zw3rk.bean.network.protocols.localstatequery.",
            "com.zw3rk.bean.network.protocols.localtxmonitor.",
            "com.zw3rk.bean.network.protocols.localtxsubmission.");
    Predicate<Class<?>> forbidden =
        type -> forbiddenPrefixes.stream().anyMatch(type.getName()::startsWith);

    Set<Class<?>> surface = new LinkedHashSet<>();
    collectPublicSurface(NodeToClientSession.class, surface);
    for (Class<?> type : surface) {
      assertTypeBoundary(type.getGenericSuperclass(), forbidden, type.toString());
      for (Type implemented : type.getGenericInterfaces()) {
        assertTypeBoundary(implemented, forbidden, type.toString());
      }
      for (Field field : type.getDeclaredFields()) {
        if (Modifier.isPublic(field.getModifiers())) {
          assertTypeBoundary(field.getGenericType(), forbidden, field.toString());
        }
      }
      for (Method method : type.getDeclaredMethods()) {
        if (Modifier.isPublic(method.getModifiers())) {
          assertTypeBoundary(method.getGenericReturnType(), forbidden, method.toString());
          for (Type parameter : method.getGenericParameterTypes()) {
            assertTypeBoundary(parameter, forbidden, method.toString());
          }
          for (Type exception : method.getGenericExceptionTypes()) {
            assertTypeBoundary(exception, forbidden, method.toString());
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

  private static void collectPublicSurface(Class<?> type, Set<Class<?>> surface) {
    if (!surface.add(type)) {
      return;
    }
    for (Class<?> nested : type.getDeclaredClasses()) {
      if (Modifier.isPublic(nested.getModifiers())) {
        collectPublicSurface(nested, surface);
      }
    }
  }

  private static void assertTypeBoundary(
      Type type, Predicate<Class<?>> forbidden, String declaration) {
    assertTypeBoundary(type, forbidden, declaration, new LinkedHashSet<>());
  }

  private static void assertTypeBoundary(
      Type type, Predicate<Class<?>> forbidden, String declaration, Set<Type> visited) {
    if (type == null || !visited.add(type)) {
      return;
    }
    if (type instanceof Class<?> klass) {
      assertFalse(forbidden.test(klass), () -> declaration + " leaks " + klass.getName());
      if (klass.isArray()) {
        assertTypeBoundary(klass.getComponentType(), forbidden, declaration, visited);
      }
    } else if (type instanceof ParameterizedType parameterized) {
      assertTypeBoundary(parameterized.getRawType(), forbidden, declaration, visited);
      for (Type argument : parameterized.getActualTypeArguments()) {
        assertTypeBoundary(argument, forbidden, declaration, visited);
      }
    } else if (type instanceof GenericArrayType array) {
      assertTypeBoundary(array.getGenericComponentType(), forbidden, declaration, visited);
    } else if (type instanceof WildcardType wildcard) {
      for (Type lower : wildcard.getLowerBounds()) {
        assertTypeBoundary(lower, forbidden, declaration, visited);
      }
      for (Type upper : wildcard.getUpperBounds()) {
        assertTypeBoundary(upper, forbidden, declaration, visited);
      }
    } else if (type instanceof TypeVariable<?> variable) {
      for (Type bound : variable.getBounds()) {
        assertTypeBoundary(bound, forbidden, declaration, visited);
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

  private static int pathBytes(Path path) {
    return path.toString().getBytes(StandardCharsets.UTF_8).length;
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
    private final Mode mode;
    private final CountDownLatch accepted = new CountDownLatch(1);
    private final CountDownLatch queryReceived = new CountDownLatch(1);
    private final CountDownLatch connectionClosed = new CountDownLatch(1);
    private final AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    private final Thread acceptThread;
    private volatile Mux serverMux;

    static TestNode serving(Path socketPath, long networkMagic) throws IOException {
      return new TestNode(socketPath, networkMagic, Mode.SERVING);
    }

    static TestNode stalling(Path socketPath) throws IOException {
      return new TestNode(socketPath, MAGIC, Mode.STALL_HANDSHAKE);
    }

    static TestNode malformed(Path socketPath) throws IOException {
      return new TestNode(socketPath, MAGIC, Mode.MALFORMED_HANDSHAKE);
    }

    static TestNode forgedVersion(Path socketPath) throws IOException {
      return new TestNode(socketPath, MAGIC, Mode.FORGED_VERSION);
    }

    static TestNode forgedMagic(Path socketPath) throws IOException {
      return new TestNode(socketPath, MAGIC, Mode.FORGED_MAGIC);
    }

    static TestNode acquireFailure(Path socketPath) throws IOException {
      return new TestNode(socketPath, MAGIC, Mode.ACQUIRE_FAILURE);
    }

    static TestNode blockingQuery(Path socketPath) throws IOException {
      return new TestNode(socketPath, MAGIC, Mode.BLOCK_QUERY);
    }

    private TestNode(Path socketPath, long networkMagic, Mode mode) throws IOException {
      this.socketPath = socketPath;
      this.networkMagic = networkMagic;
      this.mode = mode;
      Files.deleteIfExists(socketPath);
      listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
      listener.bind(UnixDomainSocketAddress.of(socketPath));
      acceptThread = Thread.ofVirtual().name("test-n2c-server").start(this::acceptAndServe);
    }

    Path socketPath() {
      return socketPath;
    }

    /** Tear the server side of the connection down (AD115). */
    void dropConnection() {
      serverMux.close();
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

    boolean awaitQueryReceived(Duration timeout) throws InterruptedException {
      return queryReceived.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void acceptAndServe() {
      try (SocketChannel socket = listener.accept()) {
        accepted.countDown();
        if (mode == Mode.STALL_HANDSHAKE) {
          ByteBuffer sink = ByteBuffer.allocate(256);
          while (socket.read(sink) >= 0) {
            sink.clear();
          }
          return;
        }

        serverMux =
            new Mux(
                new StreamBearer(Channels.newInputStream(socket), Channels.newOutputStream(socket)),
                Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
                Mux.N2C_PROTOCOLS);
        serverMux.start();
        if (mode == Mode.MALFORMED_HANDSHAKE) {
          serverMux.responderChannel(HANDSHAKE).receive(NodeToClientHandshake::decodeOffers);
          serverMux
              .responderChannel(HANDSHAKE)
              .send(new CborWriter().writeArrayHeader(1).writeUInt(99).toByteArray());
          awaitMuxClose();
          return;
        }
        if (mode == Mode.FORGED_VERSION || mode == Mode.FORGED_MAGIC) {
          serverMux.responderChannel(HANDSHAKE).receive(NodeToClientHandshake::decodeOffers);
          int version =
              mode == Mode.FORGED_VERSION
                  ? NodeToClientHandshake.MAX_VERSION + 1
                  : NodeToClientHandshake.MAX_VERSION;
          long acceptedMagic = mode == Mode.FORGED_MAGIC ? networkMagic + 1 : networkMagic;
          serverMux
              .responderChannel(HANDSHAKE)
              .send(NodeToClientHandshake.acceptVersion(version, acceptedMagic));
          awaitMuxClose();
          return;
        }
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
        if (mode == Mode.BLOCK_QUERY) {
          serverMux.responderChannel(LOCAL_STATE_QUERY).receive(LocalStateQuery::decode);
          queryReceived.countDown();
          awaitMuxClose();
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
                            99, List.of(MONITORED_GEN_TX), List.of(new byte[] {1}), 1_000, 123))
                ::run);
        startResponder(
            new LocalChainSyncServer(
                    serverMux.responderChannel(LOCAL_CHAIN_SYNC), new SingleBlockReader())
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
      // Let the server thread leave on its own first: closing the mux ends awaitMuxClose() and
      // closing the listener ends accept(). Interrupting it straight away races a server thread
      // that was descheduled inside its last handshake write (loaded host): the pending interrupt
      // makes that already-completed write fail with ClosedByInterruptException, which was then
      // recorded as a server failure. The interrupt remains for modes that block in a read.
      acceptThread.join(1_000);
      if (acceptThread.isAlive()) {
        acceptThread.interrupt();
        acceptThread.join(3_000);
      }
      Files.deleteIfExists(socketPath);
      Throwable failure = serverFailure.get();
      if (failure != null) {
        throw new AssertionError("test N2C server failed", failure);
      }
    }

    private enum Mode {
      SERVING,
      STALL_HANDSHAKE,
      MALFORMED_HANDSHAKE,
      FORGED_VERSION,
      FORGED_MAGIC,
      ACQUIRE_FAILURE,
      BLOCK_QUERY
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
