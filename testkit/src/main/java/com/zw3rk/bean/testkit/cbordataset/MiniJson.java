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
package com.zw3rk.bean.testkit.cbordataset;

import com.zw3rk.bean.testkit.ledgerrules.Json;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small JSON reader and string escaper, enough for the dataset's report file. The testkit has no
 * JSON library and the harness needs no more than objects, arrays, strings, integers, booleans and
 * null.
 */
final class MiniJson {

  private final String s;
  private int i;

  private MiniJson(String s) {
    this.s = s;
  }

  /** Parse one JSON document into maps, lists, strings, longs, booleans and null. */
  static Object parse(String text) {
    MiniJson p = new MiniJson(text);
    p.ws();
    Object v = p.value();
    p.ws();
    if (p.i != text.length()) {
      throw new IllegalArgumentException("trailing characters in JSON at " + p.i);
    }
    return v;
  }

  /** {@code s} as a quoted JSON string. */
  static String quote(String s) {
    return Json.quote(s);
  }

  private void ws() {
    while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
      i++;
    }
  }

  private Object value() {
    if (i >= s.length()) {
      throw new IllegalArgumentException("unexpected end of JSON");
    }
    char c = s.charAt(i);
    if (c == '{') {
      return object();
    }
    if (c == '[') {
      return array();
    }
    if (c == '"') {
      return string();
    }
    if (s.startsWith("true", i)) {
      i += 4;
      return Boolean.TRUE;
    }
    if (s.startsWith("false", i)) {
      i += 5;
      return Boolean.FALSE;
    }
    if (s.startsWith("null", i)) {
      i += 4;
      return null;
    }
    return number();
  }

  /**
   * An RFC 8259 integer: {@code -?(0|[1-9][0-9]*)}. The dataset's reports carry integers only, so a
   * fraction or exponent is refused rather than truncated; a leading {@code +} or zero is invalid
   * JSON and is refused too (ZD235).
   */
  private long number() {
    int start = i;
    if (i < s.length() && s.charAt(i) == '-') {
      i++;
    }
    int digits = i;
    while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
      i++;
    }
    if (i == digits) {
      throw new IllegalArgumentException("unexpected character in JSON at " + start);
    }
    if (s.charAt(digits) == '0' && i - digits > 1) {
      throw new IllegalArgumentException("leading zero in JSON number at " + start);
    }
    if (i < s.length() && ".eE".indexOf(s.charAt(i)) >= 0) {
      throw new IllegalArgumentException("non-integer JSON number at " + start);
    }
    try {
      return Long.parseLong(s.substring(start, i));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("JSON integer out of range at " + start, e);
    }
  }

  private Map<String, Object> object() {
    Map<String, Object> m = new LinkedHashMap<>();
    i++;
    ws();
    peekNeeded();
    if (s.charAt(i) == '}') {
      i++;
      return m;
    }
    while (true) {
      ws();
      String k = string();
      ws();
      expect(':');
      ws();
      m.put(k, value());
      ws();
      peekNeeded();
      if (s.charAt(i) == ',') {
        i++;
        continue;
      }
      expect('}');
      return m;
    }
  }

  private List<Object> array() {
    List<Object> l = new ArrayList<>();
    i++;
    ws();
    peekNeeded();
    if (s.charAt(i) == ']') {
      i++;
      return l;
    }
    while (true) {
      ws();
      l.add(value());
      ws();
      peekNeeded();
      if (s.charAt(i) == ',') {
        i++;
        continue;
      }
      expect(']');
      return l;
    }
  }

  /** AD177: a truncated document ends here, as a parse error rather than a raw index error. */
  private void peekNeeded() {
    if (i >= s.length()) {
      throw new IllegalArgumentException("unexpected end of JSON at " + i);
    }
  }

  private void expect(char c) {
    if (i >= s.length() || s.charAt(i) != c) {
      throw new IllegalArgumentException("expected '" + c + "' in JSON at " + i);
    }
    i++;
  }

  private String string() {
    expect('"');
    StringBuilder b = new StringBuilder();
    while (true) {
      if (i >= s.length()) {
        throw new IllegalArgumentException("unterminated JSON string");
      }
      char c = s.charAt(i);
      if (c == '"') {
        break;
      }
      i++;
      if (c < 0x20) {
        throw new IllegalArgumentException("raw control character in JSON string at " + (i - 1));
      }
      if (c != '\\') {
        b.append(c);
        continue;
      }
      if (i >= s.length()) {
        throw new IllegalArgumentException("unterminated JSON escape");
      }
      char e = s.charAt(i++);
      switch (e) {
        case 'n' -> b.append('\n');
        case 'r' -> b.append('\r');
        case 't' -> b.append('\t');
        case 'b' -> b.append('\b');
        case 'f' -> b.append('\f');
        case '"', '\\', '/' -> b.append(e);
        case 'u' -> {
          // Exactly four hex digits: Integer.parseInt would also take a sign (RFC 8259 §7).
          if (i + 4 > s.length()) {
            throw new IllegalArgumentException("truncated \\u escape in JSON at " + i);
          }
          int cp = 0;
          for (int k = 0; k < 4; k++) {
            int d = Character.digit(s.charAt(i + k), 16);
            if (d < 0 || s.charAt(i + k) > 'f') {
              throw new IllegalArgumentException("bad \\u escape in JSON at " + i);
            }
            cp = cp * 16 + d;
          }
          b.append((char) cp);
          i += 4;
        }
        default ->
            throw new IllegalArgumentException("invalid escape \\" + e + " in JSON at " + (i - 1));
      }
    }
    i++;
    return b.toString();
  }
}
