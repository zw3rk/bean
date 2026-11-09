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

import java.nio.ByteBuffer;
import java.util.List;

/**
 * Supplies the mempool snapshot a {@link LocalTxMonitorServer} serves. The node implements it over
 * its {@code Mempool}; the server stays generic over the era-wrapping of transactions and ids.
 */
public interface LocalTxMonitorHandler {

  /** Take a consistent snapshot of the current mempool. */
  Snapshot snapshot();

  /**
   * Block until the mempool snapshot differs from {@code previous} (or {@code previous} is null),
   * then return the fresh snapshot. Lets the server implement {@code MsgAwaitAcquire}: a second
   * {@code Acquire} while in {@code StAcquired} waits for new mempool content instead of re-serving
   * the unchanged one.
   */
  default Snapshot awaitSnapshot(Snapshot previous) throws InterruptedException {
    return awaitSnapshot(previous, () -> false);
  }

  /**
   * As {@link #awaitSnapshot(Snapshot)}, but gives up by throwing {@code cancelled}'s exception
   * once it reports true (ZD83): the server passes "the client's channel is closed", so a client
   * that disconnects while awaiting a change no longer leaves this thread polling for ever.
   */
  default Snapshot awaitSnapshot(Snapshot previous, java.util.function.BooleanSupplier cancelled)
      throws InterruptedException {
    while (true) {
      Snapshot current = snapshot();
      if (previous == null || !Snapshot.isSameSnapshot(previous, current)) {
        return current;
      }
      if (cancelled.getAsBoolean()) {
        throw new InterruptedException("LocalTxMonitor client went away while awaiting a change");
      }
      Thread.sleep(10);
    }
  }

  /**
   * N2C32-1: the {@code HasTx} index key of a raw {@code GenTxId} CBOR item. Upstream decodes the
   * id into its typed {@code (eraIndex, txId)} value and tests membership by value, so a valid
   * alternate CBOR representation of the same id (a non-minimal uint, a non-minimal array header, a
   * chunked indefinite byte string) still matches. The default is the identity — generic protocol
   * fixtures serve arbitrary opaque CBOR items — while the node's {@code MempoolTxMonitor}
   * overrides it with the canonical {@code [eraIndex, txId]} form. The server applies it both when
   * building the snapshot index and when probing it, so the two always agree.
   */
  default ByteBuffer normalizeTxId(byte[] rawTxIdCbor) {
    return ByteBuffer.wrap(rawTxIdCbor);
  }

  /**
   * An immutable mempool snapshot: the slot it was taken at, the held transactions as era-wrapped
   * GenTx CBOR and (in parallel) their era-wrapped GenTxId CBOR (for {@code HasTx} byte-matching),
   * the mempool capacity / used bytes, and (WS87) the multi-dimensional measures {@code
   * GetMeasures} serves.
   */
  record Snapshot(
      long slotNo,
      List<byte[]> txs,
      List<byte[]> txIds,
      long capacityBytes,
      long sizeBytes,
      List<LocalTxMonitorMessage.Measure> measures) {

    public Snapshot {
      measures = measures == null ? List.of() : List.copyOf(measures);
    }

    /** Compat: no measures supplied (pre-WS87 construction sites). */
    public Snapshot(
        long slotNo, List<byte[]> txs, List<byte[]> txIds, long capacityBytes, long sizeBytes) {
      this(slotNo, txs, txIds, capacityBytes, sizeBytes, List.of());
    }

    /** True iff both snapshots pin the same slot and the same tx id and tx byte lists. */
    public static boolean isSameSnapshot(Snapshot a, Snapshot b) {
      return a != null
          && b != null
          && a.slotNo == b.slotNo
          && sameByteList(a.txIds, b.txIds)
          && sameByteList(a.txs, b.txs);
    }

    private static boolean sameByteList(List<byte[]> a, List<byte[]> b) {
      if (a == b) {
        return true;
      }
      if (a == null || b == null || a.size() != b.size()) {
        return false;
      }
      for (int i = 0; i < a.size(); i++) {
        if (!java.util.Arrays.equals(a.get(i), b.get(i))) {
          return false;
        }
      }
      return true;
    }
  }
}
