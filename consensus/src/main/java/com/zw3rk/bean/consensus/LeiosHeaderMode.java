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
package com.zw3rk.bean.consensus;

import java.util.Locale;

/**
 * How a Dijkstra/Leios producer chooses between the two {@code header_body} wire shapes when it
 * forges a ranking block (task #168 / LX2). The Dijkstra {@code header_body} grew 10→12 fields
 * upstream (cardano-ledger #5889 + ouroboros-consensus #2102): the two trailing Leios fields
 * ({@code leios_certified}, {@code leios_announcement}) are part of the KES-signed bytes, so a
 * 12-field forge is <em>rejected</em> by a still-10-field network and vice-versa. bean's decoder
 * accepts BOTH shapes ({@link PraosHeader#decode}), so a mismatch never wedges the follow — it only
 * costs an orphaned forge until the format is corrected.
 *
 * <ul>
 *   <li>{@link #AUTO} — the safe default: the forge follows a {@link LeiosHeaderFormatDetector}'s
 *       live verdict over the format of the headers bean actually adopts into its canonical chain.
 *       It starts on the 10-field form (v1) and only switches to 12-field (v2) after the network
 *       has <em>definitively</em> moved (K consecutive canonical 12-field adopts) — conservative
 *       because forging 12-field too early is rejected, whereas switching slightly late merely
 *       orphans a few forges that self-correct the instant the detector catches up.
 *   <li>{@link #V1} — force the 10-field ({@code header_body} = 10 fields) forge, ignoring the
 *       detector. For a deliberate pin / test override.
 *   <li>{@link #V2} — force the 12-field ({@code header_body} = 12 fields) forge, ignoring the
 *       detector. For a deliberate pin / test override (or the legacy {@code --leios-header-v2}
 *       flag).
 * </ul>
 */
public enum LeiosHeaderMode {
  /** Detector-driven (default): v1 until K consecutive canonical 12-field adopts, then v2. */
  AUTO,
  /** Force the 10-field {@code header_body} forge. */
  V1,
  /** Force the 12-field {@code header_body} forge. */
  V2;

  /**
   * Parse {@code --leios-header-mode auto|v1|v2} (case-insensitive; {@code null}/blank ⇒ {@link
   * #AUTO}, the deploy-safe default).
   *
   * @throws IllegalArgumentException on any other token
   */
  public static LeiosHeaderMode parse(String s) {
    if (s == null || s.isBlank()) {
      return AUTO;
    }
    return switch (s.trim().toLowerCase(Locale.ROOT)) {
      case "auto" -> AUTO;
      case "v1" -> V1;
      case "v2" -> V2;
      default -> throw new IllegalArgumentException("--leios-header-mode: auto|v1|v2, got: " + s);
    };
  }
}
