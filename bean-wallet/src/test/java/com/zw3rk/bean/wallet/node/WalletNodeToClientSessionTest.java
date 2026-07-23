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
package com.zw3rk.bean.wallet.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localchainsync.LocalChainSyncServer;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryServer;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorHandler;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmitHandler;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import java.io.IOException;
import java.io.InputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

final class WalletNodeToClientSessionTest {

  private static final long MAGIC = 2;
  private static final byte[] SIGNED_TX =
      new CborWriter().writeArrayHeader(1).writeUInt(42).toByteArray();
  private static final byte[] GEN_TX =
      new CborWriter()
          .writeArrayHeader(2)
          .writeUInt(Era.CONWAY.telescopeIndex())
          .writeEncoded(SIGNED_TX)
          .toByteArray();
  private static final byte[] REJECT_REASON =
      new CborWriter().writeArrayHeader(2).writeUInt(0).writeNull().toByteArray();
  private static final byte[] MONITORED_GEN_TX =
      new CborWriter().writeArrayHeader(2).writeUInt(6).writeText("pending").toByteArray();
  private static final byte[] BLOCK =
      new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(0).toByteArray();
  private static final Point BLOCK_POINT = Point.at(10, new byte[] {1, 2, 3});

  private static final List<String> WALLET_N2C_CLASSES =
      List.of(
          "com/zw3rk/bean/wallet/App.class",
          "com/zw3rk/bean/wallet/cli/BeanNodeSession.class",
          "com/zw3rk/bean/wallet/engine/ChainFollower.class",
          "com/zw3rk/bean/wallet/engine/SyncEngine.class",
          "com/zw3rk/bean/wallet/node/LocalStateQueryClient.class",
          "com/zw3rk/bean/wallet/node/WalletSubmitter.class",
          "com/zw3rk/bean/wallet/reg/PoolRegMain.class",
          "com/zw3rk/bean/wallet/reject/RejectDifferentialMain.class",
          "com/zw3rk/bean/wallet/ui/SendPanel.class",
          "com/zw3rk/bean/wallet/ui/UtxoGraphView.class");

  private static final List<String> FORBIDDEN_RAW_N2C_TYPES =
      List.of(
          "com/zw3rk/bean/network/mux/Mux",
          "com/zw3rk/bean/network/mux/MuxBearer",
          "com/zw3rk/bean/network/mux/MuxChannel",
          "com/zw3rk/bean/network/mux/StreamBearer",
          "com/zw3rk/bean/network/protocols/chainsync/ChainSyncClient",
          "com/zw3rk/bean/network/protocols/chainsync/ChainSyncMessage",
          "com/zw3rk/bean/network/protocols/handshake/NodeToClientHandshake",
          "com/zw3rk/bean/network/protocols/localstatequery/LocalStateQuery",
          "com/zw3rk/bean/network/protocols/localstatequery/LocalStateQueryMessage",
          "com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitorClient",
          "com/zw3rk/bean/network/protocols/localtxsubmission/LocalTxSubmissionClient",
          "com/zw3rk/bean/network/protocols/localtxsubmission/LocalTxSubmissionMessage");

  @TempDir Path tempDir;

  @Test
  @Timeout(20)
  void walletUsesOneOwningFacadeForQueryMonitorAndWholeBlockChainSync() throws Exception {
    try (TestNode node = new TestNode(tempDir.resolve("wallet-session.socket"), true);
        NodeToClientSession session = NodeToClientSession.connect(node.socketPath(), MAGIC)) {
      byte[] query = new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray();
      assertArrayEquals(query, LocalStateQueryClient.query(session, query));

      NodeToClientSession.Monitor monitor = session.monitor();
      assertEquals(99, monitor.acquire().slotNo());
      assertEquals(new NodeToClientSession.MempoolSize(1_000, 123, 1), monitor.size());
      assertArrayEquals(MONITORED_GEN_TX, monitor.nextTransaction().orElseThrow());
      assertTrue(monitor.nextTransaction().isEmpty());
      monitor.release();
      assertEquals(99, monitor.acquire().slotNo(), "release must restore monitor agency");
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
      assertArrayEquals(new CborWriter().writeCborInCbor(BLOCK).toByteArray(), forward.blockCbor());
    }
  }

