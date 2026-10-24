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
package com.zw3rk.bean.network.protocols.localtxmonitor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end LocalTxMonitor: a client acquires the mempool snapshot, reads the sizes, streams the
 * transactions to exhaustion, checks presence (hit + miss), then releases and closes — the shape
 * {@code cardano-cli query tx-mempool} drives. The handler returns a fixed two-tx snapshot.
 *
 * <p>Runs over a real loopback {@link SocketChannel} pair (the production transport), not piped
 * in-memory streams: this protocol does many small request/response round-trips, and {@code
 * PipedInputStream}'s reader/writer-thread bookkeeping can deadlock under that pattern with virtual
 * threads — a harness artifact, not a mux/protocol issue (a live {@code cardano-cli} drives the
 * same many-round-trip flow over a Unix socket without trouble).
 */
final class LocalTxMonitorLoopbackTest {

  private static final int LOCAL_TX_MONITOR = 9; // N2C mini-protocol id

  private Mux clientMux;
  private Mux serverMux;
  private SocketChannel clientChannel;
  private SocketChannel serverChannel;

  @AfterEach
  void tearDown() throws IOException {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
    if (clientChannel != null) {
      clientChannel.close();
    }
    if (serverChannel != null) {
      serverChannel.close();
    }
  }

  /** Connect a loopback TCP socket pair and mux both ends. */
  private void connect() throws IOException {
    try (ServerSocketChannel listener = ServerSocketChannel.open()) {
      listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      clientChannel = SocketChannel.open(listener.getLocalAddress());
      serverChannel = listener.accept();
    }
    clientMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(clientChannel), Channels.newOutputStream(clientChannel)));
    serverMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(serverChannel), Channels.newOutputStream(serverChannel)));
    clientMux.start();
    serverMux.start();
  }

  @Test
  @Timeout(30)
  void acquireSizesStreamHasTxReleaseDone() throws IOException {
    // tx/id payloads must be complete CBOR items (the codec reads one item each, as real
    // era-wrapped GenTx/GenTxId are); single-byte uints are the simplest such items.
    byte[] tx0 = {0x01};
    byte[] tx1 = {0x02};
    byte[] id0 = {0x03};
    byte[] id1 = {0x04};
    LocalTxMonitorHandler handler =
        () ->
            new LocalTxMonitorHandler.Snapshot(
                123, List.of(tx0, tx1), List.of(id0, id1), 1 << 20, 64);

    connect();
    Thread server =
        Thread.ofVirtual()
            .start(
                new LocalTxMonitorServer(serverMux.responderChannel(LOCAL_TX_MONITOR), handler)
                    ::run);

    MuxChannel ch = clientMux.channel(LOCAL_TX_MONITOR);

    ch.send(LocalTxMonitor.acquire());
    assertEquals(
        123, ((LocalTxMonitorMessage.Acquired) ch.receive(LocalTxMonitor::decode)).slotNo());

    ch.send(LocalTxMonitor.getSizes());
    LocalTxMonitorMessage.ReplyGetSizes sizes =
        (LocalTxMonitorMessage.ReplyGetSizes) ch.receive(LocalTxMonitor::decode);
    assertEquals(1 << 20, sizes.capacityBytes());
    assertEquals(2, sizes.numberOfTxs());

    // Stream both transactions, then exhaustion ([6] with a null payload).
    ch.send(LocalTxMonitor.nextTx());
    assertArrayEquals(
        tx0, ((LocalTxMonitorMessage.ReplyNextTx) ch.receive(LocalTxMonitor::decode)).txCbor());
    ch.send(LocalTxMonitor.nextTx());
    assertArrayEquals(
        tx1, ((LocalTxMonitorMessage.ReplyNextTx) ch.receive(LocalTxMonitor::decode)).txCbor());
    ch.send(LocalTxMonitor.nextTx());
    assertNull(((LocalTxMonitorMessage.ReplyNextTx) ch.receive(LocalTxMonitor::decode)).txCbor());

    // Presence: a held id hits, an unknown id misses.
    ch.send(LocalTxMonitor.hasTx(id1));
    assertTrue(((LocalTxMonitorMessage.ReplyHasTx) ch.receive(LocalTxMonitor::decode)).present());
    ch.send(LocalTxMonitor.hasTx(new byte[] {0x05}));
    assertFalse(((LocalTxMonitorMessage.ReplyHasTx) ch.receive(LocalTxMonitor::decode)).present());

    ch.send(LocalTxMonitor.release());
    ch.send(LocalTxMonitor.done());
    server.interrupt();
  }

  /**
   * N2C-A1: a malformed message on the LocalTxMonitor channel must end <em>only</em> this protocol
   * cleanly — the server returns, no exception escapes onto its bare thread — rather than the prior
   * {@code throw} that left the protocol thread dying uncaught. Mirrors the LocalStateQuery
   * hardening (STOR-15). Without the fix the captured throwable is non-null (the re-thrown decode
   * error).
   */
  @Test
  @Timeout(30)
  void malformedMessageEndsTheProtocolCleanlyWithoutThrowing()
      throws IOException, InterruptedException {
    LocalTxMonitorHandler handler =
        () -> new LocalTxMonitorHandler.Snapshot(1, List.of(), List.of(), 1 << 20, 0);
    connect();
    AtomicReference<Throwable> escaped = new AtomicReference<>();
    CountDownLatch done = new CountDownLatch(1);
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                new LocalTxMonitorServer(serverMux.responderChannel(LOCAL_TX_MONITOR), handler)
                    .run();
              } catch (Throwable t) {
                escaped.set(t);
              } finally {
                done.countDown();
              }
            });
    // A complete-but-undecodable message (CBOR null where a message array is expected): decode
    // raises a CborException, which the server must now swallow and end its protocol.
    clientMux.channel(LOCAL_TX_MONITOR).send(new byte[] {(byte) 0xF6});
    assertTrue(done.await(10, TimeUnit.SECONDS), "the server must terminate, not hang");
    assertNull(
        escaped.get(),
        "a malformed client message must end the protocol cleanly, not escape as an exception");
  }

  @Test
  @Timeout(30)
  void clientApiAcquiresSizesAndStreamsTheSnapshot() throws IOException {
    byte[] tx0 = {0x01};
    byte[] tx1 = {0x02};
    LocalTxMonitorHandler handler =
        () -> new LocalTxMonitorHandler.Snapshot(123, List.of(tx0, tx1), List.of(), 1 << 20, 64);

    connect();
    Thread server =
        Thread.ofVirtual()
            .start(
                new LocalTxMonitorServer(serverMux.responderChannel(LOCAL_TX_MONITOR), handler)
                    ::run);

    // Drive the protocol through the high-level client (the wrapper the wallet uses).
    LocalTxMonitorClient client = new LocalTxMonitorClient(clientMux.channel(LOCAL_TX_MONITOR));

    assertEquals(123, client.acquire(), "acquired at the snapshot slot");
    LocalTxMonitorClient.Sizes sizes = client.getSizes();
    assertEquals(2, sizes.numberOfTxs());
    assertEquals(1 << 20, sizes.capacityBytes());
    assertEquals(64, sizes.sizeBytes());

    assertArrayEquals(tx0, client.nextTx().orElseThrow(), "first tx streamed");
    assertArrayEquals(tx1, client.nextTx().orElseThrow(), "second tx streamed");
    assertTrue(client.nextTx().isEmpty(), "snapshot exhausted");

    client.release();
    client.done();
    server.interrupt();
  }

  /**
   * N2C32-1: the server indexes the snapshot AND probes it through {@link
   * LocalTxMonitorHandler#normalizeTxId}, so a {@code HasTx} probe carrying a valid alternate
   * encoding of a held id hits. The handler here canonicalizes single-byte uints (including the
   * non-minimal {@code 0x18}-form) the way the node's {@code MempoolTxMonitor} canonicalizes {@code
   * [eraIndex, txId]}.
   */
  @Test
  @Timeout(30)
  void hasTxMatchesThroughTheHandlerNormalizer() throws IOException {
    byte[] tx0 = {0x01};
    byte[] id0 = {0x03};
    LocalTxMonitorHandler handler =
        new LocalTxMonitorHandler() {
          @Override
          public Snapshot snapshot() {
            return new Snapshot(7, List.of(tx0), List.of(id0), 1 << 20, 64);
          }

          @Override
          public java.nio.ByteBuffer normalizeTxId(byte[] rawTxIdCbor) {
            if (rawTxIdCbor.length == 2 && rawTxIdCbor[0] == 0x18) {
              return java.nio.ByteBuffer.wrap(new byte[] {rawTxIdCbor[1]});
            }
            return java.nio.ByteBuffer.wrap(rawTxIdCbor);
          }
        };

    connect();
    Thread server =
        Thread.ofVirtual()
            .start(
                new LocalTxMonitorServer(serverMux.responderChannel(LOCAL_TX_MONITOR), handler)
                    ::run);

    MuxChannel ch = clientMux.channel(LOCAL_TX_MONITOR);
    ch.send(LocalTxMonitor.acquire());
    assertEquals(7, ((LocalTxMonitorMessage.Acquired) ch.receive(LocalTxMonitor::decode)).slotNo());

    // The canonical id hits, as before.
    ch.send(LocalTxMonitor.hasTx(id0));
    assertTrue(((LocalTxMonitorMessage.ReplyHasTx) ch.receive(LocalTxMonitor::decode)).present());
    // (+) a non-minimal encoding of the same value hits too: index and probe agree.
    ch.send(LocalTxMonitor.hasTx(new byte[] {0x18, 0x03}));
    assertTrue(
        ((LocalTxMonitorMessage.ReplyHasTx) ch.receive(LocalTxMonitor::decode)).present(),
        "a non-minimal encoding of a held id must hit");
    // (-) a different value still misses.
    ch.send(LocalTxMonitor.hasTx(new byte[] {0x04}));
    assertFalse(((LocalTxMonitorMessage.ReplyHasTx) ch.receive(LocalTxMonitor::decode)).present());

    ch.send(LocalTxMonitor.release());
    ch.send(LocalTxMonitor.done());
    server.interrupt();
  }
}
