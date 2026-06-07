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

  public static byte[] keepAlive(int cookie) {
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeUInt(cookie & 0xFFFF).toByteArray();
  }

  public static byte[] done() {
    return new CborWriter().writeArrayHeader(1).writeUInt(2).toByteArray();
  }

  /** Decode a MsgKeepAliveResponse and return the echoed cookie. */
  public static int decodeResponse(CborReader r) {
    r.readArrayHeader();
    long tag = r.readUInt();
    if (tag != 1) {
      throw new ProtocolException("expected KeepAliveResponse (tag 1) but got tag " + tag);
    }
    return (int) r.readUInt();
  }
}
