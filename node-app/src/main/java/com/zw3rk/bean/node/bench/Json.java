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
package com.zw3rk.bean.node.bench;

import java.util.List;
import java.util.Map;

/**
 * A minimal, dependency-free JSON <b>writer</b> — just enough to emit the benchmark harness's
 * machine-parseable output (the corpus {@code manifest.json} mirror and the replay metrics
 * document, both consumed by {@code jq} in {@code scripts/bench-compare.sh}).
 *
 * <p>Only a writer is needed: the corpus's source of truth on the Java side is a binary index
 * ({@link BlockCorpus}), so nothing here is ever parsed back in Java. The value model mirrors the
 * {@code plutus-uplc} {@code MiniJson} reader so the two are symmetric: {@link Map}{@code
 * <String,Object>} (objects, emitted in insertion order — use {@link java.util.LinkedHashMap}),
 * {@link List}{@code <Object>} (arrays), {@link String}, {@link Number}, {@link Boolean}, or {@code
 * null}.
 *
 * <p>This is deliberately tiny: cardano-bean carries no JSON dependency (only crypto is a runtime
 * dep). Numbers are emitted faithfully — integral {@link Long}/{@link Integer} as integers, {@link
 * Double} via {@link Double#toString} (callers round rates before handing them in if they want
 * fixed precision). Non-finite doubles are rejected (not valid JSON).
 */
public final class Json {

  private Json() {}

  /** Serialize a value tree (Map / List / String / Number / Boolean / null) to JSON. */
  public static String write(Object value) {
    StringBuilder sb = new StringBuilder(256);
    writeValue(sb, value);
    return sb.toString();
  }

  private static void writeValue(StringBuilder sb, Object value) {
    switch (value) {
      case null -> sb.append("null");
      case Map<?, ?> m -> writeObject(sb, m);
      case List<?> a -> writeArray(sb, a);
      case String s -> writeString(sb, s);
      case Boolean b -> sb.append(b.booleanValue() ? "true" : "false");
      case Double d -> writeDouble(sb, d);
      case Float f -> writeDouble(sb, f.doubleValue());
      case Number n -> sb.append(n.toString()); // Long/Integer/Short/Byte/BigInteger: integral
      default ->
          throw new IllegalArgumentException("unsupported JSON value type: " + value.getClass());
    }
  }

  private static void writeObject(StringBuilder sb, Map<?, ?> m) {
    sb.append('{');
    boolean first = true;
    for (Map.Entry<?, ?> e : m.entrySet()) {
      if (!first) sb.append(',');
      first = false;
      if (!(e.getKey() instanceof String key)) {
        throw new IllegalArgumentException("JSON object keys must be String");
      }
      writeString(sb, key);
      sb.append(':');
      writeValue(sb, e.getValue());
    }
    sb.append('}');
  }

  private static void writeArray(StringBuilder sb, List<?> a) {
    sb.append('[');
    for (int i = 0; i < a.size(); i++) {
      if (i > 0) sb.append(',');
      writeValue(sb, a.get(i));
    }
    sb.append(']');
  }

  private static void writeDouble(StringBuilder sb, double d) {
    if (Double.isNaN(d) || Double.isInfinite(d)) {
      throw new IllegalArgumentException("non-finite double is not valid JSON: " + d);
    }
    sb.append(Double.toString(d));
  }

  private static void writeString(StringBuilder sb, String s) {
    sb.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\b' -> sb.append("\\b");
        case '\f' -> sb.append("\\f");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    sb.append('"');
  }
}
