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
package com.zw3rk.bean.index.projection;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.index.http.JsonParser;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Semantic comparison helpers for JSONEachRow projection goldens. */
public final class JsonEachRowGolden {

  private JsonEachRowGolden() {}

  public static List<String> linesFor(List<ProjectionRow> rows, TableSpec table) {
    return rows.stream()
        .filter(row -> row.table().equals(table))
        .map(ProjectionRow::jsonLine)
        .toList();
  }

  public static void assertResource(String resource, List<String> actualLines) throws IOException {
    InputStream in =
        Thread.currentThread().getContextClassLoader().getResourceAsStream(resource);
    if (in == null) {
      fail(
          "missing JSONEachRow golden resource "
              + resource
              + "\nactual lines:\n"
              + String.join("\n", actualLines));
    }
    try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, UTF_8))) {
      assertSemanticLines(reader.lines().toList(), actualLines, resource);
    }
  }

  public static void assertSemanticLines(
      List<String> expectedLines, List<String> actualLines, String label) {
    assertEquals(canonicalLines(expectedLines), canonicalLines(actualLines), label);
  }

  private static List<String> canonicalLines(List<String> lines) {
    return lines.stream()
        .map(String::trim)
        .filter(line -> !line.isEmpty())
        .map(JsonParser::parse)
        .map(JsonEachRowGolden::canonical)
        .sorted()
        .toList();
  }

  private static String canonical(Object value) {
    if (value == null) {
      return "null";
    }
    if (value instanceof String s) {
      return Json.string(s);
    }
    if (value instanceof Number || value instanceof Boolean) {
      return value.toString();
    }
    if (value instanceof List<?> list) {
      List<String> items = new ArrayList<>(list.size());
      for (Object item : list) {
        items.add(canonical(item));
      }
      return "[" + String.join(",", items) + "]";
    }
    if (value instanceof Map<?, ?> map) {
      List<? extends Map.Entry<?, ?>> entries =
          map.entrySet().stream()
              .sorted(Comparator.comparing(entry -> String.valueOf(entry.getKey())))
              .toList();
      List<String> fields = new ArrayList<>(entries.size());
      for (Map.Entry<?, ?> entry : entries) {
        fields.add(
            Json.string(String.valueOf(entry.getKey())) + ":" + canonical(entry.getValue()));
      }
      return "{" + String.join(",", fields) + "}";
    }
    throw new IllegalArgumentException("unsupported JSON value " + value.getClass());
  }
}
