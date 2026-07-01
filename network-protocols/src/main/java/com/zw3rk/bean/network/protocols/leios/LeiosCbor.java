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
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

final class LeiosCbor {

  static final int HASH32_SIZE = 32;
  static final int BLS_SIGNATURE_SIZE = 48;
  static final int MAX_UINT16 = 0xFFFF;
  static final int MAX_CREDIT = 10_000;
  static final int MAX_LIST_ITEMS = 65_536;

  private LeiosCbor() {}

  static void requireArity(long actual, long expected, String message) {
    if (actual != expected) {
      throw new ProtocolException(message + " expected arity " + expected + ", got " + actual);
    }
  }

  static int requireCredit(int credit, String field) {
    if (credit <= 0 || credit > MAX_CREDIT) {
      throw new IllegalArgumentException(field + " out of range [1," + MAX_CREDIT + "]: " + credit);
    }
    return credit;
  }

  static byte[] requireHash32(byte[] bytes, String field) {
    return requireBytes(bytes, HASH32_SIZE, field);
  }

  static byte[] requireSignature(byte[] bytes, String field) {
    return requireBytes(bytes, BLS_SIGNATURE_SIZE, field);
  }

  static byte[] requireBytes(byte[] bytes, int size, String field) {
    Objects.requireNonNull(bytes, field);
    if (bytes.length != size) {
      throw new IllegalArgumentException(
          field + " must be " + size + " bytes, got " + bytes.length);
    }
    return bytes.clone();
  }

  static byte[] copyBytes(byte[] bytes, String field) {
    return Objects.requireNonNull(bytes, field).clone();
  }

  static long requireUInt16(long value, String field) {
    if (value < 0 || value > MAX_UINT16) {
      throw new IllegalArgumentException(field + " out of uint16 range: " + value);
    }
    return value;
  }

  static List<byte[]> copyByteList(List<byte[]> items, String field) {
    Objects.requireNonNull(items, field);
    if (items.size() > MAX_LIST_ITEMS) {
      throw new IllegalArgumentException(field + " has too many items: " + items.size());
    }
    List<byte[]> copy = new ArrayList<>(items.size());
    for (byte[] item : items) {
      copy.add(copyBytes(item, field + " item"));
    }
    return List.copyOf(copy);
  }

  static List<byte[]> copyHashList(List<byte[]> hashes, String field) {
    Objects.requireNonNull(hashes, field);
    if (hashes.size() > MAX_LIST_ITEMS) {
      throw new IllegalArgumentException(field + " has too many items: " + hashes.size());
    }
    List<byte[]> copy = new ArrayList<>(hashes.size());
    for (byte[] hash : hashes) {
      copy.add(requireHash32(hash, field + " hash"));
    }
    return List.copyOf(copy);
  }

  static void writeByteList(CborWriter w, List<byte[]> items) {
    w.writeArrayHeader(items.size());
    for (byte[] item : items) {
      w.writeBytes(item);
    }
  }

  static List<byte[]> readByteList(CborReader r, String field) {
    long n = r.readArrayHeader();
    if (n < 0) {
      throw new CborException("indefinite-length " + field + " list is not supported");
    }
    if (n > MAX_LIST_ITEMS) {
      throw new ProtocolException(field + " list too large: " + n);
    }
    List<byte[]> out = new ArrayList<>((int) n);
    for (long i = 0; i < n; i++) {
      out.add(r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    }
    return List.copyOf(out);
  }

  static List<byte[]> readHashList(CborReader r, String field) {
    long n = r.readArrayHeader();
    if (n < 0) {
      throw new CborException("indefinite-length " + field + " list is not supported");
    }
    if (n > MAX_LIST_ITEMS) {
      throw new ProtocolException(field + " list too large: " + n);
    }
    List<byte[]> out = new ArrayList<>((int) n);
    for (long i = 0; i < n; i++) {
      out.add(requireHash32(r.readByteString().toArray(ValueLayout.JAVA_BYTE), field + " hash"));
    }
    return List.copyOf(out);
  }
}
