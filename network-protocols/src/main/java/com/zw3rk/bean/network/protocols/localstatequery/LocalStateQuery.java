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
package com.zw3rk.bean.network.protocols.localstatequery;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/** Wire codec for {@link LocalStateQueryMessage} (local-state-query.cddl). */
public final class LocalStateQuery {

  private LocalStateQuery() {}

  /** {@code [0, point]} — acquire a specific point (the point appended verbatim). */
  public static byte[] acquire(byte[] pointCbor) {
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeEncoded(pointCbor).toByteArray();
  }

  /** {@code [8]} — acquire the (volatile) chain tip. */
  public static byte[] acquireVolatileTip() {
    return new CborWriter().writeArrayHeader(1).writeUInt(8).toByteArray();
  }

  /** {@code [1]} — acquired. */
  public static byte[] acquired() {
    return new CborWriter().writeArrayHeader(1).writeUInt(1).toByteArray();
  }

  /** {@code [2, failure]} — acquire failed ({@code 0} too old / {@code 1} not on chain). */
  public static byte[] failure(int code) {
    return new CborWriter().writeArrayHeader(2).writeUInt(2).writeUInt(code).toByteArray();
  }

  /** {@code [3, query]} — a query (the query appended verbatim as one CBOR item). */
  public static byte[] query(byte[] queryCbor) {
    return new CborWriter().writeArrayHeader(2).writeUInt(3).writeEncoded(queryCbor).toByteArray();
  }

  /** {@code [4, result]} — a result (the result appended verbatim as one CBOR item). */
  public static byte[] result(byte[] resultCbor) {
    // Hand-rolled: [4, resultCbor] is 0x82 0x04 + the verbatim bytes — no writer alloc.
    byte[] out = new byte[2 + resultCbor.length];
    out[0] = (byte) 0x82;
    out[1] = (byte) 0x04;
    System.arraycopy(resultCbor, 0, out, 2, resultCbor.length);
    return out;
  }

  /** {@code [5]} — release. */
  public static byte[] release() {
    return new CborWriter().writeArrayHeader(1).writeUInt(5).toByteArray();
  }

  /** {@code [6, point]} — re-acquire a specific point. */
  public static byte[] reAcquire(byte[] pointCbor) {
    return new CborWriter().writeArrayHeader(2).writeUInt(6).writeEncoded(pointCbor).toByteArray();
  }

  /** {@code [9]} — re-acquire the (volatile) chain tip. */
  public static byte[] reAcquireVolatileTip() {
    return new CborWriter().writeArrayHeader(1).writeUInt(9).toByteArray();
  }

  /** {@code [10]} — acquire the immutable tip (N2C v16+, LocalStateQuery_V2). */
  public static byte[] acquireImmutableTip() {
    return new CborWriter().writeArrayHeader(1).writeUInt(10).toByteArray();
  }

  /** {@code [11]} — re-acquire the immutable tip (N2C v16+, LocalStateQuery_V2). */
  public static byte[] reAcquireImmutableTip() {
    return new CborWriter().writeArrayHeader(1).writeUInt(11).toByteArray();
  }

  /** First N2C version that speaks LocalStateQuery_V2 (the immutable-tip acquire messages). */
  public static final int IMMUTABLE_TIP_MIN_VERSION = 16;

  /**
   * CN177: {@link #acquireImmutableTip()} for a connection that negotiated {@code
   * negotiatedVersion}; the reference encoder errors below LocalStateQuery_V2 (Codec.hs:89).
   */
  public static byte[] acquireImmutableTip(int negotiatedVersion) {
    requireImmutableTipVersion(negotiatedVersion);
    return acquireImmutableTip();
  }

  /** CN177: {@link #reAcquireImmutableTip()} for a connection that negotiated the given version. */
  public static byte[] reAcquireImmutableTip(int negotiatedVersion) {
    requireImmutableTipVersion(negotiatedVersion);
    return reAcquireImmutableTip();
  }

  private static void requireImmutableTipVersion(int negotiatedVersion) {
    if (negotiatedVersion < IMMUTABLE_TIP_MIN_VERSION) {
      throw new IllegalArgumentException(
          "MsgAcquire/MsgReAcquire immutable tip needs N2C v"
              + IMMUTABLE_TIP_MIN_VERSION
              + "+ (LocalStateQuery_V2), negotiated v"
              + negotiatedVersion);
    }
  }

  /** {@code [7]} — done. */
  public static byte[] done() {
    return new CborWriter().writeArrayHeader(1).writeUInt(7).toByteArray();
  }

  /** The size of a Cardano header hash (the first era's, Byron's Blake2b-256). */
  public static final int HEADER_HASH_SIZE = 32;

