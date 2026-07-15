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

import java.io.ByteArrayOutputStream;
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

  static final int OP_CONTINUATION = 0x0;
  static final int OP_TEXT = 0x1;
  static final int OP_CLOSE = 0x8;
  static final int OP_PING = 0x9;
  static final int OP_PONG = 0xA;

  private WebSocketFraming() {}

  /**
   * An RFC 6455 protocol violation in a received frame; carries the WebSocket close status code the
   * server must reply with (1002 protocol error, 1007 invalid payload). {@link
   * OgmiosWebSocketServer} catches it and closes the connection with that code.
   */
  static final class ProtocolViolation extends IOException {
    final int closeCode;

    ProtocolViolation(int closeCode, String message) {
      super(message);
      this.closeCode = closeCode;
    }
  }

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
   * Read one (possibly fragmented) message frame per RFC 6455. Enforces: client frames MUST be
   * masked (§5.1 → close 1002), control frames are &le;125 bytes and never fragmented (§5.5 →
   * 1002), RSV bits must be zero (§5.2 → 1002); a FIN=0 data frame is reassembled from its
   * continuation frames (§5.4). Returns {@code null} at end of stream; the returned {@link Frame}
   * carries the (reassembled, unmasked) payload and the message opcode.
   */
  static Frame readFrame(InputStream in) throws IOException {
    int b0 = in.read();
    if (b0 < 0) {
      return null;
    }
    boolean fin = (b0 & 0x80) != 0;
    if ((b0 & 0x70) != 0) {
      throw new ProtocolViolation(1002, "RSV bit set without a negotiated extension");
    }
    int opcode = b0 & 0x0F;
    boolean control = (opcode & 0x8) != 0;
    byte[] payload = readPayload(in, control);
    if (payload == null) {
      return null; // stream ended mid-header
    }
    if (control) {
      if (!fin) {
        throw new ProtocolViolation(1002, "control frame must not be fragmented");
      }
      return new Frame(opcode, payload);
    }
    if (fin) {
      return new Frame(opcode, payload);
    }
    // Fragmented data message: gather continuation (0x0) frames until FIN (§5.4).
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    buf.write(payload);
    while (true) {
      int c0 = in.read();
      if (c0 < 0) {
        return null;
      }
      boolean cfin = (c0 & 0x80) != 0;
      if ((c0 & 0x70) != 0) {
        throw new ProtocolViolation(1002, "RSV bit set in continuation frame");
      }
      if ((c0 & 0x0F) != OP_CONTINUATION) {
        throw new ProtocolViolation(1002, "expected a continuation frame");
      }
      byte[] cont = readPayload(in, false);
      if (cont == null) {
        return null;
      }
      // Bound the REASSEMBLED total, not just each frame (C4/INDEX-1): each continuation is already
      // <= MAX_PAYLOAD, but without an aggregate cap an unauthenticated peer streams FIN=0 fragments
      // indefinitely and OOMs the shared JVM. Close 1009 ("message too big", RFC 6455 §7.4.1).
      if ((long) buf.size() + cont.length > MAX_PAYLOAD) {
        throw new ProtocolViolation(1009, "reassembled WebSocket message exceeds " + MAX_PAYLOAD);
      }
      buf.write(cont);
      if (cfin) {
        return new Frame(opcode, buf.toByteArray());
      }
    }
  }

  /** Read a frame's length + (required) mask + payload, unmasked. {@code null} at end of stream. */
  private static byte[] readPayload(InputStream in, boolean control) throws IOException {
    int b1 = in.read();
    if (b1 < 0) {
      return null;
    }
    boolean masked = (b1 & 0x80) != 0;
    if (!masked) {
      throw new ProtocolViolation(1002, "client frame must be masked (RFC 6455 §5.1)");
    }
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
    if (control && len > 125) {
      throw new ProtocolViolation(1002, "control frame payload exceeds 125 bytes");
    }
    byte[] mask = new byte[4];
    readFully(in, mask);
    byte[] payload = new byte[(int) len];
    readFully(in, payload);
    for (int i = 0; i < payload.length; i++) {
      payload[i] ^= mask[i & 3];
    }
    return payload;
  }

  /** A server→client text frame (FIN set, unmasked). */
  static byte[] textFrame(String text) {
    return frame(OP_TEXT, text.getBytes(StandardCharsets.UTF_8));
  }

  /** A normal close (status 1000). */
  static byte[] closeFrame() {
    return closeFrame(1000);
  }

  /** A close frame carrying a 2-byte status code (RFC 6455 §5.5.1). */
  static byte[] closeFrame(int statusCode) {
    return frame(OP_CLOSE, new byte[] {(byte) (statusCode >>> 8), (byte) statusCode});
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
