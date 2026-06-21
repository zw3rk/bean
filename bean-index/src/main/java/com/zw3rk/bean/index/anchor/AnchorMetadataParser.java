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
package com.zw3rk.bean.index.anchor;

import com.zw3rk.bean.index.http.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Extracts the human-facing labels (ticker / name / homepage) from a verified anchor document, to
 * fill the {@code metadata_anchor} row's convenience fields (Workstream E, item 3). Pool metadata
 * is CIP-6 ({@code {name, ticker, homepage, description}}); DRep metadata is CIP-119 (a JSON-LD
 * whose {@code givenName} may be a bare string or a {@code {"@value": …}} object, at the top level
 * or under {@code body}). Best-effort: malformed or unknown shapes leave the labels empty — they
 * are a display nicety, never a gate.
 */
@FunctionalInterface
public interface AnchorMetadataParser {

  /**
   * Parse the verified blob for {@code kind} into display labels (any field may be {@code null}).
   */
  Parsed parse(String kind, byte[] bytes);

  /** Extracted display labels; any may be {@code null} when absent. */
  record Parsed(String ticker, String name, String homepage) {
    static final Parsed EMPTY = new Parsed(null, null, null);
  }

  /** No parsing — every label stays empty (back-compat default). */
  static AnchorMetadataParser none() {
    return (kind, bytes) -> Parsed.EMPTY;
  }

  /** Parse pool (CIP-6) and DRep (CIP-119) metadata; other kinds yield no labels. */
  static AnchorMetadataParser standard() {
    return (kind, bytes) -> {
      Object json;
      try {
        json = JsonParser.parse(new String(bytes, StandardCharsets.UTF_8));
      } catch (RuntimeException e) {
        return Parsed.EMPTY; // malformed metadata — labels just stay empty
      }
      if (!(json instanceof Map<?, ?> m)) {
        return Parsed.EMPTY;
      }
      return switch (kind) {
        case "pool" -> new Parsed(str(m, "ticker"), str(m, "name"), str(m, "homepage"));
        case "drep" -> new Parsed(null, drepGivenName(m), str(m, "homepage"));
        default -> Parsed.EMPTY;
      };
    };
  }

  private static String str(Map<?, ?> m, String key) {
    return m.get(key) instanceof String s ? s : null;
  }

  /**
   * CIP-119 DRep name: {@code givenName} (top level or under {@code body}), bare or {@code @value}.
   */
  private static String drepGivenName(Map<?, ?> m) {
    Map<?, ?> source = m.get("body") instanceof Map<?, ?> body ? body : m;
    Object givenName = source.get("givenName");
    if (givenName instanceof String s) {
      return s;
    }
    if (givenName instanceof Map<?, ?> v && v.get("@value") instanceof String s) {
      return s;
    }
    return null;
  }
}
