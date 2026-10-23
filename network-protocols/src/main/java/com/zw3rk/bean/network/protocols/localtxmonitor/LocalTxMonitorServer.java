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

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Set;

/**
 * The responder (node) side of LocalTxMonitor. On {@code Acquire} we take a mempool snapshot and
 * reply {@code Acquired(slot)}; while acquired we stream it with {@code NextTx}, answer {@code
 * HasTx} and {@code GetSizes}, and {@code Release} returns to idle. {@code cardano-cli query
 * tx-mempool} drives Acquire then GetSizes / NextTx / HasTx.
 */
public final class LocalTxMonitorServer {

  private static final System.Logger LOG = System.getLogger(LocalTxMonitorServer.class.getName());

  private final MuxChannel channel;
  private final LocalTxMonitorHandler handler;

  public LocalTxMonitorServer(MuxChannel channel, LocalTxMonitorHandler handler) {
    this.channel = channel;
    this.handler = handler;
  }

  /** Serve until the client sends {@code MsgDone} or the channel closes. */
  public void run() {
    try {
      serve();
    } catch (MuxException closed) {
      return; // the client disconnected (the mux closed the channel)
    } catch (RuntimeException badMessage) {
      // N2C-A1: a malformed message, or a server-only message a client illegally sent, ends only
      // THIS protocol — not the whole N2C connection (which would kill an in-flight submit/query on
      // the same connection). Mirrors the LocalStateQuery hardening (STOR-15).
      LOG.log(
          System.Logger.Level.WARNING,
          "n2c tx-monitor: ending protocol on a bad client message: " + badMessage);
    }
  }

  private void serve() {
    LocalTxMonitorHandler.Snapshot snapshot = null;
    Set<ByteBuffer> txIdIndex = null;
    int cursor = 0;
    while (true) {
      LocalTxMonitorMessage message = channel.receive(LocalTxMonitor::decodeClientAgency);
      switch (message) {
        case LocalTxMonitorMessage.Acquire ignored -> {
          snapshot = handler.snapshot(); // (re)acquire a fresh snapshot, reset the cursor
          txIdIndex = indexTxIds(snapshot);
          cursor = 0;
          channel.send(LocalTxMonitor.acquired(snapshot.slotNo()));
        }
        case LocalTxMonitorMessage.NextTx ignored -> {
          requireAcquired(snapshot);
          channel.send(
              cursor < snapshot.txs().size()
                  ? LocalTxMonitor.replyNextTx(snapshot.txs().get(cursor++))
                  : LocalTxMonitor.replyNextTxNone());
        }
        case LocalTxMonitorMessage.HasTx hasTx -> {
          requireAcquired(snapshot);
          channel.send(
              LocalTxMonitor.replyHasTx(txIdIndex.contains(ByteBuffer.wrap(hasTx.txIdCbor()))));
        }
        case LocalTxMonitorMessage.GetSizes ignored -> {
          requireAcquired(snapshot);
          channel.send(
              LocalTxMonitor.replyGetSizes(
                  snapshot.capacityBytes(), snapshot.sizeBytes(), snapshot.txs().size()));
        }
        case LocalTxMonitorMessage.GetMeasures ignored -> {
          requireAcquired(snapshot);
          channel.send(LocalTxMonitor.replyGetMeasures(snapshot.txs().size(), snapshot.measures()));
        }
        case LocalTxMonitorMessage.Release ignored -> {
          snapshot = null; // back to idle
          txIdIndex = null;
          cursor = 0;
        }
        case LocalTxMonitorMessage.Done ignored -> {
          return;
        }
        default -> throw new ProtocolException("client must not send " + message);
      }
    }
  }

  private static void requireAcquired(LocalTxMonitorHandler.Snapshot snapshot) {
    if (snapshot == null) {
      throw new ProtocolException("LocalTxMonitor: request before Acquire");
    }
  }

  /**
   * Index a snapshot's GenTxIds for O(1) {@code HasTx} answers. The responder previously scanned
   * the list linearly per query, so a local client could force O(n) byte-comparisons per message;
   * the index is built once per Acquire and dropped on Release.
   */
  private static Set<ByteBuffer> indexTxIds(LocalTxMonitorHandler.Snapshot snapshot) {
    Set<ByteBuffer> index = new HashSet<>(Math.max(16, snapshot.txIds().size() * 2));
    for (byte[] txId : snapshot.txIds()) {
      index.add(ByteBuffer.wrap(txId));
    }
    return index;
  }
}
