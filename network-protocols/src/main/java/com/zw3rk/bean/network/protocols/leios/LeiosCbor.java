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
package com.zw3rk.bean.network.protocols.leios;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;

final class LeiosCbor {

  static final int MAX_LIST_ITEMS = 65_536;

  private LeiosCbor() {}

  /**
   * SEC-E-4: read an attacker-controlled uint that must fit an {@code int}. A bare {@code (int)}
   * cast silently truncates values above 2^31 (and {@code Math.toIntExact} throws an unfielded
   * {@code ArithmeticException}); reject anything outside {@code [0, maxInclusive]} as a CBOR fault
   * naming the field instead.
   */
  static int readBoundedUInt(CborReader r, int maxInclusive, String field) {
    long v = r.readUInt();
    if (v < 0 || v > maxInclusive) {
      throw new CborException(field + " out of range: " + Long.toUnsignedString(v));
    }
    return (int) v;
  }

  /**
   * SEC-E-4: an endorser-block hash is always 32 bytes (Blake2b-256). Reject any other length — a
   * short/long hash must never enter a request, an offer, or a fetch key.
   */
  static byte[] requireHash32(byte[] hash, String field) {
    if (hash.length != 32) {
      throw new CborException(field + " must be 32 bytes, got " + hash.length);
    }
    return hash;
  }

  static <T> T requireArity(long actual, long expected, String protocol, T msg) {
    if (actual != expected) {
      throw new CborException(protocol + " arity " + actual + " != " + expected);
    }
    return msg;
  }

  static void writeByteList(CborWriter w, List<byte[]> items) {
    w.writeArrayHeader(items.size());
    for (byte[] item : items) {
      w.writeBytes(item);
    }
  }
}