  /**
   * HC21: read the {@code point} of {@code MsgAcquire}/{@code MsgReAcquire} and reject it unless it
   * is what upstream's {@code decodePoint (decodeRawHash p)} accepts: a definite list of length 0
   * (Origin) or 2 ({@code [slot :: Word64, hash]}) with a definite byte string of exactly {@link
   * #HEADER_HASH_SIZE} bytes (ouroboros-network 34831d6 {@code api/lib/Ouroboros/Network/Block.hs:
   * 417-427}; ouroboros-consensus 0ce94ef21 {@code Block/Abstract.hs:307-314}). A rejected point is
   * a decode failure, which ends the connection as upstream's {@code DecoderFailure} does, never an
   * {@code AcquireFailure}.
   *
   * @return the point's raw CBOR item
   */
  static byte[] point(CborReader r) {
    byte[] raw = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    try {
      CborReader p = new CborReader(MemorySegment.ofArray(raw));
      if (p.peekMajorType() != 4) {
        throw new ProtocolException("decodePoint: not a list");
      }
      long len = p.readArrayHeader();
      if (len == 0) {
        return raw;
      }
      if (len != 2) {
        throw new ProtocolException("decodePoint: invalid tag " + len);
      }
      if (p.peekMajorType() != 0) {
        throw new ProtocolException("decodePoint: slot is not a Word64");
      }
      p.readUInt();
      if (p.peekMajorType() != 2 || p.peekHeadByte() == 0x5f) {
        throw new ProtocolException("decodeRawHash: not a definite byte string");
      }
      long hashLength = p.readByteString().byteSize();
      if (hashLength != HEADER_HASH_SIZE) {
        throw new ProtocolException("decodeRawHash: hash has unexpected size " + hashLength);
      }
      return raw;
    } catch (ProtocolException rejected) {
      throw rejected;
    } catch (RuntimeException malformed) {
      throw new ProtocolException("decodePoint: " + malformed.getMessage());
    }
  }

  /** Decode one message. */
  public static LocalStateQueryMessage decode(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    if (Long.compareUnsigned(tag, 11) > 0) {
      throw new ProtocolException(
          "unknown LocalStateQuery message tag " + Long.toUnsignedString(tag));
    }
    return switch ((int) tag) {
      case 0 -> {
        if (arity != 2) throw new ProtocolException("Acquire expected arity 2, got " + arity);
        yield new LocalStateQueryMessage.Acquire(point(r));
      }
      case 8 -> {
        if (arity != 1)
          throw new ProtocolException("Acquire volatile tip expected arity 1, got " + arity);
        yield new LocalStateQueryMessage.Acquire(null); // [8] = acquire volatile tip
      }
      case 1 -> {
        if (arity != 1) throw new ProtocolException("Acquired expected arity 1, got " + arity);
        yield new LocalStateQueryMessage.Acquired();
      }
      case 2 -> {
        if (arity != 2) throw new ProtocolException("Failure expected arity 2, got " + arity);
        long reason = r.readUInt();
        if (reason != 0 && reason != 1) {
          throw new ProtocolException(
              "invalid LocalStateQuery Failure reason " + Long.toUnsignedString(reason));
        }
        yield new LocalStateQueryMessage.Failure((int) reason);
      }
      case 3 -> {
        if (arity != 2) throw new ProtocolException("Query expected arity 2, got " + arity);
        yield new LocalStateQueryMessage.Query(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
      case 4 -> {
        if (arity != 2) throw new ProtocolException("Result expected arity 2, got " + arity);
        yield new LocalStateQueryMessage.Result(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
      case 5 -> {
        if (arity != 1) throw new ProtocolException("Release expected arity 1, got " + arity);
        yield new LocalStateQueryMessage.Release();
      }
      case 6 -> {
        if (arity != 2) throw new ProtocolException("ReAcquire expected arity 2, got " + arity);
        yield new LocalStateQueryMessage.ReAcquire(point(r));
      }
      case 9 -> {
        if (arity != 1)
          throw new ProtocolException("ReAcquire volatile tip expected arity 1, got " + arity);
        yield new LocalStateQueryMessage.ReAcquire(null); // [9] = re-acquire volatile tip
      }
      case 10 -> {
        if (arity != 1)
          throw new ProtocolException("Acquire immutable tip expected arity 1, got " + arity);
        yield LocalStateQueryMessage.Acquire.ofImmutableTip(); // [10] = acquire immutable tip
      }
      case 11 -> {
        if (arity != 1)
          throw new ProtocolException("ReAcquire immutable tip expected arity 1, got " + arity);
        yield LocalStateQueryMessage.ReAcquire.ofImmutableTip(); // [11] = re-acquire immutable tip
      }
      case 7 -> {
        if (arity != 1) throw new ProtocolException("Done expected arity 1, got " + arity);
        yield new LocalStateQueryMessage.Done();
      }
      default -> throw new ProtocolException("unknown LocalStateQuery message tag " + tag);
    };
  }
}
