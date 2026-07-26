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
import java.util.Map;

/**
 * Reads the {@code loss_kind} column of the existing {@code forge-outcomes-<net>.csv} (written by
 * {@code scripts/forge-outcomes.sh}) into a hash → loss-kind map. This is <em>only</em> used to
 * <b>classify</b> the orphaned blocks the authoritative oracle identifies — it is not the win-rate
 * source of truth.
 *
 * <p>The split the report cares about (task #152): {@code vrf} = an <b>inherent</b> loss (a slot
 * battle or a within-Δ height battle — still VRF-decided luck, irreducible); {@code propagation} =
 * a <b>fixable</b> loss (a forge-on-fork race lost beyond Δ). See
 * lode/research/consensus/chain-order-tiebreak.md.
 *
 * <p>The outcomes CSV header is {@code block,hash,outcome,slot_gap,loss_kind}; columns are resolved
 * by name and a malformed/absent file yields an empty map (the classification simply degrades to
 * "unclassified", never an error).
 */
public final class ForgeOutcomesCsv {

  private ForgeOutcomesCsv() {}

  /** Parse pre-read outcomes lines into a normalized-hash → {@code loss_kind} map. */
  public static Map<String, String> lossKindByHash(List<String> lines) {
    Map<String, String> out = new LinkedHashMap<>();
    if (lines == null || lines.isEmpty()) {
      return out;
    }
    String[] header = lines.get(0).split(",", -1);
    int hashIdx = indexOf(header, "hash");
    int lossIdx = indexOf(header, "loss_kind");
    if (hashIdx < 0 || lossIdx < 0) {
      return out; // a legacy outcomes CSV with no loss_kind column contributes nothing
    }
    int need = Math.max(hashIdx, lossIdx) + 1;
    for (int i = 1; i < lines.size(); i++) {
      String line = lines.get(i);
      if (line == null || line.isBlank()) {
        continue;
      }
      String[] f = line.split(",", -1);
      if (f.length < need) {
        continue;
      }
      String key = AuthoritativeVerdictCsv.canonHash(f[hashIdx]);
      String loss = f[lossIdx].trim();
      if (key != null && !loss.isEmpty()) {
        out.put(key, loss);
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

  /** Read a {@code forge-outcomes-<net>.csv}; an absent file yields an empty map. */
  public static Map<String, String> readLossKindByHash(Path csv) throws IOException {
    if (csv == null || !Files.exists(csv)) {
      return Map.of();
    }
    return lossKindByHash(Files.readAllLines(csv));
  }
}