  @Test
  @Timeout(20)
  void walletSubmissionPreservesConwayGenTxAndRejectBytesAndClosesEachSession() throws Exception {
    try (TestNode acceptedNode = new TestNode(tempDir.resolve("wallet-accept.socket"), true)) {
      NodeToClientSession.SubmissionResult.Accepted accepted =
          assertInstanceOf(
              NodeToClientSession.SubmissionResult.Accepted.class,
              WalletSubmitter.submit(SIGNED_TX, acceptedNode.socketPath()));
      assertArrayEquals(GEN_TX, accepted.genTxCbor());
      assertTrue(acceptedNode.awaitConnectionClosed(Duration.ofSeconds(3)));
    }

    try (TestNode rejectedNode = new TestNode(tempDir.resolve("wallet-reject.socket"), false)) {
      NodeToClientSession.SubmissionResult.Rejected rejected =
          assertInstanceOf(
              NodeToClientSession.SubmissionResult.Rejected.class,
              WalletSubmitter.submit(SIGNED_TX, rejectedNode.socketPath()));
      assertArrayEquals(GEN_TX, rejected.genTxCbor());
      assertArrayEquals(REJECT_REASON, rejected.reasonCbor());
      assertTrue(rejectedNode.awaitConnectionClosed(Duration.ofSeconds(3)));
    }
  }

  @Test
  void walletProductionBytecodeHasNoRawN2cLifecycleDependency() throws Exception {
    ClassLoader loader = WalletNodeToClientSessionTest.class.getClassLoader();
    for (String resource : WALLET_N2C_CLASSES) {
      byte[] bytecode;
      try (InputStream in = loader.getResourceAsStream(resource)) {
        assertTrue(in != null, () -> "missing compiled wallet class " + resource);
        bytecode = in.readAllBytes();
      }
      String constants = new String(bytecode, StandardCharsets.ISO_8859_1);
      for (String forbidden : FORBIDDEN_RAW_N2C_TYPES) {
        assertFalse(
            constants.contains(forbidden),
            () -> resource + " still depends on raw N2C type " + forbidden);
      }
    }
    assertNull(
        loader.getResource("com/zw3rk/bean/wallet/node/BeanConnection.class"),
        "the duplicate wallet-owned transport must be deleted");
  }

  private static final class TestNode implements AutoCloseable {

    private static final int HANDSHAKE = 0;
    private static final int LOCAL_CHAIN_SYNC = 5;
    private static final int LOCAL_TX_SUBMISSION = 6;
    private static final int LOCAL_STATE_QUERY = 7;
    private static final int LOCAL_TX_MONITOR = 9;

    private final Path socketPath;
    private final boolean acceptSubmission;
    private final ServerSocketChannel listener;
    private final Thread acceptThread;
    private final CountDownLatch connectionClosed = new CountDownLatch(1);
    private final AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    private volatile Mux serverMux;

    private TestNode(Path socketPath, boolean acceptSubmission) throws IOException {
      this.socketPath = socketPath;
      this.acceptSubmission = acceptSubmission;
      Files.deleteIfExists(socketPath);
      listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
      listener.bind(UnixDomainSocketAddress.of(socketPath));
      acceptThread = Thread.ofVirtual().name("wallet-test-n2c-server").start(this::acceptAndServe);
    }

    private Path socketPath() {
      return socketPath;
    }

    private boolean awaitConnectionClosed(Duration timeout) throws InterruptedException {
      boolean closed = connectionClosed.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
      Throwable failure = serverFailure.get();
      if (failure != null) {
        throw new AssertionError("wallet test N2C server failed", failure);
      }
      return closed;
    }

    private void acceptAndServe() {
      try (SocketChannel socket = listener.accept()) {
        serverMux =
            new Mux(
                new StreamBearer(Channels.newInputStream(socket), Channels.newOutputStream(socket)),
                Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
                Mux.N2C_PROTOCOLS);
        serverMux.start();
        NodeToClientHandshake.Result handshake =
            NodeToClientHandshake.respond(serverMux.responderChannel(HANDSHAKE), MAGIC);
        if (!handshake.accepted()) {
          return;
        }
        startResponder(
            new LocalStateQueryServer(
                    serverMux.responderChannel(LOCAL_STATE_QUERY), query -> query.clone())
                ::run);
        startResponder(
            new LocalTxSubmissionServer(
                    serverMux.responderChannel(LOCAL_TX_SUBMISSION),
                    tx -> {
                      assertArrayEquals(GEN_TX, tx);
                      return acceptSubmission
                          ? LocalTxSubmitHandler.Verdict.accept()
                          : LocalTxSubmitHandler.Verdict.reject(REJECT_REASON);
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
        while (!serverMux.isClosed()) {
          Thread.sleep(5);
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (Throwable failure) {
        if (listener.isOpen()) {
          serverFailure.compareAndSet(null, failure);
        }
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
        throw new AssertionError("wallet test N2C server failed", failure);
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
