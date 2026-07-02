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
package com.zw3rk.bean.index.http.scan;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A tiny, dependency-free JSON <b>reader</b> — the mirror of the production write-only {@link
 * com.zw3rk.bean.index.http.Json} builder — used only by the golden-vectors test to parse
 * both the golden fixture files and the reshapers' JSON output into a comparable tree. Keeping it
 * test-local honors ADR-0011 (no runtime JSON dependency); the reshapers never parse.
 *
 * <p>The parse tree uses plain JDK types so the comparison stays trivial:
 *
 * <ul>
 *   <li>object → {@link LinkedHashMap}&lt;String,Object&gt; (insertion order preserved)
 *   <li>array → {@link ArrayList}&lt;Object&gt;
 *   <li>string → {@link String}
 *   <li>number → {@link BigDecimal} (so {@code 5001000} and {@code 0.0577} compare numerically)
 *   <li>boolean → {@link Boolean}
 *   <li>null → the sentinel {@link #NULL} (distinct from an absent key or a Java {@code null})
 * </ul>
 */
final class MiniJson {

  /** The parsed value of a JSON {@code null} — a distinct sentinel, never a Java {@code null}. */
  static final Object NULL = new Object();

  private final String s;
  private int i;

  private MiniJson(String s) {
    this.s = s;
  }

  /** Parse a complete JSON document; throws {@link IllegalArgumentException} on malformed input. */
  static Object parse(String json) {
    MiniJson p = new MiniJson(json);
    p.ws();
    Object v = p.value();
    p.ws();
    if (p.i != p.s.length()) {
      throw p.err("trailing content");
    }
    return v;
  }

  private Object value() {
    char c = peek();
    return switch (c) {
      case '{' -> object();
      case '[' -> array();
      case '"' -> string();
      case 't', 'f' -> bool();
      case 'n' -> nul();
      default -> number();
    };
  }

  private Map<String, Object> object() {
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
      m.put(key, value());
      ws();
      char c = next();
      if (c == '}') {
        return m;
      }
      if (c != ',') {
        throw err("expected ',' or '}'");
      }
    }
  }

  private List<Object> array() {
    expect('[');
    List<Object> a = new ArrayList<>();
    ws();
    if (peek() == ']') {
      i++;
      return a;
    }
    while (true) {
      ws();
      a.add(value());
      ws();
      char c = next();
      if (c == ']') {
        return a;
      }
      if (c != ',') {
        throw err("expected ',' or ']'");
      }
    }
  }

  private String string() {
    expect('"');
    StringBuilder sb = new StringBuilder();
    while (true) {
      char c = next();
      if (c == '"') {
        return sb.toString();
      }
      if (c == '\\') {
        char e = next();
        switch (e) {
          case '"' -> sb.append('"');
          case '\\' -> sb.append('\\');
          case '/' -> sb.append('/');
          case 'n' -> sb.append('\n');
          case 'r' -> sb.append('\r');
          case 't' -> sb.append('\t');
          case 'b' -> sb.append('\b');
          case 'f' -> sb.append('\f');
          case 'u' -> {
            String hex = s.substring(i, i + 4);
            i += 4;
            sb.append((char) Integer.parseInt(hex, 16));
          }
          default -> throw err("bad escape \\" + e);
        }
      } else {
        sb.append(c);
      }
    }
  }

  private Object bool() {
    if (s.startsWith("true", i)) {
      i += 4;
      return Boolean.TRUE;
    }
    if (s.startsWith("false", i)) {
      i += 5;
      return Boolean.FALSE;
    }
    throw err("bad literal");
  }

  private Object nul() {
    if (s.startsWith("null", i)) {
      i += 4;
      return NULL;
    }
    throw err("bad literal");
  }

  private BigDecimal number() {
    int start = i;
    while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
      i++;
    }
    if (i == start) {
      throw err("expected a value");
    }
    return new BigDecimal(s.substring(start, i));
  }

  // ---- lexing helpers --------------------------------------------------------------------------

  private void ws() {
    while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
      i++;
    }
  }

  private char peek() {
    if (i >= s.length()) {
      throw err("unexpected end of input");
    }
    return s.charAt(i);
  }

  private char next() {
    char c = peek();
    i++;
    return c;
  }

  private void expect(char c) {
    if (next() != c) {
      throw err("expected '" + c + "'");
    }
  }

  private IllegalArgumentException err(String msg) {
    return new IllegalArgumentException("JSON parse error at " + i + ": " + msg);
  }
}
