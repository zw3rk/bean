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
package com.zw3rk.bean.testkit.ledgerrules;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;

/**
 * A strict, path-tracking view of one parsed JSON object. Every key read is recorded; {@link
 * #done()} rejects any key that was not read, so an unknown key in a fixture is an error rather
 * than silently ignored. Every failure names the fixture id and the JSON path.
 */
final class Node {

  private final String id;
  private final String path;
  private final Map<String, Object> map;
  private final Set<String> used = new HashSet<>();

  private Node(String id, String path, Map<String, Object> map) {
    this.id = id;
    this.path = path;
    this.map = map;
  }

  @SuppressWarnings("unchecked")
  static Node of(String id, String path, Object o) {
    if (!(o instanceof Map<?, ?> m)) {
      throw new FixtureFormatException(
          id,
          path
              + ": expected an object, got "
              + (o == null ? "null" : o.getClass().getSimpleName()));
    }
    return new Node(id, path, (Map<String, Object>) m);
  }

  FixtureFormatException fail(String key, String why) {
    return new FixtureFormatException(id, (key == null ? path : path + "." + key) + ": " + why);
  }

  /** True when {@code key} is present with a non-null value. */
  boolean present(String key) {
    return map.get(key) != null;
  }

  boolean hasKey(String key) {
    return map.containsKey(key);
  }

  /** The raw value of {@code key}, marked as read; null when absent or JSON null. */
  Object raw(String key) {
    used.add(key);
    return map.get(key);
  }

  Object required(String key) {
    Object o = raw(key);
    if (o == null) {
      throw fail(key, "required key is missing or null");
    }
    return o;
  }

  Node obj(String key) {
    return Node.of(id, path + "." + key, required(key));
  }

  Node optObj(String key) {
    Object o = raw(key);
    return o == null ? null : Node.of(id, path + "." + key, o);
  }

  String str(String key) {
    if (required(key) instanceof String s) {
      return s;
    }
    throw fail(key, "expected a string");
  }

  String optStr(String key) {
    Object o = raw(key);
    if (o == null) {
      return null;
    }
    if (o instanceof String s) {
      return s;
    }
    throw fail(key, "expected a string");
  }

  /** A non-negative integer that fits in a {@code long}. */
  long u(String key) {
    return toU(key, required(key), Long.MAX_VALUE);
  }

  /** A non-negative integer no larger than {@code max}. */
  long u(String key, long max) {
    return toU(key, required(key), max);
  }

  OptionalLong optU(String key) {
    Object o = raw(key);
    return o == null ? OptionalLong.empty() : OptionalLong.of(toU(key, o, Long.MAX_VALUE));
  }

  long uOr(String key, long dflt) {
    Object o = raw(key);
    return o == null ? dflt : toU(key, o, Long.MAX_VALUE);
  }

  long toU(String key, Object o, long max) {
    if (o instanceof Long l) {
      if (l < 0 || l > max) {
        throw fail(key, "integer " + l + " outside 0.." + max);
      }
      return l;
    }
    if (o instanceof BigInteger) {
      throw fail(key, "integer " + o + " does not fit in 64 bits");
    }
    throw fail(key, "expected an integer, got " + o.getClass().getSimpleName());
  }

  /** An array value, as raw elements. */
  List<Object> arr(String key) {
    Object o = raw(key);
    if (o == null) {
      return List.of();
    }
    if (o instanceof List<?> l) {
      return new ArrayList<>(l);
    }
    throw fail(key, "expected an array");
  }

  /** Element {@code i} of the array {@code key}, as an object node. */
  Node element(String key, int i, Object item) {
    return Node.of(id, path + "." + key + "[" + i + "]", item);
  }

  /** Hex (either case, even length, non-empty) decoded; {@code len < 0} means any length. */
  byte[] hex(String key, int len) {
    return hexOf(key, required(key), len);
  }

  byte[] optHex(String key, int len) {
    Object o = raw(key);
    return o == null ? null : hexOf(key, o, len);
  }

  byte[] hexOf(String key, Object o, int len) {
    if (!(o instanceof String s)) {
      throw fail(key, "expected a hex string");
    }
    byte[] b = decodeHex(s, e -> fail(key, e));
    if (len >= 0 && b.length != len) {
      throw fail(key, "expected " + len + " bytes, got " + b.length);
    }
    return b;
  }

  private static byte[] decodeHex(
      String s, java.util.function.Function<String, RuntimeException> err) {
    if (s.isEmpty()) {
      throw err.apply("empty hex string");
    }
    if ((s.length() & 1) != 0) {
      throw err.apply("odd-length hex string");
    }
    try {
      return java.util.HexFormat.of().parseHex(s);
    } catch (IllegalArgumentException e) {
      throw err.apply("not hexadecimal: " + e.getMessage());
    }
  }

  /** Reject every key that was never read. */
  void done() {
    Set<String> extra = new TreeSet<>(map.keySet());
    extra.removeAll(used);
    if (!extra.isEmpty()) {
      throw fail(null, "unknown key(s) " + extra);
    }
  }
}
