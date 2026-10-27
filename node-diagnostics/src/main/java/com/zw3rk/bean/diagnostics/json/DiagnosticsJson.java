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
package com.zw3rk.bean.diagnostics.json;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A tiny, dependency-free JSON reader — the shared minimal JSON parser for the small structured
 * artifacts node bootstrap consumes: Mithril manifests and certificates, network genesis
 * configurations, and the exact historical cost-model tables. Parses objects, arrays, strings (with
 * the standard escapes incl. {@code \\uHHHH}), numbers, and the literals — returning {@link Map}
 * ({@link LinkedHashMap}, insertion order preserved), {@link java.util.List}, {@link String},
 * {@link Long} (integral) or {@link BigDecimal} (fractional), {@link Boolean}, or {@code null}. It
 * is not a general-purpose codec (bean speaks CBOR on the wire); it exists solely so node bootstrap
 * can read those small JSON files without a third-party dependency.
 */
public final class DiagnosticsJson {

  /**
   * Maximum object/array nesting depth. This parser consumes UNTRUSTED snapshot artifacts; a
   * recursive descent on deeply-nested input would otherwise {@code StackOverflowError} (a DoS).
   * Mithril certificates/manifests nest only a handful deep; 1024 is far above that yet well below
   * the JVM recursion limit, so it rejects a hostile blob with a clean exception instead of
   * crashing (mirrors the CBOR reader's depth cap).
   */
  private static final int MAX_DEPTH = 1024;

  /**
   * The strict RFC 8259 number grammar: an optional minus, then {@code 0} or a non-zero digit
   * followed by digits, then an optional fraction ({@code .} with at least one digit) and an
   * optional exponent. In particular no leading {@code +}, no leading zeros, and no bare-dot or
   * trailing-dot fractions.
   */
  private static final Pattern STRICT_NUMBER =
      Pattern.compile("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?");

  /**
   * One ASCII hex digit's value; rejects the signs and non-ASCII digits that {@code
   * Integer.parseInt(s, i, i + 4, 16)} would accept in a backslash-u escape.
   */
  private static int asciiHexNibble(char c) {
    if (c >= '0' && c <= '9') {
      return c - '0';
    }
    if (c >= 'a' && c <= 'f') {
      return c - 'a' + 10;
    }
    if (c >= 'A' && c <= 'F') {
      return c - 'A' + 10;
    }
    throw new IllegalArgumentException("bad \\u escape digit: '" + c + "'");
  }

  private final String s;
  private int i;

  private DiagnosticsJson(String s) {
    this.s = s;
  }

  /** Parse a complete JSON document; throws {@link IllegalArgumentException} on malformed input. */
  public static Object parse(String json) {
    DiagnosticsJson p = new DiagnosticsJson(json);
    p.ws();
    Object v = p.value(0);
    p.ws();
    if (p.i != p.s.length()) {
      throw new IllegalArgumentException("trailing data after JSON value at offset " + p.i);
    }
    return v;
  }

  private Object value(int depth) {
    if (i >= s.length()) {
      throw new IllegalArgumentException("unexpected end of JSON");
    }
    char c = s.charAt(i);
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
    if (depth >= MAX_DEPTH) {
      throw new IllegalArgumentException("JSON nesting exceeds " + MAX_DEPTH + " (possible DoS)");
    }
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
      m.put(key, value(depth + 1));
      ws();
      char c = next();
      if (c == '}') {
        return m;
      }
      if (c != ',') {
        throw new IllegalArgumentException("expected ',' or '}' in object at offset " + (i - 1));
      }
    }
  }

  private java.util.List<Object> array(int depth) {
    if (depth >= MAX_DEPTH) {
      throw new IllegalArgumentException("JSON nesting exceeds " + MAX_DEPTH + " (possible DoS)");
    }
    expect('[');
    java.util.List<Object> list = new java.util.ArrayList<>();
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
        throw new IllegalArgumentException("expected ',' or ']' in array at offset " + (i - 1));
      }
    }
  }

  private String string() {
    expect('"');
    // Fast path: scan for the first backslash or closing quote. A string with no escapes is
    // sliced directly — no StringBuilder, no per-character loop. Anything else (an escape, or a
    // truncated string with neither) falls through to the loop below, which reports the same
    // errors as before.
    int start = i;
    int j = start;
    while (j < s.length() && s.charAt(j) != '\\' && s.charAt(j) != '"') {
      if (s.charAt(j) < 0x20) {
        throw new IllegalArgumentException("Unescaped control character in JSON string");
      }
      j++;
    }
    if (j < s.length() && s.charAt(j) == '"') {
      i = j + 1;
      return s.substring(start, j);
    }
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
          case 'u' -> {
            if (i + 4 > s.length()) {
              throw new IllegalArgumentException("truncated \\u escape");
            }
            int code = 0;
            for (int k = 0; k < 4; k++) {
              code = (code << 4) | asciiHexNibble(s.charAt(i + k));
            }
            b.append((char) code);
            i += 4;
          }
          default -> throw new IllegalArgumentException("bad escape \\" + e);
        }
      } else if (c < 0x20) {
        throw new IllegalArgumentException("Unescaped control character in JSON string");
      } else {
        b.append(c);
      }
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
    }
    if (i == start) {
      throw new IllegalArgumentException("unexpected character '" + s.charAt(i) + "' at " + i);
    }
    String token = s.substring(start, i);
    if (!STRICT_NUMBER.matcher(token).matches()) {
      throw new IllegalArgumentException("Malformed JSON number: " + token);
    }
    // Integral numbers are kept as Long (exact). Mithril carries integral lovelace stakes
    // (per-signer + the AVK total_stake): the registered total is ~4.4e15 today (< 2^53), but kept
    // as Long — not double — so it stays exact if it grows past 2^53 (9.0e15), where a double would
    // start rounding. The verifier consumes these as long (Lottery over BigInteger, AVK
    // stake_be64).
    // Beyond Long.MAX_VALUE the parser keeps its documented Double fallback (no Mithril field
    // is ever this large). Fractional numbers (e.g. phi_f, genesis rationals) are BigDecimal:
    // exact decimal digits, so high-precision decimals (>15-17 digits) survive without the double
    // rounding that used to corrupt ConwayGenesis.unitInterval / ShelleyGenesis rationals.
    // The token copy above also feeds the BigDecimal path and the Double fallback below.
    if (integral) {
      try {
        return Long.parseLong(s, start, i, 10);
      } catch (NumberFormatException tooBig) {
        return Double.parseDouble(s.substring(start, i));
      }
    }
    try {
      return new BigDecimal(token);
    } catch (NumberFormatException bad) {
      throw new IllegalArgumentException("Invalid number: " + token, bad);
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
    throw new IllegalArgumentException("invalid literal at offset " + i);
  }

  private Object literalNull() {
    if (s.startsWith("null", i)) {
      i += 4;
      return null;
    }
    throw new IllegalArgumentException("invalid literal at offset " + i);
  }

  private void ws() {
    while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
      i++;
    }
  }

  private char peek() {
    if (i >= s.length()) {
      throw new IllegalArgumentException("unexpected end of JSON");
    }
    return s.charAt(i);
  }

  private char next() {
    if (i >= s.length()) {
      throw new IllegalArgumentException("unexpected end of JSON");
    }
    return s.charAt(i++);
  }

  private void expect(char c) {
    if (next() != c) {
      throw new IllegalArgumentException("expected '" + c + "' at offset " + (i - 1));
    }
  }
}
