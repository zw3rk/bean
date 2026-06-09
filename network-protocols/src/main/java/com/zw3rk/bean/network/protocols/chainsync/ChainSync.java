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

  // ----- encode (initiator messages) -----

  public static byte[] requestNext() {
    return new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray();
  }

  public static byte[] findIntersect(List<Point> points) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(4).writeArrayHeader(points.size());
    for (Point p : points) {
      writePoint(w, p);
    }
    return w.toByteArray();
  }

  public static byte[] done() {
    return new CborWriter().writeArrayHeader(1).writeUInt(7).toByteArray();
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
    return new CborWriter().writeArrayHeader(1).writeUInt(1).toByteArray();
  }

  /** {@code header} is the verbatim era-tagged CBOR item, spliced in unchanged. */
  public static byte[] rollForward(byte[] header, Tip tip) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(2).writeEncoded(header);
    writeTip(w, tip);
    return w.toByteArray();
  }

  public static byte[] rollBackward(Point point, Tip tip) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(3);
    writePoint(w, point);
    writeTip(w, tip);
    return w.toByteArray();
  }

  public static byte[] intersectFound(Point point, Tip tip) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(5);
    writePoint(w, point);
    writeTip(w, tip);
    return w.toByteArray();
  }

  public static byte[] intersectNotFound(Tip tip) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(6);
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
    return switch ((int) tag) {
      case 0 -> {
        if (arity != 1) throw new ProtocolException(
            "RequestNext: expected arity 1, got " + arity);
        yield new ChainSyncRequest.RequestNext();
      }
      case 4 -> {
        if (arity != 2) throw new ProtocolException(
            "FindIntersect: expected arity 2, got " + arity);
        // The points are a list of Point; a real node encodes it as an indefinite-length array
        // (0x9f … 0xff), so handle both that and the definite form.
        List<Point> points = new ArrayList<>();
        long n = r.readArrayHeader();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            points.add(readPoint(r));
          }
        } else {
          for (long i = 0; i < n; i++) {
            points.add(readPoint(r));
          }
        }
        yield new ChainSyncRequest.FindIntersect(points);
      }
      case 7 -> {
        if (arity != 1) throw new ProtocolException(
            "ClientDone: expected arity 1, got " + arity);
        yield new ChainSyncRequest.ClientDone();
      }
      default -> throw new ProtocolException("unexpected ChainSync request tag " + tag);
    };
  }

  // ----- decode (server messages) -----

  public static ChainSyncMessage decode(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 1 -> {
        if (arity != 1) throw new ProtocolException(
            "AwaitReply: expected arity 1, got " + arity);
        yield new ChainSyncMessage.AwaitReply();
      }
      case 2 -> {
        if (arity != 3) throw new ProtocolException(
            "RollForward: expected arity 3, got " + arity);
        // Capture the header item verbatim (it may be a bare [eraIdx, header]
        // array or a tag-24-wrapped form); BlockHeader.decode peels it.
        byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
        yield new ChainSyncMessage.RollForward(header, readTip(r));
      }
      case 3 -> {
        if (arity != 3) throw new ProtocolException(
            "RollBackward: expected arity 3, got " + arity);
        yield new ChainSyncMessage.RollBackward(readPoint(r), readTip(r));
      }
      case 5 -> {
        if (arity != 3) throw new ProtocolException(
            "IntersectFound: expected arity 3, got " + arity);
        yield new ChainSyncMessage.IntersectFound(readPoint(r), readTip(r));
      }
      case 6 -> {
        if (arity != 2) throw new ProtocolException(
            "IntersectNotFound: expected arity 2, got " + arity);
        yield new ChainSyncMessage.IntersectNotFound(readTip(r));
      }
      case 7 -> {
        if (arity != 1) throw new ProtocolException(
            "Done: expected arity 1, got " + arity);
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
    byte[] hash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return Point.at(slot, hash);
  }

  static Tip readTip(CborReader r) {
    long n = r.readArrayHeader(); // [point, blockNo]
    if (n != 2) {
      throw new ProtocolException("invalid tip: expected [point, blockNo] (arity 2), got " + n);
    }
    Point point = readPoint(r);
    long blockNo = r.readUInt();
    return new Tip(point, blockNo);
  }
}
