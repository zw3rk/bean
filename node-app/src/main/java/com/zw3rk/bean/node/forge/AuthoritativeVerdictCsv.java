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
import java.util.List;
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

  /** Parse pre-read CSV lines into a hash → verdict map (last row wins on a duplicate hash). */
  public static Map<String, Verdict> parseByHash(List<String> lines) {
    throw new UnsupportedOperationException("stub");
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
    throw new UnsupportedOperationException("stub");
  }

  /** Atomically write the authoritative CSV (header + rows) to {@code csv}. */
  public static void write(Path csv, List<Verdict> verdicts) throws IOException {
    Files.writeString(csv, render(verdicts));
  }
}
