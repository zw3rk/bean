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

import java.util.Arrays;

final class HashKey implements Comparable<HashKey> {

  private final byte[] bytes;
  private final int hash;

  private HashKey(byte[] bytes) {
    this.bytes = bytes;
    this.hash = Arrays.hashCode(bytes);
  }

  static HashKey copyOf(byte[] bytes, String name) {
    return new HashKey(LeiosBytes.copy(bytes, name));
  }

  byte[] copyBytes() {
    return bytes.clone();
  }

  @Override
  public int compareTo(HashKey other) {
    return LeiosBytes.compare(bytes, other.bytes);
  }

  @Override
  public boolean equals(Object o) {
    return this == o || (o instanceof HashKey other && Arrays.equals(bytes, other.bytes));
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public String toString() {
    return LeiosBytes.hex(bytes);
  }
}
