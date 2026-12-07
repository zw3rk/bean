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
import java.util.ArrayList;
import java.util.List;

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
    // Hand-rolled: [6, txCbor] is 0x82 0x06 + the verbatim bytes — no writer alloc.
    byte[] out = new byte[2 + txCbor.length];
    out[0] = (byte) 0x82;
    out[1] = (byte) 0x06;
    System.arraycopy(txCbor, 0, out, 2, txCbor.length);
    return out;
  }

  /** {@code [6]} — no more transactions in the snapshot. */
  public static byte[] replyNextTxNone() {
    return new CborWriter().writeArrayHeader(1).writeUInt(6).toByteArray();
  }

  /** {@code [7, txId]} — does the snapshot hold this (era-wrapped) GenTxId? */
  public static byte[] hasTx(byte[] txIdCbor) {
    return new CborWriter(txIdCbor.length + 2)
        .writeArrayHeader(2)
        .writeUInt(7)
        .writeEncoded(txIdCbor)
        .toByteArray();
  }

  /** {@code [8, bool]} — presence. */
  public static byte[] replyHasTx(boolean present) {
    // Hand-rolled: [8, bool] is 0x82 0x08 + 0xF5/0xF4 — no writer alloc.
    return new byte[] {(byte) 0x82, (byte) 0x08, (byte) (present ? 0xF5 : 0xF4)};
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

  /** {@code [11]} — get the multi-dimensional mempool measures (WS87). */
  public static byte[] getMeasures() {
    return new CborWriter().writeArrayHeader(1).writeUInt(11).toByteArray();
  }

  /**
   * {@code [12, txCount, measuresMap]} (WS87). {@code measuresMap} is a plain (unversioned) CBOR
   * map {@code {text => [size, capacity]}} — ouroboros-network 1.2.0.0 {@code
   * LocalTxMonitor/Codec.hs:183-189} ({@code encodeMeasureMap}): {@code CBOR.encodeMapLen (Map.size
   * m) <> Map.foldMapWithKey f m}, always definite (no version-gated variable-length rule — this is
   * {@code cborg}'s own {@code encodeMapLen}, not cardano-ledger's {@code EncCBOR}), entries in
   * {@code MeasureName}'s {@code Ord} (ascending, plain string order for these ASCII identifiers).
   * Each entry is {@code name => [size, capacity]} ({@code encodeSizeAndCapacity}, {@code
   * :207-211}: a definite 2-element array of plain (non-negative) integers).
   */
  public static byte[] replyGetMeasures(
      long txCount, List<LocalTxMonitorMessage.Measure> measures) {
    List<LocalTxMonitorMessage.Measure> sorted = new ArrayList<>(measures);
    sorted.sort(java.util.Comparator.comparing(LocalTxMonitorMessage.Measure::name));
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(12).writeUInt(txCount);
    w.writeMapHeader(sorted.size());
    for (LocalTxMonitorMessage.Measure m : sorted) {
      w.writeText(m.name()).writeArrayHeader(2).writeUInt(m.size()).writeUInt(m.capacity());
    }
    return w.toByteArray();
  }

  /** Decode one message (either agency — the client side uses this for server replies). */
  public static LocalTxMonitorMessage decode(CborReader r) {
    long len = r.readArrayHeader();
    long tag = r.readUInt();
    return decodeRest(r, len, tag);
  }

  /**
   * Decode one client-agency message for the responder side. Server-agency tags (2, 6, 8, 10, 12)
   * are rejected BEFORE any payload is decoded: a local client must never send them, and decoding a
   * client-sent {@code ReplyGetMeasures} first would allocate an attacker-sized {@code ArrayList}
   * (up to the N2C channel cap) only for dispatch to reject it afterwards.
   */
  public static LocalTxMonitorMessage decodeClientAgency(CborReader r) {
    long len = r.readArrayHeader();
    long tag = r.readUInt();
    if (tag == 2 || tag == 6 || tag == 8 || tag == 10 || tag == 12) {
      throw new ProtocolException("LocalTxMonitor: client must not send server-agency tag " + tag);
    }
    return decodeRest(r, len, tag);
  }

  /**
   * Read a {@code Word32} field ({@code 0..0xFFFF_FFFFL}): mempool sizes are 32-bit counters and a
   * wider value is a protocol violation, not a silently truncated count.
   */
  /** AD114: the most measure entries a ReplyGetMeasures may declare. */
  static final int MAX_MEASURES = 64;

  private static long readWord32(CborReader r, String fieldName) {
    long v = r.readUInt();
    if (Long.compareUnsigned(v, 0xFFFF_FFFFL) > 0) {
      throw new ProtocolException(fieldName + " out of Word32 range: " + Long.toUnsignedString(v));
    }
    return v;
  }

  private static LocalTxMonitorMessage decodeRest(CborReader r, long len, long tag) {
    // NET5-1: validate the 64-bit tag before narrowing: a tag >= 2^32 whose low 32 bits alias a
    // valid message must not truncate into dispatch. This covers both decode() and
    // decodeClientAgency(), which both funnel here.
    if (tag < 0 || tag > Integer.MAX_VALUE) {
      throw new ProtocolException(
          "unknown LocalTxMonitor message tag " + Long.toUnsignedString(tag));
    }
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
        if (len != 1 && len != 2)
          throw new ProtocolException("ReplyNextTx expected arity 1 or 2, got " + len);
        yield len == 1
            ? new LocalTxMonitorMessage.ReplyNextTx(null) // [6] = snapshot exhausted
            : new LocalTxMonitorMessage.ReplyNextTx(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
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
        long tupleLen = r.readArrayHeader(); // [capacity, size, numberOfTxs]
        if (tupleLen != 3) {
          throw new ProtocolException(
              "ReplyGetSizes expected 3-element sizes tuple, got " + tupleLen);
        }
        yield new LocalTxMonitorMessage.ReplyGetSizes(
            readWord32(r, "ReplyGetSizes.capacity"),
            readWord32(r, "ReplyGetSizes.size"),
            readWord32(r, "ReplyGetSizes.numberOfTxs"));
      }
      case 11 -> {
        if (len != 1) throw new ProtocolException("GetMeasures expected arity 1, got " + len);
        yield new LocalTxMonitorMessage.GetMeasures();
      }
      case 12 -> {
        if (len != 3) throw new ProtocolException("ReplyGetMeasures expected arity 3, got " + len);
        long txCount = readWord32(r, "ReplyGetMeasures.txCount");
        long n = r.readMapHeader();
        if (n < 0) {
          // CN115: the reference decodes with CBOR.decodeMapLen, which is definite-only.
          throw new ProtocolException("ReplyGetMeasures: measures map must be definite-length");
        }
        // AD114: a mempool reports a handful of measures; bound the declared count so one frame
        // cannot be amplified into a large object list.
        if (n > MAX_MEASURES) {
          throw new ProtocolException(
              "ReplyGetMeasures: " + n + " measures exceeds the cap of " + MAX_MEASURES);
        }
        // CN116: the reference builds a Map (Map.fromList): a repeated key keeps the LAST value.
        // LinkedHashMap.put keeps the first key's position and replaces the value — same content.
        java.util.Map<String, LocalTxMonitorMessage.Measure> byName =
            new java.util.LinkedHashMap<>();
        for (long i = 0; i < n; i++) {
          String name = r.readTextString();
          long pairLen = r.readArrayHeader(); // [size, capacity]
          if (pairLen != 2) {
            throw new ProtocolException(
                "ReplyGetMeasures expected 2-element sizeAndCapacity tuple, got " + pairLen);
          }
          byName.put(name, new LocalTxMonitorMessage.Measure(name, r.readUInt(), r.readUInt()));
        }
        List<LocalTxMonitorMessage.Measure> measures = new ArrayList<>(byName.values());
        yield new LocalTxMonitorMessage.ReplyGetMeasures(txCount, measures);
      }
      default -> throw new ProtocolException("unknown LocalTxMonitor message tag " + tag);
    };
  }
}
