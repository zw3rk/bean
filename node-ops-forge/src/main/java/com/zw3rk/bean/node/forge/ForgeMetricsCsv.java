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
import java.util.ArrayList;
import java.util.List;

/**
 * A tiny, header-aware reader for the {@code forge-metrics-<net>.csv} the producer writes (the
 * frozen 14-column layout pinned by {@code Regression_forge_metrics_header_stable}: {@code
 * ts_iso,slot,block_no,pool,total_ms,…,hash}). It extracts only the three fields the authoritative
 * adoption generator needs — {@code slot}, {@code block_no}, {@code hash} — resolving them <em>by
 * column name</em> from the header so a future (append-only) widening cannot silently shift them.
 *
 * <p>It is deliberately not a general CSV parser: the metrics rows carry only numbers and bare hex
 * (no quoting/escaping), so a plain comma split is exact. Malformed rows (blank hash, non-numeric
 * block_no/slot, too few columns) are skipped rather than failing the whole run — telemetry, not
 * correctness.
 */
public final class ForgeMetricsCsv {

  private ForgeMetricsCsv() {}

  /** One forged block, reduced to what the adoption oracle needs to reach a verdict. */
  public record ForgedBlock(long blockNo, String hash, long slot) {}

  /** Parse pre-read CSV lines (header + rows). Never throws on a malformed row — it is skipped. */
  public static List<ForgedBlock> parse(List<String> lines) {
    if (lines == null || lines.isEmpty()) {
      return List.of();
    }
    // Resolve the three columns we need by NAME (append-only widening must not shift them).
    String[] header = lines.get(0).split(",", -1);
    int slotIdx = indexOf(header, "slot");
    int blockIdx = indexOf(header, "block_no");
    int hashIdx = indexOf(header, "hash");
    if (slotIdx < 0 || blockIdx < 0 || hashIdx < 0) {
      return List.of();
    }
    int need = Math.max(slotIdx, Math.max(blockIdx, hashIdx)) + 1;
    List<ForgedBlock> out = new ArrayList<>(lines.size());
    for (int i = 1; i < lines.size(); i++) {
      String line = lines.get(i);
      if (line == null || line.isBlank()) {
        continue;
      }
      String[] f = line.split(",", -1);
      if (f.length < need) {
        continue;
      }
      String hash = f[hashIdx].trim();
      if (hash.isEmpty()) {
        continue;
      }
      try {
        long block = Long.parseLong(f[blockIdx].trim());
        long slot = Long.parseLong(f[slotIdx].trim());
        out.add(new ForgedBlock(block, hash, slot));
      } catch (NumberFormatException skip) {
        // a non-numeric block_no/slot is a malformed row — skip it, never fail the whole run.
      }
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

  /** Read + parse a {@code forge-metrics-<net>.csv} file. An absent file yields an empty list. */
  public static List<ForgedBlock> read(Path csv) throws IOException {
    if (csv == null || !Files.exists(csv)) {
      return List.of();
    }
    return parse(Files.readAllLines(csv));
  }
}
