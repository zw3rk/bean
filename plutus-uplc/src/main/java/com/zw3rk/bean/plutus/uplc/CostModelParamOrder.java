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
package com.zw3rk.bean.plutus.uplc;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The canonical, ordered cost-model parameter names per Plutus language version, vendored verbatim
 * from upstream {@code IntersectMBO/plutus} (commit
 * {@code 252301cbb76fab8b764f26338e9c0682275b05a4}, the conformance + cost-model pin).
 *
 * <p>On-chain, the Conway {@code cost_models} field is a map {@code {language_id -> [Int64]}} where
 * the value is a <em>flat, ordered</em> list of cost-model parameter values with <strong>no
 * names</strong>. The names — and hence the meaning of each position — are defined by upstream's
 * per-version {@code PlutusLedgerApi.V{1,2,3}.ParamName} enumerations: the data-constructor order is
 * the wire order, and {@code PlutusLedgerApi.Common.ParamName.tagWithParamNames} simply
 * {@code zip}s that ordered name list with the on-chain integer list. This class vendors exactly
 * those ordered name lists (in their {@code lower-Kebab} textual form) so a flat list can be mapped
 * back to bean's named cost-model parameters.
 *
 * <p>Mapping a flat list (the future A3 step) is then: {@code zip(order(language), values)} — and,
 * because a deployed protocol version may activate only a <em>prefix</em> of a version's parameters,
 * the on-chain list may be shorter than {@link #names}; the surplus tail of {@link #names} is simply
 * left unmapped (mirroring upstream's {@code zip}, which truncates to the shorter list).
 *
 * <p>The lists live in classpath resources ({@code /cost-model/param-order/plutus-V{1,2,3}.txt},
 * one name per line, {@code #} comments skipped) rather than inline so the vendored data stays
 * diff-able against upstream. They are loaded once and exposed as immutable lists.
 */
public final class CostModelParamOrder {

  private CostModelParamOrder() {}

  /**
   * A Plutus ledger-language version, tagged by its on-chain {@code cost_models} map key (the
   * language id used in the Conway protocol-parameters CBOR).
   */
  public enum PlutusLanguage {
    /** PlutusV1 — on-chain {@code cost_models} language id {@code 0}. */
    PLUTUS_V1(0, "/cost-model/param-order/plutus-V1.txt"),
    /** PlutusV2 — on-chain {@code cost_models} language id {@code 1}. */
    PLUTUS_V2(1, "/cost-model/param-order/plutus-V2.txt"),
    /** PlutusV3 — on-chain {@code cost_models} language id {@code 2}. */
    PLUTUS_V3(2, "/cost-model/param-order/plutus-V3.txt");

    private final int languageId;
    private final String resource;

    PlutusLanguage(int languageId, String resource) {
      this.languageId = languageId;
      this.resource = resource;
    }

    /** The on-chain {@code cost_models} map key for this language. */
    public int languageId() {
      return languageId;
    }

    /** The language for an on-chain {@code cost_models} key, if known. */
    public static Optional<PlutusLanguage> forId(int id) {
      for (PlutusLanguage l : values()) {
        if (l.languageId == id) {
          return Optional.of(l);
        }
      }
      return Optional.empty();
    }
  }

  /** Resources are immutable; load each version's order once at class init. */
  private static final Map<PlutusLanguage, List<String>> ORDER = loadAll();

  private static Map<PlutusLanguage, List<String>> loadAll() {
    var m = new java.util.EnumMap<PlutusLanguage, List<String>>(PlutusLanguage.class);
    for (PlutusLanguage l : PlutusLanguage.values()) {
      m.put(l, List.copyOf(load(l.resource)));
    }
    return Map.copyOf(m);
  }

  /**
   * The ordered parameter names for a language, in canonical wire order. The returned list is
   * immutable; index {@code i} is the name of the {@code i}-th value in an on-chain flat list.
   */
  public static List<String> names(PlutusLanguage language) {
    return ORDER.get(language);
  }

  /** The number of cost-model parameters defined for a language (the full enum length). */
  public static int count(PlutusLanguage language) {
    return ORDER.get(language).size();
  }

  // ── resource loading ──────────────────────────────────────────────────────

  private static List<String> load(String resource) {
    try (InputStream in = CostModelParamOrder.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("param-order resource not found: " + resource);
      }
      var out = new ArrayList<String>();
      try (var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
        String line;
        while ((line = reader.readLine()) != null) {
          String trimmed = line.strip();
          if (trimmed.isEmpty() || trimmed.startsWith("#")) {
            continue; // skip the provenance header / blank lines
          }
          out.add(trimmed);
        }
      }
      return out;
    } catch (IOException ex) {
      throw new IllegalStateException("failed to read param-order resource " + resource, ex);
    }
  }
}
