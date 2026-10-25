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

  /** {@code [7]} — done. */
  public static byte[] done() {
    return new CborWriter().writeArrayHeader(1).writeUInt(7).toByteArray();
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
        yield new LocalStateQueryMessage.Acquire(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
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
        yield new LocalStateQueryMessage.ReAcquire(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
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
