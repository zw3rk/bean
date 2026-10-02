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
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.Optional;

/**
 * Initiator (client) side of LocalTxMonitor — the mirror of {@link LocalTxMonitorServer}. Drives
 * the protocol the way {@code cardano-cli query tx-mempool} does: {@link #acquire} a consistent
 * mempool snapshot, then read it with {@link #getSizes} (capacity / used bytes / count) and {@link
 * #nextTx} (each held transaction in turn, era-wrapped GenTx CBOR, empty when the snapshot is
 * exhausted), and {@link #release} / {@link #done} when finished. Lets a local client (e.g. our
 * wallet) display the node's live mempool.
 */
public final class LocalTxMonitorClient {

  private final MuxChannel channel;

  public LocalTxMonitorClient(MuxChannel channel) {
    this.channel = channel;
  }

  /** Acquire a consistent snapshot of the mempool; returns the slot it was taken at. */
  public long acquire() {
    channel.send(LocalTxMonitor.acquire());
    return expect(LocalTxMonitorMessage.Acquired.class).slotNo();
  }

  /** The acquired snapshot's size info: mempool capacity, used bytes, and transaction count. */
  public Sizes getSizes() {
    channel.send(LocalTxMonitor.getSizes());
    LocalTxMonitorMessage.ReplyGetSizes r = expect(LocalTxMonitorMessage.ReplyGetSizes.class);
    return new Sizes(r.capacityBytes(), r.sizeBytes(), r.numberOfTxs());
  }

  /**
   * The acquired snapshot's multi-dimensional measures (WS87, N2C ≥ v20): the held transaction
   * count and each named {@link LocalTxMonitorMessage.Measure} (size held / capacity).
   */
  public Measures getMeasures() {
    channel.send(LocalTxMonitor.getMeasures());
    LocalTxMonitorMessage.ReplyGetMeasures r = expect(LocalTxMonitorMessage.ReplyGetMeasures.class);
    return new Measures(r.txCount(), r.measures());
  }

  /**
   * The next transaction in the acquired snapshot (era-wrapped GenTx CBOR), or empty once the
   * snapshot is exhausted. Call repeatedly to stream the whole mempool.
   */
  public Optional<byte[]> nextTx() {
    channel.send(LocalTxMonitor.nextTx());
    return Optional.ofNullable(expect(LocalTxMonitorMessage.ReplyNextTx.class).txCbor());
  }

  /**
   * Release the acquired snapshot, returning the protocol to idle (a later acquire re-snapshots).
   */
  public void release() {
    channel.send(LocalTxMonitor.release());
  }

  /** Terminate the protocol on this connection. */
  public void done() {
    channel.send(LocalTxMonitor.done());
  }

  private <T extends LocalTxMonitorMessage> T expect(Class<T> type) {
    LocalTxMonitorMessage msg = channel.receive(LocalTxMonitor::decode);
    if (!type.isInstance(msg)) {
      throw new ProtocolException("expected " + type.getSimpleName() + ", got " + msg);
    }
    return type.cast(msg);
  }

  /** Mempool size info from {@link #getSizes}. */
  public record Sizes(long capacityBytes, long sizeBytes, long numberOfTxs) {}

  /** Mempool measures info from {@link #getMeasures}. */
  public record Measures(long txCount, java.util.List<LocalTxMonitorMessage.Measure> measures) {}
}
