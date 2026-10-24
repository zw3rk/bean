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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET23-2: a second {@code Acquire} ({@code MsgAwaitAcquire}) while in {@code StAcquired} waits for
 * the mempool snapshot to change instead of re-serving the unchanged one. The first {@code Acquire}
 * in {@code StIdle} still replies immediately; once the handler's snapshot advances (by slot or by
 * transaction list) the waiting {@code Acquire} answers {@code Acquired(newSlot)} and the {@code
 * NextTx} cursor restarts at the new snapshot's first transaction.
 */
final class Regression_net23_2_localtxmonitor_await_acquire_waits_for_change {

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
  void isSameSnapshotComparesSlotAndByteListsNullSafely() {
    byte[] tx0 = {0x01};
    byte[] id0 = {0x03};
    LocalTxMonitorHandler.Snapshot a =
        new LocalTxMonitorHandler.Snapshot(7, List.of(tx0), List.of(id0), 1 << 20, 64);
    LocalTxMonitorHandler.Snapshot same =
        new LocalTxMonitorHandler.Snapshot(
            7, List.of(new byte[] {0x01}), List.of(new byte[] {0x03}), 1 << 20, 64);
    assertTrue(LocalTxMonitorHandler.Snapshot.isSameSnapshot(a, same));
    assertFalse(LocalTxMonitorHandler.Snapshot.isSameSnapshot(a, null));
    assertFalse(LocalTxMonitorHandler.Snapshot.isSameSnapshot(null, a));
    assertFalse(LocalTxMonitorHandler.Snapshot.isSameSnapshot(null, null));
    assertFalse(
        LocalTxMonitorHandler.Snapshot.isSameSnapshot(
            a, new LocalTxMonitorHandler.Snapshot(8, List.of(tx0), List.of(id0), 1 << 20, 64)));
    assertFalse(
        LocalTxMonitorHandler.Snapshot.isSameSnapshot(
            a,
            new LocalTxMonitorHandler.Snapshot(
                7, List.of(new byte[] {0x02}), List.of(id0), 1 << 20, 64)));
  }

  @Test
  @Timeout(30)
  void secondAcquireWaitsForSlotAdvanceAndResetsNextTxCursor() throws Exception {
    byte[] tx0 = {0x01};
    byte[] tx1 = {0x02};
    byte[] id0 = {0x03};
    AtomicReference<LocalTxMonitorHandler.Snapshot> current =
        new AtomicReference<>(
            new LocalTxMonitorHandler.Snapshot(100, List.of(tx0), List.of(id0), 1 << 20, 64));
    LocalTxMonitorHandler handler = current::get;

    connect();
    Thread server =
        Thread.ofVirtual()
            .start(
                new LocalTxMonitorServer(serverMux.responderChannel(LOCAL_TX_MONITOR), handler)
                    ::run);
    MuxChannel ch = clientMux.channel(LOCAL_TX_MONITOR);

    // Initial Acquire in StIdle replies immediately.
    ch.send(LocalTxMonitor.acquire());
    assertEquals(
        100, ((LocalTxMonitorMessage.Acquired) ch.receive(LocalTxMonitor::decode)).slotNo());

    // Second Acquire (MsgAwaitAcquire) in StAcquired: no reply while unchanged.
    ch.send(LocalTxMonitor.acquire());
    assertThrows(
        MuxException.class,
        () -> ch.receive(LocalTxMonitor::decode, TimeUnit.MILLISECONDS.toNanos(500)));

    // Advance the snapshot by slot; the waiter answers Acquired(newSlot) ...
    current.set(new LocalTxMonitorHandler.Snapshot(101, List.of(tx1), List.of(id0), 1 << 20, 64));
    assertEquals(
        101, ((LocalTxMonitorMessage.Acquired) ch.receive(LocalTxMonitor::decode)).slotNo());

    // ... and the NextTx cursor restarts at the new snapshot's first transaction.
    ch.send(LocalTxMonitor.nextTx());
    assertArrayEquals(
        tx1, ((LocalTxMonitorMessage.ReplyNextTx) ch.receive(LocalTxMonitor::decode)).txCbor());

    ch.send(LocalTxMonitor.release());
    ch.send(LocalTxMonitor.done());
    server.join(5_000);
    assertFalse(server.isAlive(), "Acquire/Release/Done still terminates cleanly");
  }

  @Test
  @Timeout(30)
  void secondAcquireWakesOnTxListChangeAtSameSlot() throws Exception {
    byte[] tx0 = {0x01};
    byte[] tx1 = {0x02};
    byte[] id0 = {0x03};
    AtomicReference<LocalTxMonitorHandler.Snapshot> current =
        new AtomicReference<>(
            new LocalTxMonitorHandler.Snapshot(100, List.of(tx0), List.of(id0), 1 << 20, 64));
    LocalTxMonitorHandler handler = current::get;

    connect();
    Thread server =
        Thread.ofVirtual()
            .start(
                new LocalTxMonitorServer(serverMux.responderChannel(LOCAL_TX_MONITOR), handler)
                    ::run);
    MuxChannel ch = clientMux.channel(LOCAL_TX_MONITOR);

    ch.send(LocalTxMonitor.acquire());
    assertEquals(
        100, ((LocalTxMonitorMessage.Acquired) ch.receive(LocalTxMonitor::decode)).slotNo());

    ch.send(LocalTxMonitor.acquire());
    assertThrows(
        MuxException.class,
        () -> ch.receive(LocalTxMonitor::decode, TimeUnit.MILLISECONDS.toNanos(500)));

    // Same slot, different transaction list: the waiter still wakes.
    current.set(
        new LocalTxMonitorHandler.Snapshot(100, List.of(tx0, tx1), List.of(id0), 1 << 20, 64));
    assertEquals(
        100, ((LocalTxMonitorMessage.Acquired) ch.receive(LocalTxMonitor::decode)).slotNo());

    ch.send(LocalTxMonitor.nextTx());
    assertArrayEquals(
        tx0, ((LocalTxMonitorMessage.ReplyNextTx) ch.receive(LocalTxMonitor::decode)).txCbor());

    ch.send(LocalTxMonitor.release());
    ch.send(LocalTxMonitor.done());
    server.join(5_000);
    assertFalse(server.isAlive(), "Acquire/Release/Done still terminates cleanly");
  }
}
