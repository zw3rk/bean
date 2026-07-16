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
package com.zw3rk.bean.commons.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A dependency-free JSON parser with hard resource limits, for reading <b>untrusted</b> JSON (the
 * Ogmios JSON-RPC envelope, Mithril certificate/manifest artifacts, genesis configs). It replaces
 * the unbounded hand-rolled parsers (finding C4 / NET-01 / INDEX-6): {@code JsonParser} (bean-index)
 * had no depth cap, no size/length caps, and silently overwrote duplicate keys; {@code MithrilJson}
 * capped depth only.
 *
 * <p>Every hostile lever is bounded via {@link Limits}:
 *
 * <ul>
 *   <li><b>max nesting depth</b> — a deeply-nested document is rejected before it can
 *       {@code StackOverflowError} (the depth ceiling keeps recursion well within the stack).
 *   <li><b>max string length</b> and <b>max number length</b> — a single huge token cannot exhaust
 *       the heap.
 *   <li><b>max total input size</b> — the whole document is bounded up front.
 *   <li><b>duplicate-key policy</b> — reject (the safe default) or last-wins, so a duplicate key is
 *       a deliberate, explicit decision rather than a silent overwrite.
 * </ul>
 *
 * <p>Every breach and every malformed input throws {@link BoundedJsonException} — one clean,
 * distinct type a caller can catch (no {@code StringIndexOutOfBoundsException} leaking through, no
 * {@code StackOverflowError}). The result tree matches the legacy parsers: {@link Map} (a {@link
 * LinkedHashMap}, insertion order), {@link List}, {@link String}, {@link Long} (integral) / {@link
 * Double} (fractional), {@link Boolean}, or {@code null}.
 */
public final class BoundedJson {

  /** How to treat a repeated object key. */
  public enum DuplicateKeyPolicy {
    /** Reject the document (safe default — a duplicate key is usually an attack or a bug). */
    REJECT,
    /** Keep the last occurrence (the lenient behaviour most JSON libraries default to). */
    LAST_WINS
  }

  /**
   * Parser limits. All numeric bounds must be positive; {@code maxDepth} is additionally capped at
   * 4096 so a misconfiguration cannot re-enable a stack-overflow via unbounded recursion.
   */
  public record Limits(
      int maxDepth,
      int maxStringLength,
      int maxNumberLength,
      int maxInputChars,
      DuplicateKeyPolicy duplicateKeys) {

    private static final int DEPTH_CEILING = 4096;

    public Limits {
      Objects.requireNonNull(duplicateKeys, "duplicateKeys");
      requirePositive(maxDepth, "maxDepth");
      requirePositive(maxStringLength, "maxStringLength");
      requirePositive(maxNumberLength, "maxNumberLength");
      requirePositive(maxInputChars, "maxInputChars");
      if (maxDepth > DEPTH_CEILING) {
        throw new IllegalArgumentException("maxDepth exceeds ceiling " + DEPTH_CEILING);
      }
    }

    private static void requirePositive(int v, String name) {
      if (v <= 0) {
        throw new IllegalArgumentException(name + " must be positive: " + v);
      }
    }

    /** Conservative defaults for untrusted network/artifact JSON. */
    public static Limits defaults() {
      return new Limits(64, 1_000_000, 100, 10_000_000, DuplicateKeyPolicy.REJECT);
    }
  }

  /** A clean, distinct failure for any limit breach or malformed input. */
  public static final class BoundedJsonException extends RuntimeException {
    public BoundedJsonException(String message) {
      super(message);
    }
  }

  private final String s;
  private final Limits limits;
  private int i;

  private BoundedJson(String s, Limits limits) {
    this.s = s;
    this.limits = limits;
  }

  /** Parse {@code json} with {@link Limits#defaults()}. */
  public static Object parse(String json) {
    return parse(json, Limits.defaults());
  }

  /** Parse {@code json} under the given {@code limits}. */
  public static Object parse(String json, Limits limits) {
    Objects.requireNonNull(json, "json");
    Objects.requireNonNull(limits, "limits");
    if (json.length() > limits.maxInputChars()) {
      throw new BoundedJsonException(
          "input length " + json.length() + " exceeds max " + limits.maxInputChars());
    }
    BoundedJson p = new BoundedJson(json, limits);
    p.ws();
    Object v = p.value(0);
    p.ws();
    if (p.i != p.s.length()) {
      throw new BoundedJsonException("trailing data after JSON value at offset " + p.i);
    }
    return v;
  }

  private Object value(int depth) {
    char c = peek();
    return switch (c) {
      case '{' -> object(depth);
      case '[' -> array(depth);
      case '"' -> string();
      case 't', 'f' -> literalBool();
      case 'n' -> literalNull();
      default -> number();
    };
  }

