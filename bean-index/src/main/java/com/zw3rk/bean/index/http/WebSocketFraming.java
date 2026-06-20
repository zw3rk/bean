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
package com.zw3rk.bean.index.http;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * Minimal RFC&nbsp;6455 WebSocket framing for the Ogmios bridge (ADR-0011) — the JDK ships no
 * WebSocket <em>server</em>, so {@link OgmiosWebSocketServer} hand-rolls the upgrade + frames. We
 * support the subset Ogmios clients use: the opening handshake, single-frame masked text messages
 * from the client, unmasked text frames to the client, and ping/pong/close control frames.
 */
final class WebSocketFraming {

  /** RFC 6455 magic GUID concatenated with the client key to derive the accept token. */
  private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

  /** Cap an incoming frame (JSON-RPC requests are small) to bound memory. */
  private static final long MAX_PAYLOAD = 16L * 1024 * 1024;

  static final int OP_TEXT = 0x1;
  static final int OP_CLOSE = 0x8;
  static final int OP_PING = 0x9;
  static final int OP_PONG = 0xA;

  private WebSocketFraming() {}

  /**
   * The RFC 6455 {@code Sec-WebSocket-Accept} value: {@code base64(SHA1(key + GUID))}. This is the
   * protocol's opening-handshake checksum, not a security primitive — it uses the JDK's standard
   * {@link MessageDigest} (no rolled-our-own crypto; rule&nbsp;10 unaffected).
   */
  static String acceptKey(String secWebSocketKey) {
    try {
      MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
      byte[] digest = sha1.digest((secWebSocketKey + GUID).getBytes(StandardCharsets.US_ASCII));
      return Base64.getEncoder().encodeToString(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-1 unavailable for the WebSocket handshake", e);
    }
  }

  /** A decoded WebSocket frame — its opcode and unmasked payload. */
  record Frame(int opcode, byte[] payload) {}

  /**
   * Read one frame (client frames are masked per the RFC). Returns {@code null} at end of stream.
   */
  static Frame readFrame(InputStream in) throws IOException {
    int b0 = in.read();
    if (b0 < 0) {
      return null;
    }
    int opcode = b0 & 0x0F;
    int b1 = in.read();
    if (b1 < 0) {
      return null;
    }
    boolean masked = (b1 & 0x80) != 0;
    long len = b1 & 0x7F;
    if (len == 126) {
      len = (readByte(in) << 8) | readByte(in);
    } else if (len == 127) {
      len = 0;
      for (int i = 0; i < 8; i++) {
        len = (len << 8) | readByte(in);
      }
    }
    if (len < 0 || len > MAX_PAYLOAD) {
      throw new IOException("WebSocket frame too large: " + len);
    }
    byte[] mask = new byte[4];
    if (masked) {
      readFully(in, mask);
    }
    byte[] payload = new byte[(int) len];
    readFully(in, payload);
    if (masked) {
      for (int i = 0; i < payload.length; i++) {
        payload[i] ^= mask[i & 3];
      }
    }
    return new Frame(opcode, payload);
  }

  /** A server→client text frame (FIN set, unmasked). */
  static byte[] textFrame(String text) {
    return frame(OP_TEXT, text.getBytes(StandardCharsets.UTF_8));
  }

  static byte[] closeFrame() {
    return frame(OP_CLOSE, new byte[0]);
  }

  static byte[] pongFrame(byte[] payload) {
    return frame(OP_PONG, payload);
  }

  private static byte[] frame(int opcode, byte[] payload) {
    int n = payload.length;
    byte[] header;
    if (n < 126) {
      header = new byte[] {(byte) (0x80 | opcode), (byte) n};
    } else if (n < 0x10000) {
      header = new byte[] {(byte) (0x80 | opcode), 126, (byte) (n >>> 8), (byte) n};
    } else {
      header =
          new byte[] {
            (byte) (0x80 | opcode),
            127,
            0,
            0,
            0,
            0,
            (byte) (n >>> 24),
            (byte) (n >>> 16),
            (byte) (n >>> 8),
            (byte) n
          };
    }
    byte[] out = new byte[header.length + n];
    System.arraycopy(header, 0, out, 0, header.length);
    System.arraycopy(payload, 0, out, header.length, n);
    return out;
  }

  private static int readByte(InputStream in) throws IOException {
    int b = in.read();
    if (b < 0) {
      throw new IOException("unexpected end of WebSocket stream");
    }
    return b;
  }

  private static void readFully(InputStream in, byte[] buf) throws IOException {
    int off = 0;
    while (off < buf.length) {
      int r = in.read(buf, off, buf.length - off);
      if (r < 0) {
        throw new IOException("unexpected end of WebSocket stream");
      }
      off += r;
    }
  }
}
