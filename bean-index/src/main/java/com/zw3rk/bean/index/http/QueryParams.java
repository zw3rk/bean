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

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Parse a raw URL query string the same way for every {@link QueryHttpTransport}. Both transports
 * marshal their raw query through this so a route reads identical parameters regardless of transport
 * — crucially including <b>valueless</b> parameters ({@code ?unspent}), which Kupo's filters key on
 * by presence but Helidon's own parser drops. Semantics:
 *
 * <ul>
 *   <li>percent-decoded keys and values (UTF-8);
 *   <li><b>first value wins</b> on a repeated key (matching the {@code first()} contract);
 *   <li>a valueless key ({@code ?k}) or an empty value ({@code ?k=}) is <b>present</b> with value
 *       {@code ""} — distinct from absent (a lookup returns {@code null} for absent).
 * </ul>
 */
final class QueryParams {

  private QueryParams() {}

  /** Parse {@code rawQuery} (no leading {@code ?}; may be null/empty) into a first-wins map. */
  static Map<String, String> parse(String rawQuery) {
    Map<String, String> map = new HashMap<>();
    if (rawQuery == null || rawQuery.isEmpty()) {
      return map;
    }
    for (String pair : rawQuery.split("&")) {
      if (pair.isEmpty()) {
        continue;
      }
      int eq = pair.indexOf('=');
      String key = decode(eq < 0 ? pair : pair.substring(0, eq));
      String val = eq < 0 ? "" : decode(pair.substring(eq + 1));
      map.putIfAbsent(key, val); // first value wins
    }
    return map;
  }

  private static String decode(String s) {
    return URLDecoder.decode(s, StandardCharsets.UTF_8);
  }
}