  private Map<String, Object> object(int depth) {
    enterDepth(depth);
    expect('{');
    Map<String, Object> m = new LinkedHashMap<>();
    ws();
    if (peek() == '}') {
      i++;
      return m;
    }
    while (true) {
      ws();
      String key = string();
      ws();
      expect(':');
      ws();
      Object v = value(depth + 1);
      if (m.containsKey(key) && limits.duplicateKeys() == DuplicateKeyPolicy.REJECT) {
        throw new BoundedJsonException("duplicate key '" + key + "' at offset " + i);
      }
      m.put(key, v);
      ws();
      char c = next();
      if (c == '}') {
        return m;
      }
      if (c != ',') {
        throw new BoundedJsonException("expected ',' or '}' in object at offset " + (i - 1));
      }
    }
  }

  private List<Object> array(int depth) {
    enterDepth(depth);
    expect('[');
    List<Object> list = new ArrayList<>();
    ws();
    if (peek() == ']') {
      i++;
      return list;
    }
    while (true) {
      ws();
      list.add(value(depth + 1));
      ws();
      char c = next();
      if (c == ']') {
        return list;
      }
      if (c != ',') {
        throw new BoundedJsonException("expected ',' or ']' in array at offset " + (i - 1));
      }
    }
  }

  /** Reject before recursing one level deeper than the configured max nesting depth. */
  private void enterDepth(int depth) {
    if (depth + 1 > limits.maxDepth()) {
      throw new BoundedJsonException("nesting exceeds max depth " + limits.maxDepth());
    }
  }

  private String string() {
    expect('"');
    StringBuilder b = new StringBuilder();
    while (true) {
      char c = next();
      if (c == '"') {
        return b.toString();
      }
      if (c == '\\') {
        char e = next();
        switch (e) {
          case '"' -> b.append('"');
          case '\\' -> b.append('\\');
          case '/' -> b.append('/');
          case 'b' -> b.append('\b');
          case 'f' -> b.append('\f');
          case 'n' -> b.append('\n');
          case 'r' -> b.append('\r');
          case 't' -> b.append('\t');
          case 'u' -> b.append(unicodeEscape());
          default -> throw new BoundedJsonException("bad escape \\" + e + " at offset " + (i - 1));
        }
      } else {
        b.append(c);
      }
      if (b.length() > limits.maxStringLength()) {
        throw new BoundedJsonException("string exceeds max length " + limits.maxStringLength());
      }
    }
  }

  private char unicodeEscape() {
    if (i + 4 > s.length()) {
      throw new BoundedJsonException("truncated \\u escape at offset " + i);
    }
    String hex4 = s.substring(i, i + 4);
    try {
      char ch = (char) Integer.parseInt(hex4, 16);
      i += 4;
      return ch;
    } catch (NumberFormatException nfe) {
      throw new BoundedJsonException("bad \\u escape: \\u" + hex4);
    }
  }

  private Object number() {
    int start = i;
    boolean integral = true;
    while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
      char c = s.charAt(i);
      if (c == '.' || c == 'e' || c == 'E') {
        integral = false;
      }
      i++;
      if (i - start > limits.maxNumberLength()) {
        throw new BoundedJsonException("number exceeds max length " + limits.maxNumberLength());
      }
    }
    if (i == start) {
      throw new BoundedJsonException("expected a value at offset " + i);
    }
    String token = s.substring(start, i);
    try {
      if (integral) {
        try {
          return Long.parseLong(token);
        } catch (NumberFormatException tooBig) {
          return Double.parseDouble(token); // integral but > 2^63 → keep as double
        }
      }
      return Double.parseDouble(token);
    } catch (NumberFormatException nfe) {
      throw new BoundedJsonException("malformed number '" + token + "' at offset " + start);
    }
  }

  private Boolean literalBool() {
    if (s.startsWith("true", i)) {
      i += 4;
      return Boolean.TRUE;
    }
    if (s.startsWith("false", i)) {
      i += 5;
      return Boolean.FALSE;
    }
    throw new BoundedJsonException("invalid literal at offset " + i);
  }

  private Object literalNull() {
    if (s.startsWith("null", i)) {
      i += 4;
      return null;
    }
    throw new BoundedJsonException("invalid literal at offset " + i);
  }

  private void ws() {
    while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
      i++;
    }
  }

  private char peek() {
    if (i >= s.length()) {
      throw new BoundedJsonException("unexpected end of JSON");
    }
    return s.charAt(i);
  }

  private char next() {
    if (i >= s.length()) {
      throw new BoundedJsonException("unexpected end of JSON");
    }
    return s.charAt(i++);
  }

  private void expect(char c) {
    if (next() != c) {
      throw new BoundedJsonException("expected '" + c + "' at offset " + (i - 1));
    }
  }
}
