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
package com.zw3rk.bean.node.wallet;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A minimal strict JSON value parser: objects, arrays, strings (with escapes, including the {@code
 * uXXXX} escape), numbers (kept as their literal for exact {@link BigDecimal} conversion), {@code
 * true}, {@code false} and {@code null}. No duplicate-key check beyond last-wins, no depth limit
 * beyond the call stack — it reads {@code cardano-cli query pool-state} dumps, which are small and
 * trusted operator input, not adversarial wire data.
 *
 * <p>Like {@code PoolKeys} and {@code TextEnvelopes}, this avoids a JSON dependency (node-app keeps
 * runtime deps to crypto only).
 */
final class Json {

  private Json() {}

  /** Parse a whole document; trailing garbage after the value is refused. */
  static Object parse(String document) {
    Parser p = new Parser(document);
    Object value = p.value();
    p.whitespace();
    if (!p.end()) {
      throw new IllegalArgumentException("trailing characters after JSON value");
    }
    return value;
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> object(Object value, String what) {
    if (value instanceof Map<?, ?> map) {
      return (Map<String, Object>) map;
    }
    throw new IllegalArgumentException(what + " is not a JSON object");
  }

  static List<Object> array(Object value, String what) {
    if (value instanceof List<?> list) {
      @SuppressWarnings("unchecked")
      List<Object> out = (List<Object>) list;
      return out;
    }
    throw new IllegalArgumentException(what + " is not a JSON array");
  }

  static String string(Object value, String what) {
    if (value instanceof String text) {
      return text;
    }
    throw new IllegalArgumentException(what + " is not a JSON string");
  }

  static BigDecimal number(Object value, String what) {
    if (value instanceof BigDecimal number) {
      return number;
    }
    throw new IllegalArgumentException(what + " is not a JSON number");
  }

  private static final class Parser {
    private final String text;
    private int at;

    Parser(String text) {
      this.text = text;
    }

    boolean end() {
      return at >= text.length();
    }

    void whitespace() {
      while (!end()) {
        char c = text.charAt(at);
        if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
          at++;
        } else {
          return;
        }
      }
    }

    Object value() {
      whitespace();
      if (end()) {
        throw new IllegalArgumentException("unexpected end of JSON");
      }
      char c = text.charAt(at);
      return switch (c) {
        case '{' -> object();
        case '[' -> array();
        case '"' -> string();
        case 't' -> literal("true", Boolean.TRUE);
        case 'f' -> literal("false", Boolean.FALSE);
        case 'n' -> literal("null", null);
        default -> number();
      };
    }

    private Map<String, Object> object() {
      Map<String, Object> out = new LinkedHashMap<>();
      at++; // {
      whitespace();
      if (!end() && text.charAt(at) == '}') {
        at++;
        return out;
      }
      while (true) {
        whitespace();
        if (end() || text.charAt(at) != '"') {
          throw new IllegalArgumentException("JSON object key must be a string");
        }
        String key = string();
        whitespace();
        if (end() || text.charAt(at) != ':') {
          throw new IllegalArgumentException("JSON object needs ':' after key");
        }
        at++;
        out.put(key, value());
        whitespace();
        if (end()) {
          throw new IllegalArgumentException("unexpected end of JSON object");
        }
        char c = text.charAt(at++);
        if (c == '}') {
          return out;
        }
        if (c != ',') {
          throw new IllegalArgumentException("JSON object needs ',' or '}'");
        }
      }
    }

    private List<Object> array() {
      List<Object> out = new ArrayList<>();
      at++; // [
      whitespace();
      if (!end() && text.charAt(at) == ']') {
        at++;
        return out;
      }
      while (true) {
        out.add(value());
        whitespace();
        if (end()) {
          throw new IllegalArgumentException("unexpected end of JSON array");
        }
        char c = text.charAt(at++);
        if (c == ']') {
          return out;
        }
        if (c != ',') {
          throw new IllegalArgumentException("JSON array needs ',' or ']'");
        }
      }
    }

    private String string() {
      at++; // opening quote
      StringBuilder out = new StringBuilder();
      while (true) {
        if (end()) {
          throw new IllegalArgumentException("unterminated JSON string");
        }
        char c = text.charAt(at++);
        if (c == '"') {
          return out.toString();
        }
        if (c == '\\') {
          if (end()) {
            throw new IllegalArgumentException("unterminated JSON escape");
          }
          char e = text.charAt(at++);
          switch (e) {
            case '"' -> out.append('"');
            case '\\' -> out.append('\\');
            case '/' -> out.append('/');
            case 'b' -> out.append('\b');
            case 'f' -> out.append('\f');
            case 'n' -> out.append('\n');
            case 'r' -> out.append('\r');
            case 't' -> out.append('\t');
            case 'u' -> {
              if (at + 4 > text.length()) {
                throw new IllegalArgumentException("truncated unicode escape in JSON string");
              }
              try {
                out.append((char) Integer.parseInt(text.substring(at, at + 4), 16));
              } catch (NumberFormatException notHex) {
                throw new IllegalArgumentException("bad unicode escape in JSON string");
              }
              at += 4;
            }
            default -> throw new IllegalArgumentException("bad JSON escape: \\" + e);
          }
        } else if (c < 0x20) {
          throw new IllegalArgumentException("unescaped control character in JSON string");
        } else {
          out.append(c);
        }
      }
    }

    private Object literal(String word, Object value) {
      if (text.startsWith(word, at)) {
        at += word.length();
        return value;
      }
      throw new IllegalArgumentException("bad JSON literal");
    }

    private BigDecimal number() {
      int start = at;
      if (!end() && (text.charAt(at) == '-' || text.charAt(at) == '+')) {
        at++;
      }
      while (!end() && isNumberChar(text.charAt(at))) {
        at++;
      }
      if (at == start) {
        throw new IllegalArgumentException("bad JSON value");
      }
      try {
        return new BigDecimal(text.substring(start, at));
      } catch (NumberFormatException notNumber) {
        throw new IllegalArgumentException("bad JSON number");
      }
    }

    private static boolean isNumberChar(char c) {
      return (c >= '0' && c <= '9') || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-';
    }
  }
}
