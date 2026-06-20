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
package com.zw3rk.bean.index.utxorpc;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * A minimal protobuf wire codec (ADR-0011 — the binary UtxoRPC transport). The U5C messages
 * bean-index serves are small and mostly carry a {@code native_bytes} raw-CBOR escape hatch, so a
 * hand-written varint/LEN reader+writer is enough to be byte-compatible with real U5C clients
 * without pulling in protoc/grpc-java codegen (which the offline nix build cannot fetch). Supports
 * the proto3 wire types we use: varint (0) and length-delimited (2).
 */
final class Protobuf {

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();

  /** Append a varint field {@code (fieldNumber, value)}. */
  Protobuf varint(int field, long value) {
    key(field, 0);
    rawVarint(value);
    return this;
  }

  /**
   * Append a length-delimited field {@code (fieldNumber, bytes)} — a {@code bytes}/{@code string}.
   */
  Protobuf bytes(int field, byte[] value) {
    key(field, 2);
    rawVarint(value.length);
    out.writeBytes(value);
    return this;
  }

  /**
   * Append an embedded-message field (length-delimited, identical wire shape to {@link #bytes}).
   */
  Protobuf message(int field, byte[] subMessage) {
    return bytes(field, subMessage);
  }

  byte[] toByteArray() {
    return out.toByteArray();
  }

  private void key(int field, int wireType) {
    rawVarint(((long) field << 3) | wireType);
  }

  private void rawVarint(long v) {
    while ((v & ~0x7FL) != 0) {
      out.write((int) ((v & 0x7F) | 0x80));
      v >>>= 7;
    }
    out.write((int) (v & 0x7F));
  }

  /** A forward-only reader over a protobuf message body. */
  static final class Reader {
    private final byte[] b;
    private int p;

    Reader(byte[] b) {
      this.b = b;
    }

    boolean hasMore() {
      return p < b.length;
    }

    /** The next field key; {@code field = key >>> 3}, {@code wireType = (int) (key & 7)}. */
    long key() {
      return varint();
    }

    long varint() {
      long r = 0;
      int shift = 0;
      while (true) {
        int x = b[p++] & 0xFF;
        r |= (long) (x & 0x7F) << shift;
        if ((x & 0x80) == 0) {
          return r;
        }
        shift += 7;
      }
    }

    byte[] lenBytes() {
      int len = (int) varint();
      byte[] r = Arrays.copyOfRange(b, p, p + len);
      p += len;
      return r;
    }

    /** Skip a field of the given wire type (unknown fields are tolerated, per proto3). */
    void skip(int wireType) {
      switch (wireType) {
        case 0 -> varint();
        case 1 -> p += 8;
        case 2 -> {
          int len = (int) varint();
          p += len;
        }
        case 5 -> p += 4;
        default -> throw new IllegalArgumentException("unsupported wire type " + wireType);
      }
    }
  }
}
