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
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.era.DijkstraIntake;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.era.GenTxWire;
import java.util.ArrayList;
import java.util.HexFormat;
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
 *
 * <p>issue#1: decode accepts the txid and tx arm of <b>every</b> era (Byron 0 … Dijkstra 7), as
 * upstream's hard-fork codecs do on every N2N version ({@link GenTxWire}); a decoded item keeps its
 * arm code ({@link TxSubmission2Message.TxIdAndSize#era}, {@link
 * TxSubmission2Message.ReplyTxs#eras}) so the mempool can match a historical-era tx to the tip era.
 * Only an index past Dijkstra, or a malformed item, is a protocol error.
 *
 * <p><b>Deliberate bean policy (Q2, owner 2026-11-18).</b> Such an error ends only this
 * mini-protocol's responder (the bearer, ChainSync and BlockFetch stay up; the violation is counted
 * against the peer). Upstream is stricter: a codec failure is a {@code DecoderFailure}
 * (ouroboros-network 1.2.0.0 {@code Driver/Limits.hs:139}) that fails the whole mux (network-mux
 * 0.11.0.0 {@code Network/Mux.hs:458-463}) and shuts the peer down ({@code
 * RethrowPolicy.hs:95-103}, an unhandled exception is {@code ShutdownPeer}; ouroboros-consensus
 * {@code 0ce94ef21}'s {@code consensusRethrowPolicy} adds no handler that softens it).
 */
public final class TxSubmission2 {

  private TxSubmission2() {}

  /**
   * The CardanoBlock HardFork era index for Conway in the GenTx/GenTxId NS (header-side, not 7).
   */
  public static final int CONWAY_ERA = Era.CONWAY.telescopeIndex();

  /** The HardFork era index for Dijkstra (Leios) — the tx era once a chain has crossed the fork. */
  public static final int DIJKSTRA_ERA = Era.DIJKSTRA.telescopeIndex();

  // A decoder can also be called directly, outside MuxChannel. Keep its semantic list bounds tied
  // to the same 721 KiB protocol ceiling. Seven bytes cover the outer two-element message and the
  // largest list head. A 32-byte txid arm is 36 bytes; its [txid,size] pair is at least 38 bytes;
  // the smallest tx arm is five bytes ([era, tag-24(empty bstr)]).
  private static final int MAX_LIST_PAYLOAD_BYTES = MuxChannel.TX_SUBMISSION2_MAX_MESSAGE_BYTES - 7;
  static final int MAX_TX_ID_LIST_ITEMS = MAX_LIST_PAYLOAD_BYTES / 36;
  private static final int MAX_REPLY_TX_ID_LIST_ITEMS = MAX_LIST_PAYLOAD_BYTES / 38;
  private static final int MAX_TX_LIST_ITEMS = MAX_LIST_PAYLOAD_BYTES / 5;

  // ----- encode -----

  /** Encode with the Conway era arm (the default for backward compatibility / pre-fork chains). */
  public static byte[] encode(TxSubmission2Message message) {
    return encode(message, CONWAY_ERA);
  }

  /**
   * Encode, tagging txids/txs with {@code eraIndex} (the GenTx/GenTxId HardFork era arm). A tx
   * diffused to a peer whose ledger is at era E must carry era E, or that peer routes it to the
   * wrong era's mempool and rejects it as a mismatch — so a node past the Conway→Dijkstra fork
   * diffuses with {@link #DIJKSTRA_ERA}. The era arm matters only for the list-bearing messages
   * (ReplyTxIds/ReplyTxs/RequestTxs); the others ignore it.
   */
  public static byte[] encode(TxSubmission2Message message, int eraIndex) {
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
        // [txId, size]: 2-array head + era arm (head + uint) + bstr32 + size uint.
        CborWriter w =
            new CborWriter(16 + r.txIds().size() * 40)
                .writeArrayHeader(2)
                .writeUInt(1)
                .beginIndefiniteArray();
        for (TxSubmission2Message.TxIdAndSize e : r.txIds()) {
          w.writeArrayHeader(2); // [txId, size]
          writeTxId(w, e.txId(), e.era() >= 0 ? e.era() : eraIndex);
          w.writeUInt(e.size());
        }
        yield w.writeBreak().toByteArray();
      }
      case TxSubmission2Message.RequestTxs r -> {
        // [era, bstr32]: 2-array head + uint + 2-byte head + 32 bytes.
        CborWriter w =
            new CborWriter(8 + r.txIds().size() * 36)
                .writeArrayHeader(2)
                .writeUInt(2)
                .beginIndefiniteArray();
        for (int i = 0; i < r.txIds().size(); i++) {
          int itemEra = r.eraOf(i);
          writeTxId(w, r.txIds().get(i), itemEra >= 0 ? itemEra : eraIndex);
        }
        yield w.writeBreak().toByteArray();
      }
      case TxSubmission2Message.ReplyTxs r -> {
        if (r.eras().isEmpty()) {
          yield encodeReplyTxs(r.txs(), eraIndex);
        }
        CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(3).beginIndefiniteArray();
        for (int i = 0; i < r.txs().size(); i++) {
          int itemEra = r.eraOf(i);
          w.writeArrayHeader(2).writeUInt(itemEra >= 0 ? itemEra : eraIndex);
          w.writeTag(24).writeBytes(r.txs().get(i));
        }
        yield w.writeBreak().toByteArray();
      }
    };
  }

  /**
   * A txid on the wire: {@code [eraIndex, bstr32]}, or Byron's nested {@code [0, [kind, bstr32]]}
   * for a Byron arm code (issue#1, {@link GenTxWire#writeGenTxId}).
   */
  private static void writeTxId(CborWriter w, byte[] txId, int arm) {
    GenTxWire.writeGenTxId(w, arm, txId);
  }

  /**
   * {@code ReplyTxs} in a single allocation: the outer {@code [3, [_ ...]]} framing is four fixed
   * bytes, the era arm is identical for every tx so its bytes are encoded once, and each tx
   * contributes exactly {@link #txWireSize} (tag 24 + byte-string head + tx). Byte-identical to the
   * {@code [2, era, #6.24(bstr tx)]} per-tx writer encoding this replaces.
   */
  private static byte[] encodeReplyTxs(List<byte[]> txs, int eraIndex) {
    byte[] eraArm = new CborWriter(8).writeArrayHeader(2).writeUInt(eraIndex).toByteArray();
    int total = 4; // 0x82 0x03 0x9F ... 0xFF
    for (byte[] tx : txs) {
      total += eraArm.length + (int) txWireSize(tx.length);
    }
    byte[] out = new byte[total];
    out[0] = (byte) 0x82;
    out[1] = (byte) 0x03;
    out[2] = (byte) 0x9F;
    int pos = 3;
    for (byte[] tx : txs) {
      System.arraycopy(eraArm, 0, out, pos, eraArm.length);
      pos += eraArm.length;
      out[pos++] = (byte) 0xD8; // tag(24)
      out[pos++] = (byte) 0x18;
      pos = putBytesHead(out, pos, tx.length);
      System.arraycopy(tx, 0, out, pos, tx.length);
      pos += tx.length;
    }
    out[pos] = (byte) 0xFF;
    return out;
  }

  /**
   * Write the canonical byte-string head for {@code n} payload bytes (major type 2) at {@code pos};
   * returns the position after it.
   */
  private static int putBytesHead(byte[] out, int pos, int n) {
    long v = Integer.toUnsignedLong(n);
    if (Long.compareUnsigned(v, 24L) < 0) {
      out[pos] = (byte) (0x40 | v);
      return pos + 1;
    } else if (Long.compareUnsigned(v, 0xFFL) <= 0) {
      out[pos] = (byte) 0x58;
      out[pos + 1] = (byte) v;
      return pos + 2;
    } else if (Long.compareUnsigned(v, 0xFFFFL) <= 0) {
      out[pos] = (byte) 0x59;
      out[pos + 1] = (byte) (v >> 8);
      out[pos + 2] = (byte) v;
      return pos + 3;
    } else if (Long.compareUnsigned(v, 0xFFFFFFFFL) <= 0) {
      out[pos] = (byte) 0x5A;
      out[pos + 1] = (byte) (v >> 24);
      out[pos + 2] = (byte) (v >> 16);
      out[pos + 3] = (byte) (v >> 8);
      out[pos + 4] = (byte) v;
      return pos + 5;
    }
    out[pos] = (byte) 0x5B;
    out[pos + 1] = (byte) (v >> 56);
    out[pos + 2] = (byte) (v >> 48);
    out[pos + 3] = (byte) (v >> 40);
    out[pos + 4] = (byte) (v >> 32);
    out[pos + 5] = (byte) (v >> 24);
    out[pos + 6] = (byte) (v >> 16);
    out[pos + 7] = (byte) (v >> 8);
    out[pos + 8] = (byte) v;
    return pos + 9;
  }

  // ----- wire size -----

  /**
   * The per-era wire size of a transaction: the inner standalone-tx CBOR length plus the
   * CBOR-in-CBOR (tag&nbsp;24) wrapper overhead, the bytes the tx occupies inside a {@code
   * ReplyTxs} item as {@code #6.24(bstr .cbor tx)}. This is consensus's Shelley-based {@code
   * txWireSize = wrapCBORinCBOROverhead (tx ^. wireSizeTxF)} (ouroboros-consensus {@code 2416493b},
   * {@code Shelley/Ledger/Mempool.hs:550-563, 966, 987}).
   *
   * <p>It is <em>not</em> what a provider advertises. The peer measures the {@code GenTx} of the
   * HardFork block, whose {@code txWireSize} adds the era arm {@code [eraIndex, …]} (2 bytes;
   * {@code HardFork/Combinator/Mempool.hs:342-354}), and cardano-node advertises that same quantity
   * ({@code NodeKernel.hs:1117-1123}). Use {@link #advertisedTxSize} for {@code ReplyTxIds}.
   * Advertising this value instead is 2 bytes low, inside the 32-byte tolerance of a V2 peer
   * ({@code const_MAX_TX_SIZE_DISCREPANCY}, ouroboros-network {@code 2f1c154f} {@code
   * Inbound/V2/Types.hs:128-129}) but not byte-exact.
   */
  public static long txWireSize(long innerLen) {
    return TxSubmission2WireSizes.txWireSize(innerLen);
  }

  /**
   * The size a provider advertises for a transaction in {@code ReplyTxIds}: {@link #txWireSize}
   * plus the 2-byte HardFork era arm, byte-exact with what cardano-node advertises and what a peer
   * re-derives from the delivered body (see {@link #txWireSize}).
   */
  public static long advertisedTxSize(long innerLen) {
    return TxSubmission2WireSizes.hfcTxWireSize(innerLen);
  }

  /**
   * Bytes added by wrapping a tx of {@code innerLen} bytes as tag-24 CBOR-in-CBOR {@code #6.24(bstr
   * .cbor tx)}: the tag {@code 0xd818} (always 2 bytes) plus the byte-string length header, which
   * is canonical-CBOR shortest-form — 1/2/3/5 bytes for {@code innerLen} ≤ 23 / ≤ 0xff / ≤ 0xffff /
   * else. Byte-for-byte with cardano-ledger's {@code wrapCBORinCBOROverhead}; a transaction never
   * approaches the 4&nbsp;GiB the next (9-byte) form would need, so the ledger stops at 5 and so do
   * we.
   */
  public static long wrapCBORinCBOROverhead(long innerLen) {
    return TxSubmission2WireSizes.cborInCborOverhead(innerLen);
  }

  // ----- decode -----

  public static TxSubmission2Message decode(CborReader r) {
    long arity = r.readArrayHeader();
    // NET29-2: the 64-bit tag must be range-checked UNSIGNED before narrowing: (int) aliases
    // 2^32 + k to k (a forged Init/Done/...), and a negative-as-signed tag dodges every case.
    long tagRaw = r.readUInt();
    if (Long.compareUnsigned(tagRaw, 6L) > 0) {
      throw new ProtocolException(
          "Unknown TxSubmission2 message tag: " + Long.toUnsignedString(tagRaw));
    }
    int tag = (int) tagRaw;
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
                MAX_REPLY_TX_ID_LIST_ITEMS,
                rr -> {
                  long innerArity = rr.readArrayHeader(); // [txId, size]
                  if (innerArity != 2) {
                    throw new ProtocolException(
                        "ReplyTxIds entry: expected arity 2, got " + innerArity);
                  }
                  int[] eraOut = new int[1];
                  byte[] txId = readTxId(rr, eraOut);
                  return new TxSubmission2Message.TxIdAndSize(txId, readWord32(rr), eraOut[0]);
                }));
      }
      case 2 -> {
        if (arity != 2) throw new ProtocolException("RequestTxs: expected arity 2, got " + arity);
        List<Integer> eras = new ArrayList<>();
        List<byte[]> txIds =
            readList(
                r,
                MAX_TX_ID_LIST_ITEMS,
                rr -> {
                  int[] eraOut = new int[1];
                  byte[] txId = readTxId(rr, eraOut);
                  eras.add(eraOut[0]);
                  return txId;
                });
        yield new TxSubmission2Message.RequestTxs(txIds, List.copyOf(eras));
      }
      case 3 -> {
        if (arity != 2) throw new ProtocolException("ReplyTxs: expected arity 2, got " + arity);
        // WS75: keep each tx's era arm — the node decodes a tx with the decoder of the era its arm
        // names, and the two eras frame a transaction's RecD records differently.
        List<Integer> eras = new ArrayList<>();
        List<byte[]> txs =
            readList(
                r,
                MAX_TX_LIST_ITEMS,
                rr -> {
                  long innerArity = rr.readArrayHeader();
                  if (innerArity != 2) {
                    throw new ProtocolException(
                        "ReplyTxs entry: expected arity 2, got " + innerArity);
                  }
                  // issue#1: every era's arm (GenTxWire): a Shelley-family tag-24 tx, or Byron's
                  // MempoolPayload verbatim.
                  GenTxWire.SourceTx tx =
                      GenTxWire.readPayload(rr, GenTxWire.readEraIndex(rr, "tx"));
                  eras.add(tx.arm());
                  admitTxEra(tx.era(), tx.payload());
                  return tx.payload();
                });
        yield new TxSubmission2Message.ReplyTxs(txs, List.copyOf(eras));
      }
      default -> throw new ProtocolException("unexpected TxSubmission2 message tag " + tag);
    };
  }

  /**
   * Read the 32-byte txid and its arm code out of a {@code GenTxId} of any era (issue#1, {@link
   * GenTxWire#readGenTxId}): {@code [eraIndex, bstr32]}, or Byron's {@code [0, [kind, bstr32]]}.
   */
  private static byte[] readTxId(CborReader r, int[] eraOut) {
    byte[] txId = GenTxWire.readGenTxId(r, eraOut);
    admitTxIdEra(GenTxWire.eraOf(eraOut[0]), txId);
    return txId;
  }

  /**
   * LF2 (gate G2): the Dijkstra arm is decoded by its tag, then refused by name in a process that
   * does not run the Dijkstra era ({@code --leios} off). The responder ends on it as on any other
   * refusal of the peer's data.
   *
   * <p><b>Deliberate bean policy, not upstream parity (Q1, owner 2026-11-18).</b> Upstream enables
   * the Dijkstra arm on every N2N version and would decode such a tx and try to match it down to
   * Conway ({@code matchTx}, {@code HardFork/Combinator/InjectTxs.hs:215-247}). bean keeps the
   * owner's ruling that Leios and the Dijkstra era are opt-in by {@code --leios} in the same build.
   */
  private static void admitTxEra(long era, byte[] tx) {
    if (era == DIJKSTRA_ERA) {
      DijkstraIntake.admit(
          DijkstraIntake.Intake.PEER_TX, Era.DIJKSTRA, () -> DijkstraIntake.txOf(tx));
    }
  }

  private static void admitTxIdEra(long era, byte[] txId) {
    if (era == DIJKSTRA_ERA) {
      DijkstraIntake.admit(
          DijkstraIntake.Intake.PEER_TX,
          Era.DIJKSTRA,
          () -> "txid " + HexFormat.of().formatHex(txId));
    }
  }

  /** Read a {@code Word16} field, rejecting an over-range value instead of truncating it. */
  private static int readWord16(CborReader r) {
    long v = r.readUInt();
    // NET29-2: compare UNSIGNED: v >= 2^63 is negative as a signed long and would bypass a
    // signed `v > 0xFFFF`, narrowing into an int the peer never sent.
    if (Long.compareUnsigned(v, 0xFFFFL) > 0) {
      throw new ProtocolException(
          "TxSubmission2 Word16 field out of range: " + Long.toUnsignedString(v));
    }
    return (int) v;
  }

  /**
   * HC81: an advertised {@code SizeInBytes} is a {@code Word32} on the wire ({@code
   * CBOR.decodeWord32}, ouroboros-network 1.2.0.0 {@code
   * protocols/lib/Ouroboros/Network/Protocol/TxSubmission2/Codec.hs:413}; {@code newtype SizeInBytes
   * = SizeInBytes Word32}, {@code api/lib/Ouroboros/Network/SizeInBytes.hs:17}). A wider value is a
   * decode failure upstream; read unbounded, two ~2^62 sizes wrapped the V2 in-flight byte sum and
   * disabled the per-peer byte budget.
   */
  private static long readWord32(CborReader r) {
    long v = r.readUInt();
    if (Long.compareUnsigned(v, 0xFFFF_FFFFL) > 0) {
      throw new ProtocolException(
          "TxSubmission2 SizeInBytes (Word32) out of range: " + Long.toUnsignedString(v));
    }
    return v;
  }

  /**
   * CN113 gate: reject a definite-length ReplyTxIds/RequestTxs/ReplyTxs list as the reference does
   * ({@code CBOR.decodeListLenIndef}, tx-submission2.cddl). Default-off (COUNT_FIRST: no history
   * scan of third-party peers yet); read per call so a test can flip it.
   */
  static final String INDEFINITE_ONLY_ENFORCE_PROPERTY =
      "cardano.bean.txsubmission2.indefinite-lists.enforce";

  private static final java.util.concurrent.atomic.LongAdder DEFINITE_LIST_DISAGREEMENTS =
      new java.util.concurrent.atomic.LongAdder();

  /** CN113: how many definite-length lists were decoded (rejected only when the gate is on). */
  public static long definiteListDisagreements() {
    return DEFINITE_LIST_DISAGREEMENTS.sum();
  }

  /** Read a CBOR list (indefinite; definite only while the CN113 gate is off). */
  private static <T> List<T> readList(CborReader r, int maxItems, Function<CborReader, T> item) {
    long n = r.readArrayHeader();
    if (n >= 0) {
      DEFINITE_LIST_DISAGREEMENTS.increment();
      if (Boolean.getBoolean(INDEFINITE_ONLY_ENFORCE_PROPERTY)) {
        throw new ProtocolException("TxSubmission2 list must be indefinite-length");
      }
    }
    if (n > maxItems) {
      throw new ProtocolException(
          "TxSubmission2 list item limit exceeded: " + n + " > " + maxItems);
    }
    List<T> out = new ArrayList<>(n < 0 ? Math.min(maxItems, 16) : (int) n);
    if (n < 0) {
      while (!r.tryReadBreak()) {
        if (out.size() >= maxItems) {
          throw new ProtocolException(
              "TxSubmission2 list item limit exceeded: more than " + maxItems);
        }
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
