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
package com.zw3rk.bean.node.forge;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * A deliberately tiny hand JSON check — <em>not</em> a parser — matching the cardano-bean style of
 * avoiding a heavy JSON dependency for a couple of targeted field probes. It does exactly enough to
 * let the oracles tell three cases apart:
 *
 * <ul>
 *   <li>a <b>well-formed</b> response that <b>contains</b> the field we want ⇒ a positive answer;
 *   <li>a <b>well-formed</b> response that <b>lacks</b> it ⇒ an authoritative negative;
 *   <li>a <b>malformed</b> response (truncated / not JSON-shaped) ⇒ inconclusive (UNKNOWN).
 * </ul>
 *
 * <p>Well-formedness is judged only by the outermost bracket pair (a real body from Koios/KleioScan
 * is a top-level array/object); a body that does not open and close with a matching bracket is
 * treated as malformed rather than trusted. Field probes tolerate arbitrary JSON whitespace around
 * the colon.
 */
final class JsonLite {

  private JsonLite() {}

  /**
   * True if {@code body} is a JSON array — trimmed, opens with {@code [} and closes with {@code ]}.
   */
  static boolean wellFormedArray(String body) {
    String t = body == null ? "" : body.strip();
    return t.length() >= 2 && t.charAt(0) == '[' && t.charAt(t.length() - 1) == ']';
  }

  /** True if {@code body} is a JSON object or array with a matching outermost bracket pair. */
  static boolean wellFormedObjectOrArray(String body) {
    String t = body == null ? "" : body.strip();
    if (t.length() < 2) {
      return false;
    }
    char open = t.charAt(0);
    char close = t.charAt(t.length() - 1);
    return (open == '{' && close == '}') || (open == '[' && close == ']');
  }

  /**
   * True if {@code body} has a {@code "key": <number>} member (any JSON number, incl. negative).
   */
  static boolean hasNumberField(String body, String key) {
    if (body == null) {
      return false;
    }
    return Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*-?\\d").matcher(body).find();
  }

  /**
   * True if {@code body} has a {@code "key": "<any string>"} member — a presence probe, no value
   * match. Lets an oracle tell "a canonical block with a DIFFERENT hash" (authoritative) apart
   * from a hash-less error body like {@code {"error":"unknown_network"}} (inconclusive, WP13).
   */
  static boolean hasStringKey(String body, String key) {
    if (body == null) {
      return false;
    }
    return Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"").matcher(body).find();
  }

  /**
   * True if {@code body} has a {@code "key": "value"} string member, matching {@code value}
   * case-insensitively (hashes are hex, so case must not matter).
   */
  static boolean hasStringField(String body, String key, String value) {
    if (body == null) {
      return false;
    }
    return Pattern.compile(
            "\"" + Pattern.quote(key) + "\"\\s*:\\s*\"" + Pattern.quote(value) + "\"",
            Pattern.CASE_INSENSITIVE)
        .matcher(body.toLowerCase(Locale.ROOT))
        .find();
  }
}
