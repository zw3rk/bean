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

import java.util.List;

/**
 * The Node-to-Client LocalTxMonitor messages (mini-protocol 9), per {@code local-tx-monitor.cddl} —
 * a client snapshots the mempool and inspects it ({@code cardano-cli query tx-mempool}):
 *
 * <pre>
 *   msgDone             = [0]                              ; client: close
 *   msgAcquire          = [1]                              ; client: snapshot the current mempool
 *   msgAcquired         = [2, slotNo]                      ; server: acquired at slot
 *   msgRelease          = [3]                              ; client: release the snapshot
 *   msgNextTx           = [5]                              ; client: next tx in the snapshot
 *   msgReplyNextTx      = [6] / [6, transaction]          ; server: a tx, or [6] when exhausted
 *   msgHasTx            = [7, txId]                        ; client: is this txId present?
 *   msgReplyHasTx       = [8, bool]                        ; server: presence
 *   msgGetSizes         = [9]                              ; client: mempool sizes
 *   msgReplyGetSizes    = [10, [capacity, size, numberOfTxs]] ; server: u32 triple
 *   msgGetMeasures      = [11]                              ; client: multi-dimensional measures
 *   msgReplyGetMeasures = [12, txCount, measuresMap]       ; server: txCount + {name: [size, cap]}
 * </pre>
 *
 * <p>{@code transaction} is the era-wrapped GenTx and {@code txId} the era-wrapped GenTxId — opaque
 * CBOR at the protocol level (the node's handler interprets them against its mempool). {@code
 * msgGetMeasures}/{@code msgReplyGetMeasures} (WS87) are only sent once the negotiated N2C version
 * is ≥ v20 (ouroboros-network 1.2.0.0 {@code LocalTxMonitor/Codec.hs:78-111}, {@code
 * canHandleMeasures = version >= LocalTxMonitor_V2}); below that this node never offers them and a
 * client never sends them.
 */
public sealed interface LocalTxMonitorMessage {

  /** {@code [0]} — close the protocol. */
  record Done() implements LocalTxMonitorMessage {}

  /** {@code [1]} — acquire (snapshot) the current mempool. */
  record Acquire() implements LocalTxMonitorMessage {}

  /** {@code [2, slotNo]} — snapshot acquired, taken at {@code slotNo}. */
  record Acquired(long slotNo) implements LocalTxMonitorMessage {}

  /** {@code [3]} — release the snapshot (back to idle). */
  record Release() implements LocalTxMonitorMessage {}

  /** {@code [5]} — request the next transaction in the snapshot. */
  record NextTx() implements LocalTxMonitorMessage {}

  /** {@code [6, tx]} (the era-wrapped GenTx) or {@code [6]} when the snapshot is exhausted. */
  record ReplyNextTx(byte[] txCbor) implements LocalTxMonitorMessage {
    public ReplyNextTx {
      if (txCbor != null) txCbor = txCbor.clone();
    }
  }

  /** {@code [7, txId]} — is this (era-wrapped) GenTxId in the snapshot? */
  record HasTx(byte[] txIdCbor) implements LocalTxMonitorMessage {
    public HasTx {
      txIdCbor = txIdCbor.clone();
    }
  }

  /** {@code [8, bool]} — presence answer. */
  record ReplyHasTx(boolean present) implements LocalTxMonitorMessage {}

  /** {@code [9]} — request the mempool sizes. */
  record GetSizes() implements LocalTxMonitorMessage {}

  /** {@code [10, [capacity, size, numberOfTxs]]} — mempool sizes (bytes, bytes, count). */
  record ReplyGetSizes(long capacityBytes, long sizeBytes, long numberOfTxs)
      implements LocalTxMonitorMessage {}

  /** {@code [11]} — request the multi-dimensional mempool measures (WS87, N2C ≥ v20). */
  record GetMeasures() implements LocalTxMonitorMessage {}

  /**
   * One named measure's {@code size}/{@code capacity} pair (ouroboros-network 1.2.0.0 {@code
   * LocalTxMonitor/Type.hs:168-180}, {@code SizeAndCapacity}). {@code name} is a stable identifier
   * (e.g. {@code "transaction_bytes"}, {@code "ex_units_steps"}) — {@code MeasureName}'s wire form
   * is a bare CBOR text string.
   */
  record Measure(String name, long size, long capacity) {}

  /**
   * {@code [12, txCount, measuresMap]} — the acquired snapshot's multi-dimensional measures: the
   * held transaction count ({@code u32}) and a map of named {@link Measure}s (capacity being the
   * mempool's own budget per dimension, size the sum over held transactions).
   */
  record ReplyGetMeasures(long txCount, List<Measure> measures) implements LocalTxMonitorMessage {
    public ReplyGetMeasures {
      measures = List.copyOf(measures);
    }
  }
}
