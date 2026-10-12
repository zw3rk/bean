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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.CollateralFeeRecorder;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.StorageException;
import com.zw3rk.bean.storage.StorageFailures;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS81 item 3 (owner decision 2026-10-01): a storage failure is node-wide wherever it occurs
 * ({@code release-ouroboros-consensus-4.2.0.0} {@code Node/RethrowPolicy.hs:55-90}). These are the
 * paths that WRITE storage, or read it, while following a peer — the multi-peer {@code peer-follow}
 * thread and the single-peer follow, which both reconnect on any exception — and two stores whose
 * write failure was logged and swallowed: the Leios EB tx-body sidecar (reached from a peer's
 * {@code leios-fetch-client} thread) and the collateral-fee store (reached from the sink apply on a
 * peer thread). Before WS81 each one kept the node running on a failing store.
 *
 * <p>The production classifier ({@link StorageFailures#isStorageFailure}) is registered as {@code
 * FullNodeMain.main} registers it; a recording halter stands in for the JVM halt.
 */
final class Regression_ws81_storage_failure_while_following {

  private static final long MAGIC = 2L;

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

  private void awaitHalt(String what) throws InterruptedException {
    await(() -> !halts.isEmpty(), what);
    assertEquals(NodeFatal.EXIT_CODE, halts.get(0));
  }

  private static void await(BooleanSupplier cond, String what) throws InterruptedException {
    long deadline = System.nanoTime() + 20_000_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within 20 s: " + what);
      }
      Thread.sleep(20);
    }
  }

  private static StorageException diskWriteFailed() {
    return new StorageException(
        "appending block 4 failed", new IOException("injected: No space left on device"));
  }

  /** A ledger sink whose apply fails as a full disk makes the UTxO overlay flush fail. */
  private static final BlockSink FAILING_SINK =
      new BlockSink() {
        @Override
        public void applyBlock(LedgerPoint point, byte[] rawBlock) {
          throw diskWriteFailed();
        }

        @Override
        public void rollbackTo(LedgerPoint point) {}
      };

  /** − Multi-peer: a storage failure while adopting on a {@code peer-follow} thread halts. */
  @Test
  @Timeout(60)
  void aStorageFailureAdoptingOnAPeerThreadHaltsTheNode(@TempDir Path dir) throws Exception {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip);
    ScriptedPeer peer =
        new ScriptedPeer(
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.AwaitReply()),
            Point.at(300, tip));
    MultiPeerFollower f = follower(db, peer, FAILING_SINK);
    Thread t = Thread.ofVirtual().start(() -> f.runPeer("peerA", () -> !peer.exhausted()));
    t.join(20_000);
    awaitHalt("the reorg sink's storage failure on the peer thread reaches NodeFatal");
  }

  /** − Single peer: a storage failure while adopting on the {@code --target} follow halts. */
  @Test
  @Timeout(60)
  void aStorageFailureAdoptingOnTheSinglePeerFollowHaltsTheNode(@TempDir Path dir)
      throws Exception {
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (ChainDb serverChain = new ChainDb(new ImmutableDb(dir.resolve("server")), 2160);
        ChainDb clientChain = new ChainDb(new ImmutableDb(dir.resolve("client")), 2160)) {
      byte[] prev = new byte[0];
      for (int n = 0; n <= 2; n++) {
        byte[] bare = bare(n, 100L * n, prev);
        ChainDb.Block block = servedBlock(bare);
        serverChain.addBlock(block);
        if (n <= 1) {
          clientChain.addBlock(block);
        }
        prev = block.hash();
      }
      try (Upstream upstream = new Upstream(serverChain)) {
        FollowParams params =
            FollowParams.builder(
                    NodeAppLoopbackBind.host(),
                    upstream.port(),
                    MAGIC,
                    clientChain,
                    running::get,
                    200)
                .withLedger(FAILING_SINK)
                .withDumpDir(dir.resolve("dump"))
                .build();
        follower =
            Thread.ofVirtual()
                .start(
                    () -> {
                      try {
                        FullNodeMain.followOnMain(() -> NodeFollower.follow(params));
                      } catch (Throwable ended) {
                        // the follow ended
                      }
                    });
        awaitHalt("the single-peer adoption's storage failure reaches NodeFatal");
      } finally {
        running.set(false);
        if (follower != null) {
          follower.interrupt();
          follower.join(5_000);
        }
      }
    }
  }

  /**
   * − The EB tx-body sidecar (the observer every EB closure passes, also from a peer's {@code
   * leios-fetch-client}) on a failing store halts: its write failure was logged and swallowed.
   */
  @Test
  @Timeout(30)
  void aFailingEbTxStoreHaltsTheNode(@TempDir Path dir) throws Exception {
    EbTxStore store = new EbTxStore(dir.resolve("eb-txs"));
    store.close(); // a closed store refuses the append with a StorageException (ClosedDBError)
    LeiosRelayStore demo = new LeiosRelayStore();
    LeiosBootWiring.wireEbTxObservers(store, null, demo, null);
    demo.putTxs(new DemoPoint(5, filled(32, 0xEB)), List.of(new byte[] {1, 2, 3}));
    awaitHalt("the EB tx-body sidecar's storage failure reaches NodeFatal");
  }

  /**
   * − The collateral-fee store (written by the sink apply, which runs on a peer thread for a fork
   * switch) on a failing store halts: its write failure was logged and swallowed.
   */
  @Test
  @Timeout(30)
  void aFailingCollateralFeeStoreHaltsTheNode(@TempDir Path dir) throws Exception {
    CollateralFeeStore store = CollateralFeeStore.open(dir.resolve("collateral-fees"));
    store.close(); // a closed store refuses the record with a StorageException (ClosedDBError)
    Transaction.Input collateral = new Transaction.Input(filled(32, 0x0C), 0);
    CollateralFeeRecorder recorder =
        new CollateralFeeRecorder(
            new BlockSink() {
              @Override
              public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

              @Override
              public void rollbackTo(LedgerPoint point) {}
            },
            input -> OptionalLong.of(5_000_000L),
            store);
    recorder.applyBlock(new LedgerPoint(10, filled(32, 0xAA)), invalidBlock(collateral));
    awaitHalt("the collateral-fee store's storage failure reaches NodeFatal");
  }

  // ---- multi-peer fixtures (as Regression_ws78_thread_error_policy) ---------------------------

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(prevHash.length == 0 ? new byte[] {(byte) 0xf6} : new CborWriter().writeBytes(prevHash).toByteArray())
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x40))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(bodyHashOf(EMPTY_BODY_SEGMENTS))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash))
        .toByteArray();
  }

  private static byte[] conwayBlock(byte[] bareHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static ChainDb ourChain(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev);
      BlockHeader bh = BlockHeader.decode(h);
      db.addBlock(
          new ChainDb.Block(
              bh.blockNo(), bh.slot(), bh.headerHash(), bh.prevHash(), h, new byte[] {0x01}));
      prev = bh.headerHash();
    }
    return db;
  }

  /** A scripted peer: a fixed intersection, a queue of replies, bodies for what it streamed. */
  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Deque<ChainSyncMessage> script = new ArrayDeque<>();
    private final List<byte[]> streamed = new ArrayList<>();
    private final Point intersect;

    ScriptedPeer(List<ChainSyncMessage> messages, Point intersect) {
      this.script.addAll(messages);
      this.intersect = intersect;
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(intersect, ANY_TIP);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      ChainSyncMessage msg = script.isEmpty() ? new ChainSyncMessage.Done() : script.removeFirst();
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        streamed.add(rf.header());
      }
      return msg;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      List<byte[]> out = new ArrayList<>();
      for (byte[] ns8 : streamed) {
        BlockHeader h = BlockHeader.decode(ns8);
        if (h.slot() >= from.slotNo() && h.slot() <= to.slotNo()) {
          out.add(conwayBlock(h.rawHeader()));
        }
      }
      return out;
    }

    @Override
    public void close() {}

    boolean exhausted() {
      return script.isEmpty();
    }
  }

  private static Supplier<PeerHeaderValidator> validatorFactory() {
    return () ->
        new PeerHeaderValidator(
            new PraosNonces(
                new Nonce(filled(32, 0x01)),
                new Nonce(filled(32, 0x02)),
                new Nonce(filled(32, 0x03)),
                new Nonce(filled(32, 0x04)),
                new Nonce(filled(32, 0x05))),
            0L,
            new HashMap<>(),
            -1L,
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            100L,
            (raw, nonce, sigma, lead, vrfHash) -> true,
            2160);
  }

  private static MultiPeerFollower follower(
      ChainDb db, MultiPeerFollower.PeerSession peer, BlockSink sink) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, sink),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(),
        8,
        address -> peer,
        Point.ORIGIN,
        0L,
        MultiPeerConfig.defaults());
  }

  // ---- single-peer fixtures -------------------------------------------------------------------

  /** The stored block: the ns8 ChainSync header and the full Conway block BlockFetch serves. */
  private static ChainDb.Block servedBlock(byte[] bare) {
    byte[] ns8 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockHeader.CONWAY_ERA)
            .writeEncoded(bare)
            .toByteArray();
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, conwayBlock(bare));
  }

  /** A ServerSocket upstream serving {@code chain} over ChainSync + BlockFetch. */
  private static final class Upstream implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final ChainDbChainReader reader;
    private final AtomicBoolean running = new AtomicBoolean(true);

    Upstream(ChainDb chain) throws IOException {
      this.serverSocket = NodeAppLoopbackBind.serverSocket();
      this.reader = new ChainDbChainReader(chain);
      Thread.ofVirtual().start(this::acceptLoop);
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    private void acceptLoop() {
      while (running.get()) {
        try {
          Socket socket = serverSocket.accept();
          Thread.ofVirtual().start(() -> serve(socket));
        } catch (IOException closed) {
          return;
        }
      }
    }

    private void serve(Socket socket) {
      try (socket) {
        socket.setTcpNoDelay(true);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        if (!(HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC)
            instanceof HandshakeResult.Accepted)) {
          return;
        }
        Thread.ofVirtual()
            .start(new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
        Thread.ofVirtual()
            .start(
                new ChainSyncServer(mux.responderChannel(MiniProtocolId.CHAIN_SYNC), reader)::run);
        Thread.ofVirtual()
            .start(
                new BlockFetchServer(mux.responderChannel(MiniProtocolId.BLOCK_FETCH), reader)
                    ::run);
        while (running.get() && !mux.isClosed()) {
          Thread.sleep(50);
        }
      } catch (Exception ended) {
        // the follow dropped us / we were closed
      }
    }

    @Override
    public void close() throws IOException {
      running.set(false);
      serverSocket.close();
    }
  }

  // ---- collateral-fee fixtures (as Regression_ws44_collateral_fee_is_the_resolved_balance) ------

  /** A Conway block whose one transaction is phase-2-invalid and forfeits {@code collateral}. */
  private static byte[] invalidBlock(Transaction.Input collateral) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x7F))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000L)
            .writeUInt(13)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(collateral.txId())
            .writeUInt(collateral.index())
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bare(1, 10, new byte[32]))
        .writeArrayHeader(1)
        .writeEncoded(body)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(1)
        .writeUInt(0) // invalid_transactions = [0]
        .toByteArray();
  }
}
