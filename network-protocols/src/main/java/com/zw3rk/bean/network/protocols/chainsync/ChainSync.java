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
package com.zw3rk.bean.network.protocols.chainsync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * Codec for the ChainSync mini-protocol (id 2). Verified against chain-sync.cddl and the consensus
 * header wrapper:
 *
 * <pre>
 *   msgRequestNext       = [0]
 *   msgFindIntersect     = [4, [ *point ]]
 *   msgAwaitReply        = [1]
 *   msgRollForward       = [2, #6.24(bytes .cbor header), tip]
 *   msgRollBackward      = [3, point, tip]
 *   msgIntersectFound    = [5, point, tip]
 *   msgIntersectNotFound = [6, tip]
 *   point = [] / [slotNo, hash];  tip = [point, blockNo]
 * </pre>
 */
public final class ChainSync {

  private ChainSync() {}

  // ChainSync message tags — the leading uint of each message array (see the class Javadoc's msg
  // numbering). Named here so the encoders and the decode switch share one definition.
  private static final int MSG_REQUEST_NEXT = 0;
  private static final int MSG_AWAIT_REPLY = 1;
  private static final int MSG_ROLL_FORWARD = 2;
  private static final int MSG_ROLL_BACKWARD = 3;
  private static final int MSG_FIND_INTERSECT = 4;
  private static final int MSG_INTERSECT_FOUND = 5;
  private static final int MSG_INTERSECT_NOT_FOUND = 6;
  private static final int MSG_CLIENT_DONE = 7;

  /**
   * Generous DoS bound on a followed RollForward header (CONS-9). The ChainSync ingress cap (462
   * kB) already bounds the whole message, but a real Conway header is ~1 kB (the node's {@code
   * maxBlockHeaderSize} is ~1100), so an explicit cap rejects an absurdly-oversized header before
   * it is materialised/decoded/hashed — a framing/DoS guard, well above any header the network
   * produces (never a false reject), not a consensus-validity rule. The bound must also admit
   * post-quantum headers: a LaV proof plus a Sum6KES signature put a PQ header at ~25 kB on the
   * wire (the PQ devnet genesis declares {@code maxBlockHeaderSize} 32768), so 16 kB false-rejected
   * every PQ block a Dingo producer forged. 64 kB stays far below the ingress cap. An
   * IOG-profile header (3,924-byte KES signature, optional 1,312+2,420-byte cold-key
   * introduction, and a PaddedVRF proof of up to 80 + 6,000 bytes) is ~14 kB worst-case, so
   * the same bound admits it with the required headroom (>= 20,000 B) unchanged.
   */
  static final int MAX_HEADER_BYTES = 64 * 1024;

  /**
   * Cap on the points in a {@code FindIntersect} request (N2N-PTS-1). bean is the server here; a
   * legitimate client sends a sparse checkpoint list (recent tip + exponentially-spaced points,
   * ~O(log chain) — a few dozen), so 1000 is generous and never rejects a real client, while
   * bounding an adversarial points flood (otherwise bounded only by the 462 kB ingress cap, ~462k
   * points).
   */
  private static final int MAX_INTERSECT_POINTS = 1000;

  // ----- encode (initiator messages) -----

  public static byte[] requestNext() {
    return new CborWriter().writeArrayHeader(1).writeUInt(MSG_REQUEST_NEXT).toByteArray();
  }

  public static byte[] findIntersect(List<Point> points) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(MSG_FIND_INTERSECT);
    // CN109: the reference's encodeList is indefinite (9f .. ff) when non-empty, 0x80 when empty.
    if (points.isEmpty()) {
      w.writeArrayHeader(0);
    } else {
      w.beginIndefiniteArray();
      for (Point p : points) {
        writePoint(w, p);
      }
      w.writeBreak();
    }
    return w.toByteArray();
  }

  public static byte[] done() {
    return new CborWriter().writeArrayHeader(1).writeUInt(MSG_CLIENT_DONE).toByteArray();
  }

  public static void writePoint(CborWriter w, Point p) {
    if (p.isOrigin()) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(2).writeUInt(p.slotNo()).writeBytes(p.hash());
    }
  }

  // ----- encode (responder messages) -----

  public static byte[] awaitReply() {
    return new CborWriter().writeArrayHeader(1).writeUInt(MSG_AWAIT_REPLY).toByteArray();
  }

  /** {@code header} is the verbatim era-tagged CBOR item, spliced in unchanged. */
  public static byte[] rollForward(byte[] header, Tip tip) {
    // Single allocation: the two-byte fixed prefix, the verbatim header item, then the tip —
    // byte-identical to the writer path (canonical shortest-form heads throughout).
    Point point = tip.point();
    byte[] hash = point.isOrigin() ? null : point.hash();
    int pointLen =
        point.isOrigin() ? 1 : 1 + uintSize(point.slotNo()) + uintSize(hash.length) + hash.length;
    byte[] out = new byte[2 + header.length + 1 + pointLen + uintSize(tip.blockNo())];
    out[0] = (byte) 0x83; // array(3)
    out[1] = (byte) MSG_ROLL_FORWARD;
    int pos = 2;
    System.arraycopy(header, 0, out, pos, header.length);
    pos += header.length;
    out[pos++] = (byte) 0x82; // array(2): the tip
    if (point.isOrigin()) {
      out[pos++] = (byte) 0x80; // array(0)
    } else {
      out[pos++] = (byte) 0x82; // array(2)
      pos = putHead(out, pos, point.slotNo());
      pos = putBytesHead(out, pos, hash.length);
      System.arraycopy(hash, 0, out, pos, hash.length);
      pos += hash.length;
    }
    pos = putHead(out, pos, tip.blockNo());
    return out;
  }

  /** Canonical head size for the unsigned integer {@code v} (major type 0). */
  private static int uintSize(long v) {
    if (Long.compareUnsigned(v, 24L) < 0) {
      return 1;
    } else if (Long.compareUnsigned(v, 0xFFL) <= 0) {
      return 2;
    } else if (Long.compareUnsigned(v, 0xFFFFL) <= 0) {
      return 3;
    } else if (Long.compareUnsigned(v, 0xFFFFFFFFL) <= 0) {
      return 5;
    }
    return 9;
  }

  /**
   * Write the canonical head for the unsigned integer {@code v} (major type 0) at {@code pos};
   * returns the position after it.
   */
  private static int putHead(byte[] out, int pos, long v) {
    if (Long.compareUnsigned(v, 24L) < 0) {
      out[pos] = (byte) v;
      return pos + 1;
    } else if (Long.compareUnsigned(v, 0xFFL) <= 0) {
      out[pos] = (byte) 0x18;
      out[pos + 1] = (byte) v;
      return pos + 2;
    } else if (Long.compareUnsigned(v, 0xFFFFL) <= 0) {
      out[pos] = (byte) 0x19;
      out[pos + 1] = (byte) (v >> 8);
      out[pos + 2] = (byte) v;
      return pos + 3;
    } else if (Long.compareUnsigned(v, 0xFFFFFFFFL) <= 0) {
      out[pos] = (byte) 0x1A;
      out[pos + 1] = (byte) (v >> 24);
      out[pos + 2] = (byte) (v >> 16);
      out[pos + 3] = (byte) (v >> 8);
      out[pos + 4] = (byte) v;
      return pos + 5;
    }
    out[pos] = (byte) 0x1B;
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

  /**
   * Write the canonical byte-string head for {@code n} payload bytes (major type 2) at {@code pos};
   * returns the position after it.
   */
  private static int putBytesHead(byte[] out, int pos, int n) {
    // A byte-string head is the argument head with major 2 instead of major 0.
    int after = putHead(out, pos, Integer.toUnsignedLong(n));
    out[pos] = (byte) ((out[pos] & 0x1F) | 0x40);
    return after;
  }

  public static byte[] rollBackward(Point point, Tip tip) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(MSG_ROLL_BACKWARD);
    writePoint(w, point);
    writeTip(w, tip);
    return w.toByteArray();
  }

  public static byte[] intersectFound(Point point, Tip tip) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(MSG_INTERSECT_FOUND);
    writePoint(w, point);
    writeTip(w, tip);
    return w.toByteArray();
  }

  public static byte[] intersectNotFound(Tip tip) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(MSG_INTERSECT_NOT_FOUND);
    writeTip(w, tip);
    return w.toByteArray();
  }

  static void writeTip(CborWriter w, Tip tip) {
    w.writeArrayHeader(2);
    writePoint(w, tip.point());
    w.writeUInt(tip.blockNo());
  }

  // ----- decode (initiator requests, when we are the server) -----

  public static ChainSyncRequest decodeRequest(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    // NET5-1: validate the 64-bit tag before narrowing: a tag >= 2^32 whose low 32 bits alias a
    // valid message must not truncate into dispatch.
    if (tag < 0 || tag > Integer.MAX_VALUE) {
      throw new ProtocolException("unexpected ChainSync request tag " + Long.toUnsignedString(tag));
    }
    return switch ((int) tag) {
      case MSG_REQUEST_NEXT -> {
        if (arity != 1) throw new ProtocolException("RequestNext: expected arity 1, got " + arity);
        yield new ChainSyncRequest.RequestNext();
      }
      case MSG_FIND_INTERSECT -> {
        if (arity != 2)
          throw new ProtocolException("FindIntersect: expected arity 2, got " + arity);
        // The points are a list of Point; a real node encodes it as an indefinite-length array
        // (0x9f … 0xff), so handle both that and the definite form.
        List<Point> points = new ArrayList<>();
        long n = r.readArrayHeader();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            if (points.size() >= MAX_INTERSECT_POINTS) {
              throw new ProtocolException(
                  "FindIntersect: more than " + MAX_INTERSECT_POINTS + " points");
            }
            points.add(readPoint(r));
          }
        } else {
          if (n > MAX_INTERSECT_POINTS) {
            throw new ProtocolException(
                "FindIntersect: " + n + " points exceeds cap " + MAX_INTERSECT_POINTS);
          }
          for (long i = 0; i < n; i++) {
            points.add(readPoint(r));
          }
        }
        yield new ChainSyncRequest.FindIntersect(points);
      }
      case MSG_CLIENT_DONE -> {
        if (arity != 1) throw new ProtocolException("ClientDone: expected arity 1, got " + arity);
        yield new ChainSyncRequest.ClientDone();
      }
      default -> throw new ProtocolException("unexpected ChainSync request tag " + tag);
    };
  }

  // ----- decode (server messages) -----

  public static ChainSyncMessage decode(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    // NET5-1: validate the 64-bit tag before narrowing (see decodeRequest).
    if (tag < 0 || tag > Integer.MAX_VALUE) {
      throw new ProtocolException("unexpected ChainSync message tag " + Long.toUnsignedString(tag));
    }
    return switch ((int) tag) {
      case MSG_AWAIT_REPLY -> {
        if (arity != 1) throw new ProtocolException("AwaitReply: expected arity 1, got " + arity);
        yield new ChainSyncMessage.AwaitReply();
      }
      case MSG_ROLL_FORWARD -> {
        if (arity != 3) throw new ProtocolException("RollForward: expected arity 3, got " + arity);
        // Capture the header item verbatim (it may be a bare [eraIdx, header]
        // array or a tag-24-wrapped form); BlockHeader.decode peels it. L-09: check the raw slice's
        // SIZE before materializing the array, so an oversized header is rejected without first
        // copying it to the heap.
        java.lang.foreign.MemorySegment headerSlice = r.readRawItem();
        if (headerSlice.byteSize() > MAX_HEADER_BYTES) {
          throw new ProtocolException(
              "RollForward header "
                  + headerSlice.byteSize()
                  + " bytes exceeds cap "
                  + MAX_HEADER_BYTES);
        }
        byte[] header = headerSlice.toArray(ValueLayout.JAVA_BYTE);
        yield new ChainSyncMessage.RollForward(header, readTip(r));
      }
      case MSG_ROLL_BACKWARD -> {
        if (arity != 3) throw new ProtocolException("RollBackward: expected arity 3, got " + arity);
        yield new ChainSyncMessage.RollBackward(readPoint(r), readTip(r));
      }
      case MSG_INTERSECT_FOUND -> {
        if (arity != 3)
          throw new ProtocolException("IntersectFound: expected arity 3, got " + arity);
        yield new ChainSyncMessage.IntersectFound(readPoint(r), readTip(r));
      }
      case MSG_INTERSECT_NOT_FOUND -> {
        if (arity != 2)
          throw new ProtocolException("IntersectNotFound: expected arity 2, got " + arity);
        yield new ChainSyncMessage.IntersectNotFound(readTip(r));
      }
      case MSG_CLIENT_DONE -> {
        if (arity != 1) throw new ProtocolException("Done: expected arity 1, got " + arity);
        yield new ChainSyncMessage.Done();
      }
      default -> throw new ProtocolException("unexpected ChainSync message tag " + tag);
    };
  }

  public static Point readPoint(CborReader r) {
    long n = r.readArrayHeader();
    if (n == 0) {
      return Point.ORIGIN; // origin
    }
    // A point is [] (origin) or [slot, hash]; any other arity is a malformed frame, not a point
    // we should read a prefix of (which would desync the stream).
    if (n != 2) {
      throw new ProtocolException("invalid point: expected an array of 0 or 2 elements, got " + n);
    }
    long slot = r.readUInt();
    if (slot < 0) {
      // readUInt returns a Java long: a wire slot >= 2^63 reads back negative. No chain has such
      // a slot; refuse it as a typed protocol fault instead of letting Point's constructor throw
      // an untyped IllegalArgumentException (ZD148).
      throw new ProtocolException("ChainSync point slot out of range (>= 2^63)");
    }
    byte[] hash = CborSegments.bytes(r.readByteString());
    // A header hash is 32 bytes; anything longer is malformed and — at up to the frame cap —
    // a parked allocation. Shorter hashes are still accepted: several loopback suites drive
    // the responder with short fake points, and exact-32 would turn those into responder-side
    // tears that leave the client hanging instead of answered.
    if (hash.length > 32) {
      throw new ProtocolException(
          "ChainSync point hash must be at most 32 bytes, got " + hash.length);
    }
    return Point.at(slot, hash);
  }

  static Tip readTip(CborReader r) {
    long n = r.readArrayHeader(); // [point, blockNo]
    if (n != 2) {
      throw new ProtocolException("invalid tip: expected [point, blockNo] (arity 2), got " + n);
    }
    Point point = readPoint(r);
    long blockNo = r.readUInt();
    if (blockNo < 0) {
      // AD102/AD183: a wire u64 >= 2^63 reads back negative; a negative tip block number would
      // silently decode as "behind". Refuse it as a typed fault, like the point slot (ZD148).
      throw new ProtocolException("ChainSync tip blockNo out of range (>= 2^63)");
    }
    return new Tip(point, blockNo);
  }
}
