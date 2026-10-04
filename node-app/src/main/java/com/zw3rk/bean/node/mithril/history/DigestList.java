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
package com.zw3rk.bean.node.mithril.history;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The Mithril aggregator's <b>certified digest list</b> — the flat {@code [{immutable_file_name,
 * digest}, ...]} JSON array {@code GET /artifact/cardano-database/digests} (or its {@code .tar.zst}
 * mirror) returns — parsed into a lookup bean's history backfill (MW4, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §5 MW4) checks every downloaded
 * immutable file against before trusting it.
 *
 * <p>This is deliberately a tiny, standalone parser rather than a call into {@code
 * com.zw3rk.bean.node.mithril.CardanoDatabaseDigests} (same shape, package-private there): MW4
 * owns only new files in its own {@code history} package, and {@code CardanoDatabaseDigests}'s
 * parser and {@code Entry} record are package-private to a package this workstream does not own.
 */
public final class DigestList {

  private DigestList() {}

  /**
   * Parse the digests JSON into a {@code "NNNNN.chunk" -> lowercase-hex-SHA-256} map. Throws {@link
   * IllegalArgumentException} on anything that is not the documented shape — a backfill must never
   * silently treat a malformed digest list as "no digests to check against".
   */
  public static Map<String, String> parse(byte[] digestsJson) {
    Object root = DiagnosticsJson.parse(new String(digestsJson, StandardCharsets.UTF_8));
    if (!(root instanceof List<?> list)) {
      throw new IllegalArgumentException("digests JSON must be a top-level array");
    }
    Map<String, String> out = new HashMap<>(list.size() * 2);
    for (Object o : list) {
      if (!(o instanceof Map<?, ?> obj)) {
        throw new IllegalArgumentException("digests entry must be an object");
      }
      Object name = obj.get("immutable_file_name");
      Object digest = obj.get("digest");
      if (!(name instanceof String fileName) || !(digest instanceof String digestHex)) {
        throw new IllegalArgumentException("digests entry missing immutable_file_name/digest");
      }
      out.put(fileName, digestHex.toLowerCase(java.util.Locale.ROOT));
    }
    return out;
  }

  /**
   * Require that {@code actualDigestHex} (the backfill's own {@code SHA-256} of a downloaded file,
   * lowercase hex) matches the certified entry for {@code fileName}. Fail-closed: a missing entry
   * is as fatal as a mismatched one — a digest list that does not cover a file the backfill is
   * about to trust is not evidence of anything.
   */
  public static void verify(Map<String, String> digests, String fileName, String actualDigestHex) {
    String expected = digests.get(fileName);
    if (expected == null) {
      throw new IllegalStateException(
          "no certified digest for " + fileName + " — refusing to trust an unverified file");
    }
    String actual = actualDigestHex.toLowerCase(java.util.Locale.ROOT);
    if (!expected.equals(actual)) {
      throw new IllegalStateException(
          "digest mismatch for "
              + fileName
              + ": certified="
              + expected
              + " actual="
              + actual
              + " — the downloaded file does not match the certified digest list");
    }
  }
}
