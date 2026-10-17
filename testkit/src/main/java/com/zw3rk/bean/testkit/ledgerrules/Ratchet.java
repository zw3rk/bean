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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The exact-equality ratchet of the ledger-rules report: one JSON object, fixture id to what bean
 * did (its observed predicate name, or {@code Accepted}). A run must reproduce the file exactly. A
 * fixture that starts to behave differently, in either direction, changes a value and fails the run
 * until the change is reviewed and the file is rewritten on purpose.
 *
 * <p>The file holds only five-digit ids and bean's own output strings. It carries no fixture title,
 * description, category or bytes.
 */
public final class Ratchet {

  /** The value shown in {@link #diff} for an id that one side lacks. */
  public static final String ABSENT = "<absent>";

  private Ratchet() {}

  /** Read a ratchet file: a JSON object whose values are all strings. */
  public static Map<String, String> read(Path file) {
    String text;
    try {
      text = Files.readString(file, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException("cannot read ratchet " + file, e);
    }
    Object parsed = Json.parse(text);
    if (!(parsed instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("ratchet " + file + " is not a JSON object");
    }
    Map<String, String> out = new TreeMap<>();
    for (Map.Entry<?, ?> e : m.entrySet()) {
      if (!(e.getKey() instanceof String k) || !(e.getValue() instanceof String v)) {
        throw new IllegalArgumentException("ratchet " + file + ": every value must be a string");
      }
      out.put(k, v);
    }
    return out;
  }

  /** Write {@code entries} sorted by id, two-space indent, one entry per line, final newline. */
  public static void write(Path file, Map<String, String> entries) {
    StringBuilder sb = new StringBuilder("{\n");
    int n = 0;
    for (Map.Entry<String, String> e : new TreeMap<>(entries).entrySet()) {
      sb.append("  ").append(Json.quote(e.getKey())).append(": ").append(Json.quote(e.getValue()));
      sb.append(++n < entries.size() ? ",\n" : "\n");
    }
    sb.append("}\n");
    try {
      Path parent = file.toAbsolutePath().getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException("cannot write ratchet " + file, e);
    }
  }

  /**
   * Every difference between the committed ratchet and this run, sorted by id, as {@code id:
   * ratchet=X observed=Y}. Empty when the two are equal.
   */
  public static List<String> diff(Map<String, String> ratchet, Map<String, String> observed) {
    Map<String, String> ids = new TreeMap<>();
    ratchet.keySet().forEach(k -> ids.put(k, k));
    observed.keySet().forEach(k -> ids.put(k, k));
    List<String> out = new ArrayList<>();
    for (String id : ids.keySet()) {
      String a = ratchet.get(id);
      String b = observed.get(id);
      if (a == null || b == null || !a.equals(b)) {
        out.add(
            id + ": ratchet=" + (a == null ? ABSENT : a) + " observed=" + (b == null ? ABSENT : b));
      }
    }
    return out;
  }
}
