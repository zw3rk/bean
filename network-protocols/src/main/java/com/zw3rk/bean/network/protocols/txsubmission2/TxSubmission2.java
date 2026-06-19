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
package com.zw3rk.bean.network.protocols.txsubmission2;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Codec for TxSubmission2 (N2N mini-protocol 4). One {@link #encode} / {@link #decode} per message;
 * the wire format is in {@code lode/research/ouroboros-network/tx-submission2.md}.
 *
 * <p>Cardano envelopes are applied here: a txid goes on the wire as {@code [6, bstr32]} and a tx as
 * {@code [6, #6.24(bstr .cbor conway_tx)]} (HardFork era index 6 = Conway). The three list-bearing
 * messages encode their lists indefinite-length ({@code 0x9f … 0xff}); decode accepts both forms
 * (RFC 8949 §3.4) — a real node emits indefinite, mirroring the FindIntersect points list.
 */
public final class TxSubmission2 {

  private TxSubmission2() {}

  /**
   * The CardanoBlock HardFork era index for Conway in the GenTx/GenTxId NS (header-side, not 7).
   */
  public static final int CONWAY_ERA = Era.CONWAY.telescopeIndex();

  // ----- encode -----

  public static byte[] encode(TxSubmission2Message message) {
    return switch (message) {
      case TxSubmission2Message.Init ignored ->
          new CborWriter().writeArrayHeader(1).writeUInt(6).toByteArray();
      case TxSubmission2Message.Done ignored ->
          new CborWriter().writeArrayHeader(1).writeUInt(4).toByteArray();
      case TxSubmission2Message.RequestTxIds r ->
          new CborWriter()
              .writeArrayHeader(4)
              .writeUInt(0)
              .writeBool(r.blocking())
              .writeUInt(r.ackNo())
              .writeUInt(r.reqNo())
              .toByteArray();
      case TxSubmission2Message.ReplyTxIds r -> {
        CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(1).beginIndefiniteArray();
        for (TxSubmission2Message.TxIdAndSize e : r.txIds()) {
          w.writeArrayHeader(2); // [txId, size]
          writeTxId(w, e.txId());
          w.writeUInt(e.size());
        }
        yield w.writeBreak().toByteArray();
      }
      case TxSubmission2Message.RequestTxs r -> {
        CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(2).beginIndefiniteArray();
        for (byte[] txId : r.txIds()) {
          writeTxId(w, txId);
        }
        yield w.writeBreak().toByteArray();
      }
      case TxSubmission2Message.ReplyTxs r -> {
        CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(3).beginIndefiniteArray();
        for (byte[] tx : r.txs()) {
          writeTx(w, tx);
        }
        yield w.writeBreak().toByteArray();
      }
    };
  }

  /** A txid on the wire: the era arm {@code [6, bstr32]}. */
  private static void writeTxId(CborWriter w, byte[] txId) {
    w.writeArrayHeader(2).writeUInt(CONWAY_ERA).writeBytes(txId);
  }

  /** A tx on the wire: the era arm {@code [6, #6.24(bstr .cbor conway_tx)]}. */
  private static void writeTx(CborWriter w, byte[] conwayTx) {
    w.writeArrayHeader(2).writeUInt(CONWAY_ERA).writeCborInCbor(conwayTx);
  }

  // ----- decode -----

  public static TxSubmission2Message decode(CborReader r) {
    long arity = r.readArrayHeader();
    int tag = (int) r.readUInt();
    return switch (tag) {
      case 6 -> {
        if (arity != 1) throw new ProtocolException("Init: expected arity 1, got " + arity);
        yield new TxSubmission2Message.Init();
      }
      case 4 -> {
        if (arity != 1) throw new ProtocolException("Done: expected arity 1, got " + arity);
        yield new TxSubmission2Message.Done();
      }
      case 0 -> {
        if (arity != 4) throw new ProtocolException("RequestTxIds: expected arity 4, got " + arity);
        // ackNo and reqNo are Word16 (the node decodes them as such, failing on overflow). Range-
        // check them rather than silently truncating an over-range value with a bare (int) cast.
        yield new TxSubmission2Message.RequestTxIds(r.readBool(), readWord16(r), readWord16(r));
      }
      case 1 -> {
        if (arity != 2) throw new ProtocolException("ReplyTxIds: expected arity 2, got " + arity);
        yield new TxSubmission2Message.ReplyTxIds(
            readList(
                r,
                rr -> {
                  rr.readArrayHeader(); // [txId, size]
                  byte[] txId = readTxId(rr);
                  return new TxSubmission2Message.TxIdAndSize(txId, rr.readUInt());
                }));
      }
      case 2 -> {
        if (arity != 2) throw new ProtocolException("RequestTxs: expected arity 2, got " + arity);
        yield new TxSubmission2Message.RequestTxs(readList(r, TxSubmission2::readTxId));
      }
      case 3 -> {
        if (arity != 2) throw new ProtocolException("ReplyTxs: expected arity 2, got " + arity);
        yield new TxSubmission2Message.ReplyTxs(readList(r, TxSubmission2::readTx));
      }
      default -> throw new ProtocolException("unexpected TxSubmission2 message tag " + tag);
    };
  }

  /** Read the 32-byte txid out of its {@code [6, bstr32]} era arm. */
  private static byte[] readTxId(CborReader r) {
    r.readArrayHeader();
    requireConwayEra(r.readUInt(), "txid");
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  /** Read a {@code Word16} field, rejecting an over-range value instead of truncating it. */
  private static int readWord16(CborReader r) {
    long v = r.readUInt();
    if (v > 0xFFFF) {
      throw new ProtocolException("TxSubmission2 Word16 field out of range: " + v);
    }
    return (int) v;
  }

  /** Read the inner Conway tx CBOR out of its {@code [6, #6.24(tx)]} era arm. */
  private static byte[] readTx(CborReader r) {
    r.readArrayHeader();
    requireConwayEra(r.readUInt(), "tx");
    return r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE);
  }

  /**
   * Enforce the Conway era arm, naming the era via the registry: a recognised-but-not-yet-decodable
   * era vs an unknown index get distinct, clearer messages than a bare "non-Conway ... index N".
   */
  private static void requireConwayEra(long era, String what) {
    if (era != CONWAY_ERA) {
      throw new ProtocolException(
          Era.forTelescopeIndex((int) era)
              .map(e -> what + " era " + e + " (index " + era + ") is not yet decodable")
              .orElse("unknown " + what + " era index " + era));
    }
  }

  /** Read a CBOR list (definite or indefinite) applying {@code item} per element. */
  private static <T> List<T> readList(CborReader r, Function<CborReader, T> item) {
    List<T> out = new ArrayList<>();
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        out.add(item.apply(r));
      }
    } else {
      for (long i = 0; i < n; i++) {
        out.add(item.apply(r));
      }
    }
    return out;
  }
}
