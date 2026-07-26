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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Read/write for the authoritative on-chain adoption verdict CSV — {@code
 * forge-adoption-authoritative-<net>.csv} — the single source of truth for the forge report's
 * headline win rate (task #152). One row per forged block:
 *
 * <pre>{@code block_no,hash,status,checked_at}</pre>
 *
 * where {@code status} is a {@link AdoptionStatus} ({@code ADOPTED}/{@code ORPHANED}/{@code
 * UNKNOWN}) and {@code checked_at} is the ISO-8601 UTC instant the verdict was last decided (blank
 * for a block still inside the settle window, i.e. not yet queried).
 *
 * <p>The read side keys by the (normalized, lowercase) hash — unique even on leios private forks
 * where {@code block_no} repeats — so the generator can be <b>idempotent</b>: a prior {@code
 * ADOPTED}/{@code ORPHANED} verdict is terminal and reused without re-hitting the network.
 */
public final class AuthoritativeVerdictCsv {

  private AuthoritativeVerdictCsv() {}

  /** The authoritative verdict for one forged block. */
  public record Verdict(long blockNo, String hash, AdoptionStatus status, String checkedAt) {}

  /** The exact CSV header (trailing newline), frozen for the R report's {@code read.csv}. */
  public static final String HEADER = "block_no,hash,status,checked_at\n";

  /**
   * Canonicalize a hash to the map key: trimmed, {@code 0x}-stripped, lowercase — so a verdict
   * written with a differently-cased/prefixed hash is still found by the bare-lowercase metrics
   * hash. Returns {@code null} for a {@code null}/blank hash.
   */
  public static String canonHash(String hash) {
    if (hash == null) {
      return null;
    }
    String h = hash.trim();
    if (h.startsWith("0x") || h.startsWith("0X")) {
      h = h.substring(2);
    }
    return h.isEmpty() ? null : h.toLowerCase(Locale.ROOT);
  }

  /** Parse pre-read CSV lines into a hash → verdict map (last row wins on a duplicate hash). */
  public static Map<String, Verdict> parseByHash(List<String> lines) {
    Map<String, Verdict> out = new LinkedHashMap<>();
    if (lines == null || lines.isEmpty()) {
      return out;
    }
    String[] header = lines.get(0).split(",", -1);
    int blockIdx = indexOf(header, "block_no");
    int hashIdx = indexOf(header, "hash");
    int statusIdx = indexOf(header, "status");
    int checkedIdx = indexOf(header, "checked_at");
    if (blockIdx < 0 || hashIdx < 0 || statusIdx < 0) {
      return out;
    }
    int need = Math.max(blockIdx, Math.max(hashIdx, statusIdx)) + 1;
    for (int i = 1; i < lines.size(); i++) {
      String line = lines.get(i);
      if (line == null || line.isBlank()) {
        continue;
      }
      String[] f = line.split(",", -1);
      if (f.length < need) {
        continue;
      }
      String key = canonHash(f[hashIdx]);
      if (key == null) {
        continue;
      }
      AdoptionStatus status;
      long block;
      try {
        block = Long.parseLong(f[blockIdx].trim());
        status = AdoptionStatus.valueOf(f[statusIdx].trim().toUpperCase(Locale.ROOT));
      } catch (RuntimeException skip) {
        continue; // malformed block_no or unknown status — skip, never fail the run
      }
      String checkedAt = checkedIdx >= 0 && checkedIdx < f.length ? f[checkedIdx].trim() : "";
      out.put(key, new Verdict(block, key, status, checkedAt));
    }
    return out;
  }

  /** Case-insensitive column lookup; {@code -1} when the column is absent. */
  private static int indexOf(String[] header, String name) {
    for (int i = 0; i < header.length; i++) {
      if (header[i].trim().equalsIgnoreCase(name)) {
        return i;
      }
    }
    return -1;
  }

  /** Read a prior authoritative CSV; an absent/empty file yields an empty map. */
  public static Map<String, Verdict> readByHash(Path csv) throws IOException {
    if (csv == null || !Files.exists(csv)) {
      return Map.of();
    }
    return parseByHash(Files.readAllLines(csv));
  }

  /** Render the header + one row per verdict (verdicts are written in the order supplied). */
  public static String render(List<Verdict> verdicts) {
    StringBuilder sb = new StringBuilder(HEADER);
    for (Verdict v : verdicts) {
      sb.append(v.blockNo())
          .append(',')
          .append(v.hash())
          .append(',')
          .append(v.status())
          .append(',')
          .append(v.checkedAt() == null ? "" : v.checkedAt())
          .append('\n');
    }
    return sb.toString();
  }

  /** Atomically write the authoritative CSV (header + rows) to {@code csv}. */
  public static void write(Path csv, List<Verdict> verdicts) throws IOException {
    Files.writeString(csv, render(verdicts));
  }
}
