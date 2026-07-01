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
package com.zw3rk.bean.index.leios;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

final class LeiosBytes {

  static final int HASH_32_LEN = 32;
  private static final HexFormat HEX = HexFormat.of();

  private LeiosBytes() {}

  static byte[] copy(byte[] bytes, String name) {
    Objects.requireNonNull(bytes, name);
    return bytes.clone();
  }

  static byte[] copyHash32(byte[] bytes, String name) {
    byte[] out = copy(bytes, name);
    if (out.length != HASH_32_LEN) {
      throw new IllegalArgumentException(name + " must be 32 bytes, got " + out.length);
    }
    return out;
  }

  static byte[] copyNonEmpty(byte[] bytes, String name) {
    byte[] out = copy(bytes, name);
    if (out.length == 0) {
      throw new IllegalArgumentException(name + " must not be empty");
    }
    return out;
  }

  static Optional<byte[]> copyOptional(Optional<byte[]> maybeBytes, String name) {
    Objects.requireNonNull(maybeBytes, name);
    return maybeBytes.map(bytes -> bytes.clone());
  }

  static List<byte[]> deepCopyHash32List(List<byte[]> hashes, String name) {
    Objects.requireNonNull(hashes, name);
    ArrayList<byte[]> out = new ArrayList<>(hashes.size());
    for (int i = 0; i < hashes.size(); i++) {
      out.add(copyHash32(hashes.get(i), name + "[" + i + "]"));
    }
    return List.copyOf(out);
  }

  static List<byte[]> deepCopyList(List<byte[]> values, String name) {
    Objects.requireNonNull(values, name);
    ArrayList<byte[]> out = new ArrayList<>(values.size());
    for (int i = 0; i < values.size(); i++) {
      out.add(copy(values.get(i), name + "[" + i + "]"));
    }
    return List.copyOf(out);
  }

  static List<byte[]> deepCopyOut(List<byte[]> values) {
    ArrayList<byte[]> out = new ArrayList<>(values.size());
    for (byte[] value : values) {
      out.add(value.clone());
    }
    return List.copyOf(out);
  }

  static int compare(byte[] left, byte[] right) {
    return Arrays.compareUnsigned(left, right);
  }

  static boolean listEquals(List<byte[]> left, List<byte[]> right) {
    if (left.size() != right.size()) {
      return false;
    }
    for (int i = 0; i < left.size(); i++) {
      if (!Arrays.equals(left.get(i), right.get(i))) {
        return false;
      }
    }
    return true;
  }

  static int listHashCode(List<byte[]> values) {
    int h = 1;
    for (byte[] value : values) {
      h = 31 * h + Arrays.hashCode(value);
    }
    return h;
  }

  static String hex(byte[] bytes) {
    return HEX.formatHex(bytes);
  }
}
