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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;

/** Shared strict-CBOR helpers for the Peras codecs: exact arities, exact lengths, no trailing bytes. */
final class PerasCbor {

  private PerasCbor() {}

  static final int BLS_SIG_LEN = 48;
  static final int HASH_LEN = 32;

  /** A reader over a complete encoded item, for the top-level {@code decode(byte[])} entry points. */
  static CborReader reader(byte[] encoded) {
    return new CborReader(MemorySegment.ofArray(encoded));
  }

  /** Read an array header and require exactly {@code expected} definite-length elements. */
  static void requireArray(CborReader r, long expected, String what) {
    long arity = r.readArrayHeader();
    if (arity != expected) {
      throw new CborException(
          what + ": expected array of length " + expected + ", got "
              + (arity < 0 ? "an indefinite-length array" : arity));
    }
  }

  /** Require that a top-level decode consumed the whole input (upstream: {@code decodeFull}). */
  static void requireExhausted(CborReader r, String what) {
    if (r.hasRemaining()) {
      throw new CborException(what + ": trailing bytes after the decoded item");
    }
  }

  /** Read a Word16 (seat index / bitmap bound): an unsigned integer in {@code [0, 65535]}. */
  static int readWord16(CborReader r, String what) {
    long v = r.readUInt();
    if (v < 0 || v > 0xFFFF) {
      throw new CborException(what + ": value out of Word16 range: " + Long.toUnsignedString(v));
    }
    return (int) v;
  }

  /** Read a Word8: an unsigned integer in {@code [0, 255]}. */
  static int readWord8(CborReader r, String what) {
    long v = r.readUInt();
    if (v < 0 || v > 0xFF) {
      throw new CborException(what + ": value out of Word8 range: " + Long.toUnsignedString(v));
    }
    return (int) v;
  }

  /** Read a byte string that must be exactly {@code expectedLen} bytes (a BLS signature / hash). */
  static byte[] readFixedBytes(CborReader r, int expectedLen, String what) {
    byte[] bytes = CborSegments.bytes(r.readByteString());
    if (bytes.length != expectedLen) {
      throw new CborException(
          what + ": expected " + expectedLen + " bytes, got " + bytes.length);
    }
    return bytes;
  }

  static byte[] requireFixedBytes(byte[] bytes, int expectedLen, String what) {
    if (bytes == null || bytes.length != expectedLen) {
      throw new IllegalArgumentException(
          what + " must be exactly " + expectedLen + " bytes, got "
              + (bytes == null ? "null" : bytes.length));
    }
    return bytes.clone();
  }

  static byte[] requireFixedBytesNonEmpty(byte[] bytes, String what) {
    if (bytes == null || bytes.length == 0) {
      throw new IllegalArgumentException(what + " must be a non-empty encoded CBOR item");
    }
    return bytes.clone();
  }

  static void writeFixedBytes(CborWriter w, byte[] bytes) {
    w.writeBytes(bytes);
  }

  static boolean isNullItem(byte[] raw) {
    return raw.length == 1 && (raw[0] & 0xFF) == 0xF6;
  }

  static byte[] filled(int len, int byteValue) {
    byte[] b = new byte[len];
    Arrays.fill(b, (byte) byteValue);
    return b;
  }
}
