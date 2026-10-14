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

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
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
 *
 * <p>All of this is the w35/w36 line. Under {@code rc-2026w41} each era has one header shape, so
 * the era decides and a contradicting {@link #V1} is refused ({@link #dijkstraForgeIsTwelveFields},
 * {@link #requireConsistentWith}).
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

  /**
   * Whether a Dijkstra forge writes the 12-field {@code header_body} under {@code generation}.
   *
   * <p>Up to w36 the mode decides: {@link #V1} 10 fields, {@link #V2} 12, {@link #AUTO} the
   * detector's {@code autoVerdict}. From {@code rc-2026w41} the era decides: Dijkstra is forged by
   * {@code Praos2}, whose header is the ledger's 12-field {@code Leios.Header} (ouroboros-consensus
   * {@code 5cc95f4c} {@code ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/
   * HFEras.hs:85}, {@code Protocol/Praos.hs:242-269}; cardano-ledger {@code 505fa722} {@code
   * Leios/BlockHeader.hs:308-323}, {@code decodeRecordNamed "HeaderBody" (const 12)}), so the
   * detector is not consulted and {@link #V1} contradicts the generation and throws. A Conway forge
   * is 10 fields in every generation; this mode never governs it.
   *
   * @throws IllegalStateException for {@link #V1} under w41 (the boot refuses it first, {@link
   *     #requireConsistentWith})
   */
  public boolean dijkstraForgeIsTwelveFields(
      LeiosPrototype generation, java.util.function.BooleanSupplier autoVerdict) {
    if (generation.atLeast(LeiosPrototype.W41)) {
      if (this == V1) {
        throw new IllegalStateException(v1ContradictsW41());
      }
      return true;
    }
    return switch (this) {
      case V1 -> false;
      case V2 -> true;
      case AUTO -> autoVerdict.getAsBoolean();
    };
  }

  /**
   * The boot check: refuse a mode that contradicts {@code generation}. Under {@code rc-2026w41}
   * {@link #V1} forces a 10-field Dijkstra header that no w41 node decodes (see {@link
   * #dijkstraForgeIsTwelveFields}); {@link #V2} agrees with the w41 Dijkstra header, and neither
   * mode ever shapes a Conway forge. Up to w36 every mode is accepted.
   *
   * @throws IllegalArgumentException for {@link #V1} under w41
   */
  public void requireConsistentWith(LeiosPrototype generation) {
    if (this == V1 && generation.atLeast(LeiosPrototype.W41)) {
      throw new IllegalArgumentException(v1ContradictsW41());
    }
  }

  private static String v1ContradictsW41() {
    return "--leios-header-mode v1 forces a 10-field Dijkstra header_body, but under rc-2026w41"
        + " a Dijkstra header has exactly 12 fields (Leios.Header): drop the override (auto or v2)";
  }
}
