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
package com.zw3rk.bean.index.http;

/**
 * A tiny dependency-free JSON writer (ADR-0011 keeps bean-index's runtime deps to crypto only — JSON
 * is plumbing, not a primitive). Sufficient for the index's read APIs: objects, arrays, escaped
 * strings, longs, {@link java.math.BigInteger}s (emitted as JSON numbers), booleans, null, and
 * pre-built raw JSON fragments (nested objects/arrays). Not a parser.
 */
public final class Json {

  private Json() {}

  /** Escape a string into a JSON string literal (with surrounding quotes). */
  public static String string(String s) {
    StringBuilder sb = new StringBuilder(s.length() + 2);
    sb.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        case '\b' -> sb.append("\\b");
        case '\f' -> sb.append("\\f");
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    return sb.append('"').toString();
  }

  public static Obj obj() {
    return new Obj();
  }

  public static Arr arr() {
    return new Arr();
  }

  /** A JSON object builder. */
  public static final class Obj {
    private final StringBuilder sb = new StringBuilder("{");
    private boolean first = true;

    private Obj key(String k) {
      if (!first) {
        sb.append(',');
      }
      first = false;
      sb.append(Json.string(k)).append(':');
      return this;
    }

    public Obj str(String k, String v) {
      return v == null ? nul(k) : key(k).appendRaw(Json.string(v));
    }

    public Obj num(String k, long v) {
      return key(k).appendRaw(Long.toString(v));
    }

    public Obj num(String k, java.math.BigInteger v) {
      return key(k).appendRaw(v.toString());
    }

    public Obj bool(String k, boolean v) {
      return key(k).appendRaw(Boolean.toString(v));
    }

    public Obj nul(String k) {
      return key(k).appendRaw("null");
    }

    /** A field whose value is an already-rendered JSON fragment (object/array). */
    public Obj raw(String k, String rawJson) {
      return key(k).appendRaw(rawJson);
    }

    private Obj appendRaw(String s) {
      sb.append(s);
      return this;
    }

    public String build() {
      return sb.append('}').toString();
    }
  }

  /** A JSON array builder. */
  public static final class Arr {
    private final StringBuilder sb = new StringBuilder("[");
    private boolean first = true;

    /** Append a pre-rendered JSON element (object/array/string/number). */
    public Arr raw(String element) {
      if (!first) {
        sb.append(',');
      }
      first = false;
      sb.append(element);
      return this;
    }

    public Arr str(String element) {
      return raw(Json.string(element));
    }

    public String build() {
      return sb.append(']').toString();
    }
  }
}
