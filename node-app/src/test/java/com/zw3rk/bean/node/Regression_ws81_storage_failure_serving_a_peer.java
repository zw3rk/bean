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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryServer;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.relay.MempoolTxConsumer;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.storage.StorageException;
import com.zw3rk.bean.storage.StorageFailures;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS81 item 3 (owner decision 2026-10-01): a storage failure is node-wide wherever it occurs, as
 * upstream's {@code consensusRethrowPolicy} makes it even on a peer's mini-protocol thread ({@code
 * release-ouroboros-consensus-4.2.0.0} {@code Node/RethrowPolicy.hs:55-90}). These are the
 * per-connection paths that SERVE a peer or a local client from storage, or admit its transaction
 * against the stored UTxO. Before WS81 each one caught the storage failure and ended only that
 * connection (or turned it into a rejected transaction), and the node ran on with a failing store.
 *
 * <p>The production classifier ({@link StorageFailures#isStorageFailure}) is registered as {@code
 * FullNodeMain.main} registers it; a recording halter stands in for the JVM halt.
 */
final class Regression_ws81_storage_failure_serving_a_peer {

  private static final long MAGIC = 42L;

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
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within 10 s: " + what);
      }
      Thread.sleep(20);
    }
  }

  /** A chain store whose reads fail as ImmutableDb's do on a disk read error. */
  private static ChainReader failingStore() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        throw diskReadFailed();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        throw diskReadFailed();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        throw diskReadFailed();
      }
    };
  }

  private static StorageException diskReadFailed() {
    return new StorageException(
        "reading block 7 failed", new IOException("injected: Input/output error"));
  }

  private static Mux dialAndHandshake(RelayServer relay) throws IOException {
    Socket socket = new Socket();
    socket.connect(NodeAppLoopbackBind.address(relay.port()), 5000);
    Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
    mux.start();
    assertInstanceOf(
        HandshakeResult.Accepted.class,
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
    return mux;
  }

  /** − Serving ChainSync (relay {@code chainsync-server}) from a failing store halts the node. */
  @Test
  @Timeout(30)
  void aStorageFailureServingChainSyncHaltsTheNode() throws Exception {
    try (RelayServer relay = NodeAppLoopbackBind.relay(MAGIC, failingStore())) {
      relay.start();
      Mux client = dialAndHandshake(relay);
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  new ChainSyncClient(client.channel(MiniProtocolId.CHAIN_SYNC))
                      .findIntersect(List.of(Point.at(7, new byte[32])));
                } catch (RuntimeException closed) {
                  // the server ends the connection instead of replying
                }
              });
      awaitHalt("the chain-sync server's storage failure reaches NodeFatal");
    }
  }

  /** − Serving BlockFetch (relay {@code blockfetch-server}) from a failing store halts the node. */
  @Test
  @Timeout(30)
  void aStorageFailureServingBlockFetchHaltsTheNode() throws Exception {
    try (RelayServer relay = NodeAppLoopbackBind.relay(MAGIC, failingStore())) {
      relay.start();
      Mux client = dialAndHandshake(relay);
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  new BlockFetchClient(client.channel(MiniProtocolId.BLOCK_FETCH))
                      .fetchRange(Point.at(7, new byte[32]), Point.at(7, new byte[32]));
                } catch (RuntimeException closed) {
                  // the server ends the connection instead of replying
                }
              });
      awaitHalt("the block-fetch server's storage failure reaches NodeFatal");
    }
  }

  /** − A LocalStateQuery answered from a failing store (N2C) halts the node. */
  @Test
  @Timeout(30)
  void aStorageFailureAnsweringALocalStateQueryHaltsTheNode() throws Exception {
    try (Muxes m = new Muxes()) {
      Thread.ofVirtual()
          .start(
              new LocalStateQueryServer(
                      m.server.responderChannel(LOCAL_STATE_QUERY),
                      query -> {
                        throw diskReadFailed();
                      })
                  ::run);
      MuxChannel lsq = m.client.channel(LOCAL_STATE_QUERY);
      lsq.send(LocalStateQuery.acquireVolatileTip());
      lsq.receiveItem(); // MsgAcquired
      lsq.send(LocalStateQuery.query(new CborWriter().writeArrayHeader(0).toByteArray()));
      awaitHalt("the local-state-query server's storage failure reaches NodeFatal");
    }
  }

  /**
   * − A transaction admitted from a peer (the {@code txsub2-server}'s consumer) is validated
   * against a CORRUPT UTxO store. The mempool turns every validation exception into a rejected
   * transaction, so before WS81 the corruption read as one bad transaction and the node ran on.
   */
  @Test
  @Timeout(30)
  void aCorruptUtxoStoreUnderAdmissionHaltsTheNode(@TempDir Path dir) throws Exception {
    byte[] txA = filled(32, 0xA1);
    Path base = dir.resolve("base");
    RawUtxoStore.build(
            base,
            List.of(new RawUtxoStore.Entry(txA, 0, txOut(enterpriseAddress(0x21), 5_000_000L)))
                .iterator())
        .close();
    corruptFirstRecordLength(base.resolve("utxo.idx"));
    try (RawUtxoStore raw = RawUtxoStore.open(base);
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, raw, overlay, new LedgerPoint(1, filled(32, 1)), 16, 8, null);
      Mempool mempool =
          new Mempool(utxo.liveView(), new ProtocolParams(0, 0, 0, 0, 0, 0), -1, 1 << 20);
      new MempoolTxConsumer(mempool).receive(spending(txA));
      assertTrue(mempool.snapshot().isEmpty(), "the transaction was not admitted");
      awaitHalt("the corrupt UTxO store reaches NodeFatal through the admission");
    }
  }

  /** + A store answer that is NOT a storage failure keeps its per-connection handling. */
  @Test
  @Timeout(30)
  void aNonStorageFailureServingChainSyncDoesNotHalt() throws Exception {
    ChainReader buggy =
        new ChainReader() {
          @Override
          public Tip tip() {
            return new Tip(Point.ORIGIN, 0);
          }

          @Override
          public Optional<Point> findIntersect(List<Point> points) {
            throw new IllegalArgumentException("injected: not a storage failure");
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return Optional.empty();
          }

          @Override
          public Optional<byte[]> block(Point point) {
            return Optional.empty();
          }
        };
    try (RelayServer relay = NodeAppLoopbackBind.relay(MAGIC, buggy)) {
      relay.start();
      Mux client = dialAndHandshake(relay);
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  new ChainSyncClient(client.channel(MiniProtocolId.CHAIN_SYNC))
                      .findIntersect(List.of(Point.at(7, new byte[32])));
                } catch (RuntimeException closed) {
                  // the server ends the responder
                }
              });
      await(client::isClosed, "the connection ends");
      assertEquals(List.of(), halts, "only a storage failure is node-wide");
    }
  }

  /** − {@code FullNodeMain} registers the storage classifier when it arms the halt. */
  @Test
  void fullNodeMainRegistersTheStorageClassifier() {
    NodeFatal.classifyNodeWide(null); // as a fresh JVM: nothing classified yet
    FullNodeMain.armNodeFatal(halts::add);
    assertTrue(
        NodeFatal.failIfNodeWide("ws81", diskReadFailed()), "a storage failure is node-wide");
    assertEquals(List.of(NodeFatal.EXIT_CODE), halts);
  }

  // ---- fixtures
  // ----------------------------------------------------------------------------------

  /** N2C LocalStateQuery mini-protocol number. */
  private static final int LOCAL_STATE_QUERY = 7;

  /** A connected client/server mux pair over loopback TCP. */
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

  /**
   * Overwrite record 0's value length in a {@code utxo.idx} (header 16 bytes, then key 40 ‖ offset
   * 8 ‖ len 4) with a length past the data file — the corruption {@code RawUtxoStore.get} detects
   * (STOR-10) and reports as a {@link StorageException}.
   */
  private static void corruptFirstRecordLength(Path idx) throws IOException {
    try (FileChannel ch = FileChannel.open(idx, StandardOpenOption.WRITE)) {
      ch.write(ByteBuffer.allocate(4).putInt(0, Integer.MAX_VALUE), 16 + 40 + 8);
    }
  }

  /** A standalone Conway transaction spending {@code (txId, 0)}: {@code [body, {}, true, null]}. */
  private static byte[] spending(byte[] txId) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(enterpriseAddress(0x22), 4_000_000L))
        .writeUInt(2)
        .writeUInt(200_000L)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] enterpriseAddress(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, key payment, testnet
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
