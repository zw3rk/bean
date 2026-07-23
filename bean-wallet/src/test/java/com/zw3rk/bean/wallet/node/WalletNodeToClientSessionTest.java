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
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncRequest;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localchainsync.LocalChainSyncServer;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryMessage;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryServer;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitor;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorHandler;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorMessage;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmitHandler;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import com.zw3rk.bean.wallet.cli.BeanNodeSession;
import com.zw3rk.bean.wallet.cli.NodeSession;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.Bech32;
import com.zw3rk.bean.wallet.core.HdWallet;
import com.zw3rk.bean.wallet.core.TxCborEncoder;
import com.zw3rk.bean.wallet.engine.ChainFollower;
import com.zw3rk.bean.wallet.engine.SyncEngine;
import com.zw3rk.bean.wallet.state.MempoolView;
import com.zw3rk.bean.wallet.state.TxHistory;
import com.zw3rk.bean.wallet.state.WalletAction;
import com.zw3rk.bean.wallet.state.WalletState;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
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
  private static final Point START_POINT = Point.at(5, filled(32, 0x05));
  private static final Tip FOLLOW_TIP = new Tip(BLOCK_POINT, 10);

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
  @Timeout(20)
  void beanNodeSessionMapsAcceptedAndRejectedSubmissionBytes() throws Exception {
    try (TestNode acceptedNode = new TestNode(tempDir.resolve("bean-session-accept.socket"), true);
        BeanNodeSession session =
            BeanNodeSession.connect(acceptedNode.socketPath(), acceptedNode.networkMagic())) {
      NodeSession.SubmitResult accepted = session.submit(SIGNED_TX);
      assertTrue(accepted.accepted());
      assertArrayEquals(new byte[0], accepted.reasonCbor());
    }

    try (TestNode rejectedNode =
            new TestNode(tempDir.resolve("bean-session-reject.socket"), false);
        BeanNodeSession session =
            BeanNodeSession.connect(rejectedNode.socketPath(), rejectedNode.networkMagic())) {
      NodeSession.SubmitResult rejected = session.submit(SIGNED_TX);
      assertFalse(rejected.accepted());
      assertArrayEquals(REJECT_REASON, rejected.reasonCbor());
    }
  }

  @Test
  @Timeout(20)
  void chainFollowerDistinguishesInitialPositioningRollbackReconnectsAndStopsBlockedSession()
      throws Exception {
    HdWallet wallet = HdWallet.fromPrivateKey(filled(32, 0x31));
    byte[] walletAddress =
        Bech32.decode(
                AddressBuilder.buildEnterpriseAddress(
                    wallet.paymentKeyHash(0, HdWallet.ROLE_EXTERNAL, 0),
                    AddressBuilder.NETWORK_TESTNET))
            .data();
    byte[] wholeBlock = walletBlock(walletAddress);
    List<TxHistory> publications = new CopyOnWriteArrayList<>();

    try (ChainFollowerNode node =
        new ChainFollowerNode(tempDir.resolve("chain-follower.socket"), wholeBlock)) {
      ChainFollower follower =
          newChainFollower(
              WalletState::initial,
              publications::add,
              wallet,
              node.socketPath().toString(),
              AddressBuilder.NETWORK_TESTNET,
              tempDir.resolve("wallet-history.cbor"),
              10);
      follower.start();

      assertTrue(
          await(() -> publications.size() >= 2, Duration.ofSeconds(5)),
          "whole-block forward and later rollback were not published");
      assertEquals(
          1,
          publications.get(0).txs().size(),
          "the initial positioning rollback must not mutate or publish history");
      assertEquals(
          0,
          publications.get(1).txs().size(),
          "only the later rollback drops the forwarded wallet transaction");
      assertEquals(2, publications.size(), "initial rollback must not publish a third snapshot");

      assertTrue(
          node.awaitSecondConnection(Duration.ofSeconds(5)),
          "a severed first session must be reaccepted");
      assertTrue(
          node.awaitBlockedRequest(Duration.ofSeconds(5)),
          "the reconnected follower must block in requestNext");

      follower.stop();
      assertTrue(
          node.awaitSecondConnectionClosed(Duration.ofSeconds(3)),
          "stop must close the owning session and unblock requestNext");
      int connectionsAfterStop = node.connectionCount();
      Thread.sleep(100);
      assertEquals(
          connectionsAfterStop,
          node.connectionCount(),
          "a stopped follower must not reconnect after cleanup");
    }
  }

  @Test
  @Timeout(30)
  void syncEnginePublishesSuccessfulQueryMonitorAndCancelsBlockedMonitorAndQuery()
      throws Exception {
    HdWallet wallet = HdWallet.fromPrivateKey(filled(32, 0x41));

    try (SyncNode node = new SyncNode(tempDir.resolve("sync-success.socket"), SyncMode.SUCCESS)) {
      List<WalletAction> actions = new CopyOnWriteArrayList<>();
      List<MempoolView> mempool = new CopyOnWriteArrayList<>();
      SyncEngine engine =
          newSyncEngine(
              actions::add,
              mempool::add,
              wallet,
              node.socketPath().toString(),
              AddressBuilder.NETWORK_TESTNET);
      engine.triggerSync(true);

      assertTrue(
          await(
              () -> actions.stream().anyMatch(WalletAction.SyncFinished.class::isInstance),
              Duration.ofSeconds(5)),
          "successful query+monitor sync did not finish");
      assertEquals(1, mempool.size());
      assertEquals(1_000, mempool.get(0).capacityBytes());
      assertEquals(123, mempool.get(0).sizeBytes());
      assertTrue(
          node.awaitMonitorRelease(Duration.ofSeconds(3)),
          "successful monitor use must release its acquired snapshot");
      engine.stop();
      assertTrue(node.awaitConnectionClosed(Duration.ofSeconds(3)));
    }

    for (SyncMode mode : List.of(SyncMode.BLOCK_QUERY, SyncMode.BLOCK_MONITOR)) {
      try (SyncNode node =
          new SyncNode(tempDir.resolve("sync-" + mode.name().toLowerCase() + ".socket"), mode)) {
        List<WalletAction> actions = new CopyOnWriteArrayList<>();
        List<MempoolView> mempool = new CopyOnWriteArrayList<>();
        SyncEngine engine =
            newSyncEngine(
                actions::add,
                mempool::add,
                wallet,
                node.socketPath().toString(),
                AddressBuilder.NETWORK_TESTNET);
        engine.triggerSync(true);

        assertTrue(
            node.awaitBlocked(Duration.ofSeconds(5)), mode + " did not reach its blocked receive");
        engine.stop();
        assertTrue(
            node.awaitConnectionClosed(Duration.ofSeconds(3)),
            mode + " stop must close the owning session");
        Thread.sleep(200);
        assertFalse(
            actions.stream().anyMatch(WalletAction.SyncFinished.class::isInstance),
            mode + " must not publish SyncFinished after cancellation");
        assertTrue(mempool.isEmpty(), mode + " must not publish a stale mempool snapshot");
      }
    }
  }

  @Test
  @Timeout(20)
  void syncEngineDoesNotPublishSnapshotCollectedBeforeCancellation() throws Exception {
    HdWallet wallet = HdWallet.fromPrivateKey(filled(32, 0x51));
    CountDownLatch snapshotCollected = new CountDownLatch(1);
    CountDownLatch allowPublicationCheck = new CountDownLatch(1);
    List<WalletAction> actions = new CopyOnWriteArrayList<>();
    List<MempoolView> mempool = new CopyOnWriteArrayList<>();

    try (SyncNode node = new SyncNode(tempDir.resolve("sync-cbp.socket"), SyncMode.SUCCESS)) {
      SyncEngine engine =
          newSyncEngine(
              actions::add,
              mempool::add,
              () -> {
                snapshotCollected.countDown();
                awaitUninterruptibly(allowPublicationCheck);
              },
              wallet,
              node.socketPath().toString(),
              AddressBuilder.NETWORK_TESTNET);
      engine.triggerSync(true);

      assertTrue(
          snapshotCollected.await(5, TimeUnit.SECONDS),
          "sync did not collect the complete monitor snapshot");
      engine.stop();
      allowPublicationCheck.countDown();

      assertTrue(
          node.awaitConnectionClosed(Duration.ofSeconds(3)),
          "cancellation must close the owning session before publication resumes");
      Thread.sleep(200);
      assertFalse(
          actions.stream().anyMatch(WalletAction.SyncFinished.class::isInstance),
          "cancelled sync must not finish after the publication barrier");
      assertTrue(
          mempool.isEmpty(),
          "a snapshot collected before cancellation must not be published after cancellation");
    } finally {
      allowPublicationCheck.countDown();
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

  private static ChainFollower newChainFollower(
      Supplier<WalletState> currentState,
      Consumer<TxHistory> historySink,
      HdWallet wallet,
      String socketPath,
      int network,
      Path indexPath,
      long reconnectMillis)
      throws Exception {
    Constructor<ChainFollower> constructor =
        ChainFollower.class.getDeclaredConstructor(
            Supplier.class,
            Consumer.class,
            HdWallet.class,
            String.class,
            int.class,
            Path.class,
            long.class);
    constructor.setAccessible(true);
    return constructor.newInstance(
        currentState, historySink, wallet, socketPath, network, indexPath, reconnectMillis);
  }

  private static SyncEngine newSyncEngine(
      Consumer<WalletAction> actionSink,
      Consumer<MempoolView> mempoolSink,
      HdWallet wallet,
      String socketPath,
      int network)
      throws Exception {
    return newSyncEngine(actionSink, mempoolSink, () -> {}, wallet, socketPath, network);
  }

  private static SyncEngine newSyncEngine(
      Consumer<WalletAction> actionSink,
      Consumer<MempoolView> mempoolSink,
      Runnable beforeMempoolPublish,
      HdWallet wallet,
      String socketPath,
      int network)
      throws Exception {
    Constructor<SyncEngine> constructor =
        SyncEngine.class.getDeclaredConstructor(
            Consumer.class,
            Consumer.class,
            Runnable.class,
            HdWallet.class,
            String.class,
            int.class);
    constructor.setAccessible(true);
    return constructor.newInstance(
        actionSink, mempoolSink, beforeMempoolPublish, wallet, socketPath, network);
  }

  private static byte[] walletBlock(byte[] walletAddress) {
    byte[] txBody =
        TxCborEncoder.encodeTxBody(
            List.of(new TxCborEncoder.TxInput(filled(32, 0x7a), 0)),
            walletAddress,
            5_000_000,
            walletAddress,
            0,
            0,
            0);
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(10)
            .writeUInt(BLOCK_POINT.slotNo())
            .writeNull()
            .writeBytes(filled(32, 0x11))
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x33))
            .writeBytes(filled(80, 0x44))
            .writeUInt(txBody.length)
            .writeBytes(filled(32, 0x55))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x66))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x77))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(filled(448, 0x88))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(7)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(1)
        .writeEncoded(txBody)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] pointCbor(Point point) {
    CborWriter writer = new CborWriter();
    ChainSync.writePoint(writer, point);
    return writer.toByteArray();
  }

  private static byte[] walletQueryResult(byte[] query) {
    if (Arrays.equals(query, LocalStateQueryClient.getChainPointQuery())) {
      return pointCbor(START_POINT);
    }
    return new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray();
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static boolean await(Supplier<Boolean> condition, Duration timeout)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      if (condition.get()) {
        return true;
      }
      Thread.sleep(5);
    }
    return condition.get();
  }

  private static void awaitUninterruptibly(CountDownLatch latch) {
    boolean interrupted = false;
    while (true) {
      try {
        latch.await();
        break;
      } catch (InterruptedException ignored) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static Mux newServerMux(SocketChannel socket) throws IOException {
    Mux mux =
        new Mux(
            new StreamBearer(Channels.newInputStream(socket), Channels.newOutputStream(socket)),
            Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
            Mux.N2C_PROTOCOLS);
    mux.start();
    NodeToClientHandshake.Result handshake =
        NodeToClientHandshake.respond(mux.responderChannel(0), MAGIC);
    if (!handshake.accepted()) {
      mux.close();
      throw new IOException("test peer handshake was not accepted");
    }
    return mux;
  }

  private static void waitUntilClosed(Mux mux) throws InterruptedException {
    while (!mux.isClosed()) {
      Thread.sleep(5);
    }
  }

  private static final class ChainFollowerNode implements AutoCloseable {

    private static final int LOCAL_CHAIN_SYNC = 5;
    private static final int LOCAL_STATE_QUERY = 7;

    private final Path socketPath;
    private final byte[] wholeBlock;
    private final ServerSocketChannel listener;
    private final Thread acceptThread;
    private final AtomicInteger connectionCount = new AtomicInteger();
    private final CountDownLatch secondConnection = new CountDownLatch(1);
    private final CountDownLatch blockedRequest = new CountDownLatch(1);
    private final CountDownLatch secondConnectionClosed = new CountDownLatch(1);
    private final AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    private volatile Mux activeMux;

    private ChainFollowerNode(Path socketPath, byte[] wholeBlock) throws IOException {
      this.socketPath = socketPath;
      this.wholeBlock = wholeBlock.clone();
      Files.deleteIfExists(socketPath);
      listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
      listener.bind(UnixDomainSocketAddress.of(socketPath));
      acceptThread =
          Thread.ofVirtual().name("wallet-chain-follower-test-node").start(this::acceptAndServe);
    }

    private Path socketPath() {
      return socketPath;
    }

    private int connectionCount() {
      return connectionCount.get();
    }

    private boolean awaitSecondConnection(Duration timeout) throws InterruptedException {
      return awaitLatch(secondConnection, timeout);
    }

    private boolean awaitBlockedRequest(Duration timeout) throws InterruptedException {
      return awaitLatch(blockedRequest, timeout);
    }

    private boolean awaitSecondConnectionClosed(Duration timeout) throws InterruptedException {
      return awaitLatch(secondConnectionClosed, timeout);
    }

    private boolean awaitLatch(CountDownLatch latch, Duration timeout) throws InterruptedException {
      boolean reached = latch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
      Throwable failure = serverFailure.get();
      if (failure != null) {
        throw new AssertionError("chain-follower test N2C server failed", failure);
      }
      return reached;
    }

    private void acceptAndServe() {
      try {
        serveConnection(1);
        serveConnection(2);
      } catch (Throwable failure) {
        if (listener.isOpen()) {
          serverFailure.compareAndSet(null, failure);
        }
      }
    }

    private void serveConnection(int ordinal) throws Exception {
      try (SocketChannel socket = listener.accept();
          Mux mux = newServerMux(socket)) {
        activeMux = mux;
        connectionCount.incrementAndGet();
        if (ordinal == 2) {
          secondConnection.countDown();
        }
        Thread.ofVirtual()
            .start(
                new LocalStateQueryServer(
                        mux.responderChannel(LOCAL_STATE_QUERY), query -> pointCbor(START_POINT))
                    ::run);

        MuxChannel chain = mux.responderChannel(LOCAL_CHAIN_SYNC);
        ChainSyncRequest.FindIntersect intersect =
            assertInstanceOf(
                ChainSyncRequest.FindIntersect.class, chain.receive(ChainSync::decodeRequest));
        assertTrue(intersect.points().contains(START_POINT));
        chain.send(ChainSync.intersectFound(START_POINT, FOLLOW_TIP));

        assertInstanceOf(
            ChainSyncRequest.RequestNext.class, chain.receive(ChainSync::decodeRequest));
        chain.send(ChainSync.rollBackward(START_POINT, FOLLOW_TIP));

        if (ordinal == 1) {
          assertInstanceOf(
              ChainSyncRequest.RequestNext.class, chain.receive(ChainSync::decodeRequest));
          chain.send(
              ChainSync.rollForward(
                  new CborWriter().writeCborInCbor(wholeBlock).toByteArray(), FOLLOW_TIP));
          assertInstanceOf(
              ChainSyncRequest.RequestNext.class, chain.receive(ChainSync::decodeRequest));
          chain.send(ChainSync.rollBackward(START_POINT, FOLLOW_TIP));
        } else {
          assertInstanceOf(
              ChainSyncRequest.RequestNext.class, chain.receive(ChainSync::decodeRequest));
          blockedRequest.countDown();
          waitUntilClosed(mux);
        }
      } finally {
        activeMux = null;
        if (ordinal == 2) {
          secondConnectionClosed.countDown();
        }
      }
    }

    @Override
    public void close() throws Exception {
      Mux mux = activeMux;
      if (mux != null) {
        mux.close();
      }
      listener.close();
      acceptThread.interrupt();
      acceptThread.join(3_000);
      Files.deleteIfExists(socketPath);
      Throwable failure = serverFailure.get();
      if (failure != null) {
        throw new AssertionError("chain-follower test N2C server failed", failure);
      }
    }
  }

  private enum SyncMode {
    SUCCESS,
    BLOCK_QUERY,
    BLOCK_MONITOR
  }

  private static final class SyncNode implements AutoCloseable {

    private static final int LOCAL_STATE_QUERY = 7;
    private static final int LOCAL_TX_MONITOR = 9;

    private final Path socketPath;
    private final SyncMode mode;
    private final ServerSocketChannel listener;
    private final Thread acceptThread;
    private final CountDownLatch blocked = new CountDownLatch(1);
    private final CountDownLatch monitorRelease = new CountDownLatch(1);
    private final CountDownLatch connectionClosed = new CountDownLatch(1);
    private final AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    private volatile Mux activeMux;

    private SyncNode(Path socketPath, SyncMode mode) throws IOException {
      this.socketPath = socketPath;
      this.mode = mode;
      Files.deleteIfExists(socketPath);
      listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
      listener.bind(UnixDomainSocketAddress.of(socketPath));
      acceptThread = Thread.ofVirtual().name("wallet-sync-test-node").start(this::acceptAndServe);
    }

    private Path socketPath() {
      return socketPath;
    }

    private boolean awaitBlocked(Duration timeout) throws InterruptedException {
      return awaitLatch(blocked, timeout);
    }

    private boolean awaitMonitorRelease(Duration timeout) throws InterruptedException {
      return awaitLatch(monitorRelease, timeout);
    }

    private boolean awaitConnectionClosed(Duration timeout) throws InterruptedException {
      return awaitLatch(connectionClosed, timeout);
    }

    private boolean awaitLatch(CountDownLatch latch, Duration timeout) throws InterruptedException {
      boolean reached = latch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
      Throwable failure = serverFailure.get();
      if (failure != null) {
        throw new AssertionError("sync test N2C server failed", failure);
      }
      return reached;
    }

    private void acceptAndServe() {
      try (SocketChannel socket = listener.accept();
          Mux mux = newServerMux(socket)) {
        activeMux = mux;
        switch (mode) {
          case SUCCESS -> {
            Thread.ofVirtual()
                .start(
                    new LocalStateQueryServer(
                            mux.responderChannel(LOCAL_STATE_QUERY),
                            WalletNodeToClientSessionTest::walletQueryResult)
                        ::run);
            serveMonitor(mux.responderChannel(LOCAL_TX_MONITOR), false);
          }
          case BLOCK_QUERY -> {
            serveBlockedQuery(mux.responderChannel(LOCAL_STATE_QUERY));
          }
          case BLOCK_MONITOR -> {
            Thread.ofVirtual()
                .start(
                    new LocalStateQueryServer(
                            mux.responderChannel(LOCAL_STATE_QUERY),
                            WalletNodeToClientSessionTest::walletQueryResult)
                        ::run);
            serveMonitor(mux.responderChannel(LOCAL_TX_MONITOR), true);
          }
        }
      } catch (Throwable failure) {
        if (listener.isOpen() && !isExpectedClose(failure)) {
          serverFailure.compareAndSet(null, failure);
        }
      } finally {
        activeMux = null;
        connectionClosed.countDown();
      }
    }

    private void serveBlockedQuery(MuxChannel query) throws InterruptedException {
      assertInstanceOf(
          LocalStateQueryMessage.Acquire.class, query.receive(LocalStateQuery::decode));
      query.send(LocalStateQuery.acquired());
      assertInstanceOf(LocalStateQueryMessage.Query.class, query.receive(LocalStateQuery::decode));
      blocked.countDown();
      while (query.isOpen()) {
        Thread.sleep(5);
      }
    }

    private void serveMonitor(MuxChannel monitor, boolean blockSizes) throws InterruptedException {
      assertInstanceOf(
          LocalTxMonitorMessage.Acquire.class, monitor.receive(LocalTxMonitor::decode));
      monitor.send(LocalTxMonitor.acquired(99));
      assertInstanceOf(
          LocalTxMonitorMessage.GetSizes.class, monitor.receive(LocalTxMonitor::decode));
      if (blockSizes) {
        blocked.countDown();
        while (monitor.isOpen()) {
          Thread.sleep(5);
        }
        return;
      }
      monitor.send(LocalTxMonitor.replyGetSizes(1_000, 123, 0));
      assertInstanceOf(LocalTxMonitorMessage.NextTx.class, monitor.receive(LocalTxMonitor::decode));
      monitor.send(LocalTxMonitor.replyNextTxNone());
      assertInstanceOf(
          LocalTxMonitorMessage.Release.class, monitor.receive(LocalTxMonitor::decode));
      monitorRelease.countDown();
      waitUntilClosed(activeMux);
    }

    private static boolean isExpectedClose(Throwable failure) {
      return failure instanceof MuxException
          || failure instanceof IOException
          || failure instanceof InterruptedException;
    }

    @Override
    public void close() throws Exception {
      Mux mux = activeMux;
      if (mux != null) {
        mux.close();
      }
      listener.close();
      acceptThread.interrupt();
      acceptThread.join(3_000);
      Files.deleteIfExists(socketPath);
      Throwable failure = serverFailure.get();
      if (failure != null) {
        throw new AssertionError("sync test N2C server failed", failure);
      }
    }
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

    private long networkMagic() {
      return MAGIC;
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
