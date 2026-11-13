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
package com.zw3rk.bean.node;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The RATIFY-enact shadow's per-epoch CSV: one row per epoch, keyed by the first cell. Writing an
 * epoch that already has a row replaces it (a rollback re-crossing a boundary, or a restart that
 * replays an epoch the file already holds), so the file never counts an epoch twice. Rows are kept
 * in epoch order. A file whose header is not this build's is moved to the first free {@code
 * <name>.N} (N = 1, 2, ...; an earlier backup is never overwritten) and a fresh one started. The file is rewritten through a sibling and an atomic rename: one row per epoch
 * keeps it small (about 10 KB a row with the full array).
 */
final class RatifyShadowCsv {

  private RatifyShadowCsv() {}

  /** Put {@code row} (no trailing newline) as the row of {@code epoch} under {@code header}. */
  static void upsert(Path csv, String header, long epoch, String row) throws IOException {
    Path parent = csv.toAbsolutePath().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    List<String> rows = new ArrayList<>();
    if (Files.exists(csv) && Files.size(csv) > 0) {
      List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
      if (!lines.isEmpty() && lines.get(0).equals(header)) {
        String key = epoch + ",";
        for (String line : lines.subList(1, lines.size())) {
          if (!line.isEmpty() && !line.startsWith(key)) {
            rows.add(line);
          }
        }
      } else {
        Files.move(csv, firstFreeBackup(csv)); // never clobbers an earlier backup
      }
    }
    rows.add(row);
    rows.sort(Comparator.comparingLong(RatifyShadowCsv::epochOf));
    StringBuilder out = new StringBuilder(header).append('\n');
    for (String r : rows) {
      out.append(r).append('\n');
    }
    Path tmp = csv.resolveSibling(csv.getFileName() + ".tmp");
    Files.writeString(tmp, out, StandardCharsets.UTF_8);
    Files.move(tmp, csv, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  /** {@code <name>.1}, or the first {@code <name>.N} that does not exist yet. */
  static Path firstFreeBackup(Path csv) {
    for (int n = 1; ; n++) {
      Path candidate = csv.resolveSibling(csv.getFileName() + "." + n);
      if (!Files.exists(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        return candidate;
      }
    }
  }

  private static long epochOf(String row) {
    int comma = row.indexOf(',');
    try {
      return Long.parseLong(comma < 0 ? row : row.substring(0, comma));
    } catch (NumberFormatException notARow) {
      return Long.MAX_VALUE;
    }
  }
}
