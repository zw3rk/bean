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

import com.zw3rk.bean.index.backfill.ClickHouseClient;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Reads the current failed anchor set from {@code sentry.metadata_anchor} for the {@link
 * AnchorRetryJob} (ADR-0036 §2 — the failure set comes from ClickHouse, never the possibly-empty
 * projection). It collapses the {@code ReplacingMergeTree} to the <em>latest</em> verdict per sort
 * key (via {@code argMax(…, updated_at)}) and keeps only {@code UNFETCHABLE}/{@code MISMATCH} with
 * a non-empty URL — so an anchor a prior pass already resolved to OK is <b>not</b> re-hit. The
 * earliest {@code first_seen_onchain} is carried so the re-emit can preserve it.
 */
public final class ClickHouseFailedAnchorSource implements AnchorRetryJob.FailedAnchorSource {

  private final ClickHouseClient client;
  private final String network; // "" ⇒ all networks

  public ClickHouseFailedAnchorSource(ClickHouseClient client, String network) {
    this.client = Objects.requireNonNull(client, "client");
    this.network = network == null ? "" : network;
  }

  private String sql() {
    String networkFilter = network.isEmpty() ? "" : " AND network = '" + network + "'";
    // ClickHouse 24.3's analyzer rejects BOTH (a) an outer WHERE over a subquery's argMax alias
    // and (b) a SELECT alias that shadows a raw column named in WHERE/HAVING (Code 184
    // ILLEGAL_AGGREGATION). So: the INNER query aliases argMax(anchor_url) AS `url` (distinct from
    // the raw `anchor_url` filtered in WHERE) and applies the verdict filter as a HAVING on the
    // GROUP BY aggregate; the OUTER query is a plain rename (url -> anchor_url, no aggregation) so
    // the JSONEachRow field the parser reads stays `anchor_url`. Validated live (4997 mainnet rows).
    return "SELECT network, anchor_kind, subject_id, url AS anchor_url, anchor_hash, first_seen FROM ("
        + "SELECT network, anchor_kind, subject_id, anchor_hash,"
        + " argMax(anchor_url, updated_at) AS url,"
        + " toUnixTimestamp(min(first_seen_onchain)) AS first_seen"
        + " FROM sentry.metadata_anchor"
        + " WHERE anchor_url != ''"
        + networkFilter
        + " GROUP BY network, anchor_kind, subject_id, anchor_hash"
        + " HAVING argMax(hash_verified, updated_at) IN ('UNFETCHABLE','MISMATCH')"
        + ") FORMAT JSONEachRow";
  }

  @Override
  public List<AnchorRetryJob.FailedAnchor> readFailedAnchors() {
    String body = client.query(sql());
    List<AnchorRetryJob.FailedAnchor> out = new ArrayList<>();
    for (String line : body.split("\n")) {
      if (line.isBlank()) {
        continue;
      }
      Map<String, String> obj = parseFlatObject(line);
      long firstSeen = 0L;
      String fs = obj.get("first_seen");
      if (fs != null && !fs.isBlank()) {
        firstSeen = Long.parseLong(fs.trim());
      }
      out.add(
          new AnchorRetryJob.FailedAnchor(
              obj.getOrDefault("network", ""),
              obj.getOrDefault("anchor_kind", ""),
              obj.getOrDefault("subject_id", ""),
              obj.getOrDefault("anchor_url", ""),
              obj.getOrDefault("anchor_hash", ""),
              firstSeen));
    }
    return out;
  }

  // ── A minimal flat-JSON-object parser ─────────────────────────────────────────────────────────
  // The SELECT projects only scalar columns, so one JSONEachRow line is a flat object of quoted
  // strings + bare numbers. This handles the string escapes ClickHouse emits (anchor_url can carry
  // quotes/backslashes) without pulling in a JSON dependency.

  private static Map<String, String> parseFlatObject(String line) {
    Map<String, String> map = new HashMap<>();
    int i = line.indexOf('{');
    if (i < 0) {
      return map;
    }
    i++; // past '{'
    int n = line.length();
    while (i < n) {
      i = skipSeparators(line, i);
      if (i >= n || line.charAt(i) == '}') {
        break;
      }
      if (line.charAt(i) != '"') {
        break; // malformed — stop defensively
      }
      StringBuilder key = new StringBuilder();
      i = parseString(line, i, key);
      i = skipToValue(line, i);
      if (i >= n) {
        break;
      }
      String value;
      if (line.charAt(i) == '"') {
        StringBuilder vb = new StringBuilder();
        i = parseString(line, i, vb);
        value = vb.toString();
      } else {
        int start = i;
        while (i < n && line.charAt(i) != ',' && line.charAt(i) != '}') {
          i++;
        }
        value = line.substring(start, i).trim();
      }
      map.put(key.toString(), value);
    }
    return map;
  }

  private static int skipSeparators(String s, int i) {
    while (i < s.length()) {
      char c = s.charAt(i);
      if (c == ' ' || c == ',' || c == '\t' || c == '\r' || c == '\n') {
        i++;
      } else {
        break;
      }
    }
    return i;
  }

  private static int skipToValue(String s, int i) {
    while (i < s.length()) {
      char c = s.charAt(i);
      if (c == ' ' || c == ':' || c == '\t') {
        i++;
      } else {
        break;
      }
    }
    return i;
  }

  /**
   * Parse a JSON string starting at {@code s.charAt(i) == '"'}; returns the index past the close.
   */
  private static int parseString(String s, int i, StringBuilder out) {
    i++; // past the opening quote
    int n = s.length();
    while (i < n) {
      char c = s.charAt(i++);
      if (c == '"') {
        break;
      }
      if (c == '\\' && i < n) {
        char e = s.charAt(i++);
        switch (e) {
          case '"' -> out.append('"');
          case '\\' -> out.append('\\');
          case '/' -> out.append('/');
          case 'n' -> out.append('\n');
          case 'r' -> out.append('\r');
          case 't' -> out.append('\t');
          case 'b' -> out.append('\b');
          case 'f' -> out.append('\f');
          case 'u' -> {
            out.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
            i += 4;
          }
          default -> out.append(e);
        }
      } else {
        out.append(c);
      }
    }
    return i;
  }
}
