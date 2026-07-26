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
package com.zw3rk.bean.sentry.ingest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Bounded JSON reader local to the Minswap V2 pool-pair HTTP adapter. */
final class PoolPairSnapshotJson {

  static final int MAX_CHARS = 1_048_576;
  static final int MAX_DEPTH = 16;
  static final int MAX_VALUES = 100_000;
  static final int MAX_STRING_CHARS = 512;

  private final String input;
  private int position;
  private int values;

  private PoolPairSnapshotJson(String input) {
    this.input = input;
  }

  static Object parse(String json) {
    Objects.requireNonNull(json, "json");
    if (json.length() > MAX_CHARS) {
      throw new IllegalArgumentException("pool-pair JSON exceeds character limit");
    }
    PoolPairSnapshotJson parser = new PoolPairSnapshotJson(json);
    parser.skipWhitespace();
    Object result = parser.value(0);
    parser.skipWhitespace();
    if (parser.position != json.length()) {
      throw parser.error("trailing characters");
    }
    return result;
  }

  private Object value(int depth) {
    if (++values > MAX_VALUES) {
      throw error("value count exceeds limit");
    }
    if (depth > MAX_DEPTH) {
      throw error("nesting depth exceeds limit");
    }
    skipWhitespace();
    return switch (peek()) {
      case '{' -> object(depth + 1);
      case '[' -> array(depth + 1);
      case '"' -> string();
      case 't', 'f' -> bool();
      case 'n' -> nul();
      default -> number();
    };
  }

  private Map<String, Object> object(int depth) {
    expect('{');
    Map<String, Object> result = new LinkedHashMap<>();
    skipWhitespace();
    if (peek() == '}') {
      position++;
      return result;
    }
    while (true) {
      skipWhitespace();
      String key = string();
      skipWhitespace();
      expect(':');
      result.put(key, value(depth));
      skipWhitespace();
      char separator = next();
      if (separator == '}') {
        return result;
      }
      if (separator != ',') {
        throw error("expected ',' or '}'");
      }
    }
  }

  private List<Object> array(int depth) {
    expect('[');
    List<Object> result = new ArrayList<>();
    skipWhitespace();
    if (peek() == ']') {
      position++;
      return result;
    }
    while (true) {
      result.add(value(depth));
      skipWhitespace();
      char separator = next();
      if (separator == ']') {
        return result;
      }
      if (separator != ',') {
        throw error("expected ',' or ']'");
      }
    }
  }

  private String string() {
    expect('"');
    StringBuilder result = new StringBuilder();
    while (true) {
      char character = next();
      if (character == '"') {
        return result.toString();
      }
      if (character < 0x20) {
        throw error("unescaped control character");
      }
      if (character == '\\') {
        character = next();
        switch (character) {
          case '"', '\\', '/' -> result.append(character);
          case 'b' -> result.append('\b');
          case 'f' -> result.append('\f');
          case 'n' -> result.append('\n');
          case 'r' -> result.append('\r');
          case 't' -> result.append('\t');
          case 'u' -> {
            if (position + 4 > input.length()) {
              throw error("truncated unicode escape");
            }
            try {
              result.append((char) Integer.parseInt(input.substring(position, position + 4), 16));
            } catch (NumberFormatException exception) {
              throw error("invalid unicode escape");
            }
            position += 4;
          }
          default -> throw error("invalid escape");
        }
      } else {
        result.append(character);
      }
      if (result.length() > MAX_STRING_CHARS) {
        throw error("string exceeds character limit");
      }
    }
  }

  private Object number() {
    int start = position;
    while (position < input.length() && "+-0123456789.eE".indexOf(input.charAt(position)) >= 0) {
      position++;
    }
    String encoded = input.substring(start, position);
    if (encoded.isEmpty()) {
      throw error("expected value");
    }
    try {
      if (encoded.indexOf('.') < 0 && encoded.indexOf('e') < 0 && encoded.indexOf('E') < 0) {
        return Long.parseLong(encoded);
      }
      return Double.parseDouble(encoded);
    } catch (NumberFormatException exception) {
      throw error("invalid number");
    }
  }

  private Boolean bool() {
    if (input.startsWith("true", position)) {
      position += 4;
      return Boolean.TRUE;
    }
    if (input.startsWith("false", position)) {
      position += 5;
      return Boolean.FALSE;
    }
    throw error("expected boolean");
  }

  private Object nul() {
    if (input.startsWith("null", position)) {
      position += 4;
      return null;
    }
    throw error("expected null");
  }

  private void skipWhitespace() {
    while (position < input.length() && Character.isWhitespace(input.charAt(position))) {
      position++;
    }
  }

  private char peek() {
    if (position >= input.length()) {
      throw error("unexpected end of input");
    }
    return input.charAt(position);
  }

  private char next() {
    char result = peek();
    position++;
    return result;
  }

  private void expect(char expected) {
    if (next() != expected) {
      throw error("expected '" + expected + "'");
    }
  }

  private IllegalArgumentException error(String message) {
    return new IllegalArgumentException(
        "pool-pair JSON parse error at " + position + ": " + message);
  }
}
