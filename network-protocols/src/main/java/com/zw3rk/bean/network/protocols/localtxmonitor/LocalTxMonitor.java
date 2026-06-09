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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.ValueLayout;

/** Wire codec for {@link LocalTxMonitorMessage} (local-tx-monitor.cddl). */
public final class LocalTxMonitor {

  private LocalTxMonitor() {}

  /** {@code [0]} — done. */
  public static byte[] done() {
    return new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray();
  }

  /** {@code [1]} — acquire (snapshot) the mempool. */
  public static byte[] acquire() {
    return new CborWriter().writeArrayHeader(1).writeUInt(1).toByteArray();
  }

  /** {@code [2, slotNo]} — acquired at a slot. */
  public static byte[] acquired(long slotNo) {
    return new CborWriter().writeArrayHeader(2).writeUInt(2).writeUInt(slotNo).toByteArray();
  }

  /** {@code [3]} — release the snapshot. */
  public static byte[] release() {
    return new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray();
  }

  /** {@code [5]} — next transaction. */
  public static byte[] nextTx() {
    return new CborWriter().writeArrayHeader(1).writeUInt(5).toByteArray();
  }

  /** {@code [6, tx]} — the next transaction (era-wrapped GenTx, appended verbatim). */
  public static byte[] replyNextTx(byte[] txCbor) {
    return new CborWriter().writeArrayHeader(2).writeUInt(6).writeEncoded(txCbor).toByteArray();
  }

  /** {@code [6]} — no more transactions in the snapshot. */
  public static byte[] replyNextTxNone() {
    return new CborWriter().writeArrayHeader(1).writeUInt(6).toByteArray();
  }

  /** {@code [7, txId]} — does the snapshot hold this (era-wrapped) GenTxId? */
  public static byte[] hasTx(byte[] txIdCbor) {
    return new CborWriter().writeArrayHeader(2).writeUInt(7).writeEncoded(txIdCbor).toByteArray();
  }

  /** {@code [8, bool]} — presence. */
  public static byte[] replyHasTx(boolean present) {
    return new CborWriter().writeArrayHeader(2).writeUInt(8).writeBool(present).toByteArray();
  }

  /** {@code [9]} — get mempool sizes. */
  public static byte[] getSizes() {
    return new CborWriter().writeArrayHeader(1).writeUInt(9).toByteArray();
  }

  /** {@code [10, [capacity, size, numberOfTxs]]} — the u32 size triple. */
  public static byte[] replyGetSizes(long capacityBytes, long sizeBytes, long numberOfTxs) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(10)
        .writeArrayHeader(3)
        .writeUInt(capacityBytes)
        .writeUInt(sizeBytes)
        .writeUInt(numberOfTxs)
        .toByteArray();
  }

  /** Decode one message. */
  public static LocalTxMonitorMessage decode(CborReader r) {
    long len = r.readArrayHeader();
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 0 -> {
        if (len != 1) throw new ProtocolException("Done expected arity 1, got " + len);
        yield new LocalTxMonitorMessage.Done();
      }
      case 1 -> {
        if (len != 1) throw new ProtocolException("Acquire expected arity 1, got " + len);
        yield new LocalTxMonitorMessage.Acquire();
      }
      case 2 -> {
        if (len != 2) throw new ProtocolException("Acquired expected arity 2, got " + len);
        yield new LocalTxMonitorMessage.Acquired(r.readUInt());
      }
      case 3 -> {
        if (len != 1) throw new ProtocolException("Release expected arity 1, got " + len);
        yield new LocalTxMonitorMessage.Release();
      }
      case 5 -> {
        if (len != 1) throw new ProtocolException("NextTx expected arity 1, got " + len);
        yield new LocalTxMonitorMessage.NextTx();
      }
      case 6 -> {
        if (len != 1 && len != 2) throw new ProtocolException("ReplyNextTx expected arity 1 or 2, got " + len);
        yield len == 1
            ? new LocalTxMonitorMessage.ReplyNextTx(null) // [6] = snapshot exhausted
            : new LocalTxMonitorMessage.ReplyNextTx(
                r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
      case 7 -> {
        if (len != 2) throw new ProtocolException("HasTx expected arity 2, got " + len);
        yield new LocalTxMonitorMessage.HasTx(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
      case 8 -> {
        if (len != 2) throw new ProtocolException("ReplyHasTx expected arity 2, got " + len);
        yield new LocalTxMonitorMessage.ReplyHasTx(r.readBool());
      }
      case 9 -> {
        if (len != 1) throw new ProtocolException("GetSizes expected arity 1, got " + len);
        yield new LocalTxMonitorMessage.GetSizes();
      }
      case 10 -> {
        if (len != 2) throw new ProtocolException("ReplyGetSizes expected arity 2, got " + len);
        r.readArrayHeader(); // [capacity, size, numberOfTxs]
        yield new LocalTxMonitorMessage.ReplyGetSizes(r.readUInt(), r.readUInt(), r.readUInt());
      }
      default -> throw new ProtocolException("unknown LocalTxMonitor message tag " + tag);
    };
  }
}
