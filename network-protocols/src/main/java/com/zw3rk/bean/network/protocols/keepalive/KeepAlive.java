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
package com.zw3rk.bean.network.protocols.keepalive;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;

/**
 * Codec for the KeepAlive mini-protocol (id 8). Verified against
 * KeepAlive/Codec.hs:
 *
 * <pre>
 *   msgKeepAlive         = [0, cookie]   ; cookie is a word16
 *   msgKeepAliveResponse = [1, cookie]
 *   msgDone              = [2]
 * </pre>
 */
public final class KeepAlive {

  private KeepAlive() {}

  /**
   * Encode a MsgKeepAlive (tag 0) with the given {@code cookie}.
   * The cookie is truncated to 16 bits ({@code cookie & 0xFFFF}) to match the
   * on-the-wire word16 representation defined by the Ouroboros protocol.
   */
  public static byte[] keepAlive(int cookie) {
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeUInt(cookie & 0xFFFF).toByteArray();
  }

  /**
   * Encode MsgKeepAliveResponse (tag 1) echoing {@code cookie} (responder side).
   * The cookie is truncated to 16 bits ({@code cookie & 0xFFFF}) to match the
   * on-the-wire word16 representation.
   */
  public static byte[] response(int cookie) {
    return new CborWriter().writeArrayHeader(2).writeUInt(1).writeUInt(cookie & 0xFFFF).toByteArray();
  }

  public static byte[] done() {
    return new CborWriter().writeArrayHeader(1).writeUInt(2).toByteArray();
  }

  /**
   * Decode a MsgKeepAliveResponse and return the echoed cookie. Matches {@code codecKeepAlive}
   * exactly (N-KA): the list length must be 2 and the cookie a word16. A wrong arity is a framing
   * error, not a laxity: a short {@code [1]} would take its cookie from the next message's bytes,
   * and a long one would leave its tail behind as the next message.
   */
  public static int decodeResponse(CborReader r) {
    long n = r.readArrayHeader();
    long tag = r.readUInt();
    if (tag != 1) {
      throw new ProtocolException("expected KeepAliveResponse (tag 1) but got tag " + tag);
    }
    if (n != 2) {
      throw new ProtocolException("MsgKeepAliveResponse expected arity 2, got " + n);
    }
    return readCookie(r);
  }

  /** Read a word16 cookie ({@code decodeWord16}); anything larger is a protocol error. */
  private static int readCookie(CborReader r) {
    long cookie = r.readUInt();
    if (cookie < 0 || cookie > 0xFFFF) {
      throw new ProtocolException(
          "KeepAlive cookie out of word16 range: " + Long.toUnsignedString(cookie));
    }
    return (int) cookie;
  }

  /** An inbound request the responder handles: a keep-alive probe (with its cookie) or done. */
  public sealed interface Request permits Request.Probe, Request.Done {
    record Probe(int cookie) implements Request {}

    record Done() implements Request {}
  }

  /** Decode a MsgKeepAlive ({@code [0, cookie]}) or MsgDone ({@code [2]}) — the responder's inbound. */
  public static Request decodeRequest(CborReader r) {
    long n = r.readArrayHeader();
    long tag = r.readUInt();
    // Compare the whole tag: an (int) narrowing would read 2^32 as MsgKeepAlive (N-KA).
    if (tag == 0) {
      if (n != 2) {
        throw new ProtocolException("MsgKeepAlive expected arity 2, got " + n);
      }
      return new Request.Probe(readCookie(r));
    }
    if (tag == 2) {
      if (n != 1) {
        throw new ProtocolException("MsgDone expected arity 1, got " + n);
      }
      return new Request.Done();
    }
    throw new ProtocolException(
        "unexpected KeepAlive request tag " + Long.toUnsignedString(tag));
  }
}
