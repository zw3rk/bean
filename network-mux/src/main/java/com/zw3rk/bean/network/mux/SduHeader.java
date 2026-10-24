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
package com.zw3rk.bean.network.mux;

/**
 * The 8-byte Ouroboros mux SDU (Service Data Unit) header, big-endian. Verified against {@code
 * network-mux/.../Network/Mux/Codec.hs}:
 *
 * <pre>
 *   u32 transmission_time(µs)
 *   u16 (M-bit &lt;&lt; 15) | (mini_protocol_id &amp; 0x7FFF)   ; M=1 =&gt; responder
 *   u16 payload_length
 * </pre>
 *
 * See lode/research/ouroboros-network/mux-wire-format.md.
 */
public record SduHeader(int transmissionTimeMicros, int protocolId, boolean responder, int length) {

  /**
   * Header size in bytes.
   *
   * <p>Note: {@code transmissionTimeMicros} is a u32 on the wire; as a Java {@code int} it may
   * appear negative for values above {@code 0x7FFF_FFFF} but all 32-bit patterns are valid.
   */
  public static final int SIZE = 8;

  public SduHeader {
    // transmissionTimeMicros is u32 on the wire; Java int holds all u32 bit-patterns.
    // Reject only values whose unsigned interpretation exceeds u32 (none do from int).
    if (protocolId < 0 || protocolId > 0x7FFF) {
      throw new IllegalArgumentException("protocolId out of range: " + protocolId);
    }
    if (length < 0 || length > 0xFFFF) {
      throw new IllegalArgumentException("SDU length out of range: " + length);
    }
  }

  /** Encode to a fresh 8-byte array. */
  public byte[] encode() {
    byte[] out = new byte[SIZE];
    encodeInto(out, 0);
    return out;
  }

  /** Encode the 8-byte header directly into {@code dst} at {@code offset}. */
  public void encodeInto(byte[] dst, int offset) {
    encodeInto(dst, offset, transmissionTimeMicros, protocolId, responder, length);
  }

  /**
   * Encode an SDU header directly into {@code dst} at {@code offset} without allocating a {@link
   * SduHeader}: the egress hot path's per-chunk header. Enforces the same range checks as the
   * record constructor, so an out-of-range caller fails identically with or without the object.
   */
  public static void encodeInto(
      byte[] dst,
      int offset,
      int transmissionTimeMicros,
      int protocolId,
      boolean responder,
      int length) {
    if (protocolId < 0 || protocolId > 0x7FFF) {
      throw new IllegalArgumentException("protocolId out of range: " + protocolId);
    }
    if (length < 0 || length > 0xFFFF) {
      throw new IllegalArgumentException("SDU length out of range: " + length);
    }
    int conv = (responder ? 0x8000 : 0) | (protocolId & 0x7FFF);
    dst[offset] = (byte) (transmissionTimeMicros >>> 24);
    dst[offset + 1] = (byte) (transmissionTimeMicros >>> 16);
    dst[offset + 2] = (byte) (transmissionTimeMicros >>> 8);
    dst[offset + 3] = (byte) transmissionTimeMicros;
    dst[offset + 4] = (byte) (conv >>> 8);
    dst[offset + 5] = (byte) conv;
    dst[offset + 6] = (byte) (length >>> 8);
    dst[offset + 7] = (byte) length;
  }

  /** Decode from {@code src} starting at {@code off}; requires 8 bytes. */
  public static SduHeader decode(byte[] src, int off) {
    if (src.length - off < SIZE) {
      throw new MuxException("SDU header needs " + SIZE + " bytes");
    }
    int ts =
        ((src[off] & 0xFF) << 24)
            | ((src[off + 1] & 0xFF) << 16)
            | ((src[off + 2] & 0xFF) << 8)
            | (src[off + 3] & 0xFF);
    int conv = ((src[off + 4] & 0xFF) << 8) | (src[off + 5] & 0xFF);
    int len = ((src[off + 6] & 0xFF) << 8) | (src[off + 7] & 0xFF);
    return new SduHeader(ts, conv & 0x7FFF, (conv & 0x8000) != 0, len);
  }
}
