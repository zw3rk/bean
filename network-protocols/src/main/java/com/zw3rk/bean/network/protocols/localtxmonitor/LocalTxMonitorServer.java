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
import com.zw3rk.bean.network.protocols.Responders;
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
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return;
    } catch (RuntimeException failure) {
      // N2C-A1: a malformed message, or a server-only message a client illegally sent, ends only
      // THIS protocol — not the whole N2C connection (which would kill an in-flight submit/query on
      // the same connection). Mirrors the LocalStateQuery hardening (STOR-15).
      if (Responders.isPeerFault(failure)) {
        LOG.log(
            System.Logger.Level.WARNING,
            "n2c tx-monitor: ending protocol on a bad client message: " + failure);
      } else {
        // ZD153: not the client's doing — our own mempool handler failed. Still ends the protocol,
        // but must not be reported as the client's fault.
        LOG.log(
            System.Logger.Level.ERROR,
            "n2c tx-monitor: ending protocol on an internal handler fault: " + failure,
            failure);
      }
    }
  }

  private void serve() throws InterruptedException {
    LocalTxMonitorHandler.Snapshot snapshot = null;
    Set<ByteBuffer> txIdIndex = null;
    int cursor = 0;
    // NET5-2: the StIdle/StAcquired agency (ouroboros-network LocalTxMonitor/Type.hs): MsgDone is
    // valid only in StIdle, MsgRelease and every query only in StAcquired. Tracked explicitly so
    // MsgDone while acquired and MsgRelease while idle raise ProtocolException.
    boolean acquired = false;
    while (true) {
      LocalTxMonitorMessage message = channel.receive(LocalTxMonitor::decodeClientAgency);
      switch (message) {
        case LocalTxMonitorMessage.Acquire ignored -> {
          snapshot =
              acquired
                  // MsgAwaitAcquire: wait for a new snapshot, but not past the client's disconnect
                  ? handler.awaitSnapshot(snapshot, channel::isClosed)
                  : handler.snapshot(); // (re)acquire a fresh snapshot, reset the cursor
          txIdIndex = indexTxIds(snapshot, handler);
          cursor = 0;
          acquired = true;
          channel.send(LocalTxMonitor.acquired(snapshot.slotNo()));
        }
        case LocalTxMonitorMessage.NextTx ignored -> {
          requireAcquired(acquired);
          channel.send(
              cursor < snapshot.txs().size()
                  ? LocalTxMonitor.replyNextTx(snapshot.txs().get(cursor++))
                  : LocalTxMonitor.replyNextTxNone());
        }
        case LocalTxMonitorMessage.HasTx hasTx -> {
          requireAcquired(acquired);
          channel.send(
              LocalTxMonitor.replyHasTx(
                  txIdIndex.contains(handler.normalizeTxId(hasTx.txIdCbor()))));
        }
        case LocalTxMonitorMessage.GetSizes ignored -> {
          requireAcquired(acquired);
          channel.send(
              LocalTxMonitor.replyGetSizes(
                  snapshot.capacityBytes(), snapshot.sizeBytes(), snapshot.txs().size()));
        }
        case LocalTxMonitorMessage.GetMeasures ignored -> {
          requireAcquired(acquired);
          channel.send(LocalTxMonitor.replyGetMeasures(snapshot.txs().size(), snapshot.measures()));
        }
        case LocalTxMonitorMessage.Release ignored -> {
          requireAcquired(acquired);
          snapshot = null; // back to idle
          txIdIndex = null;
          cursor = 0;
          acquired = false;
        }
        case LocalTxMonitorMessage.Done ignored -> {
          requireIdle(acquired);
          return;
        }
        default -> throw new ProtocolException("client must not send " + message);
      }
    }
  }

  /**
   * NET5-2: queries and {@code MsgRelease} are StAcquired-only. Package-private so the state guard
   * is unit-tested directly.
   */
  static void requireAcquired(boolean acquired) {
    if (!acquired) {
      throw new ProtocolException("LocalTxMonitor: request before Acquire");
    }
  }

  /**
   * NET5-2: {@code MsgDone} is StIdle-only. Package-private so the state guard is unit-tested
   * directly.
   */
  static void requireIdle(boolean acquired) {
    if (acquired) {
      throw new ProtocolException("LocalTxMonitor: Done while acquired; Release first");
    }
  }

  /**
   * Index a snapshot's GenTxIds for O(1) {@code HasTx} answers. The responder previously scanned
   * the list linearly per query, so a local client could force O(n) byte-comparisons per message;
   * the index is built once per Acquire and dropped on Release.
   *
   * <p>N2C32-1: keys are the handler's {@link LocalTxMonitorHandler#normalizeTxId normalized} ids —
   * the same function the {@code HasTx} probe applies — so a non-canonical encoding of a held id
   * matches the indexed one.
   */
  private static Set<ByteBuffer> indexTxIds(
      LocalTxMonitorHandler.Snapshot snapshot, LocalTxMonitorHandler handler) {
    Set<ByteBuffer> index = new HashSet<>(Math.max(16, snapshot.txIds().size() * 2));
    for (byte[] txId : snapshot.txIds()) {
      index.add(handler.normalizeTxId(txId));
    }
    return index;
  }
}
