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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The scalar protocol parameters each era hard fork <em>introduces</em>, from that era's genesis
 * (P3a of #47/#51): the from-genesis pparam derivation seeds the Shelley scalars (P1), applies
 * pre-Conway updates (P2), then at each hard fork merges the new era's scalar defaults into {@link
 * PParamsState} — so by the Conway boundary the full cert scalar surface consumed by the
 * published ledger scalar decoder is present, derived from genesis. Keyed by the {@code
 * cardano-cli} names.
 *
 * <ul>
 *   <li><b>Alonzo</b> adds {@code maxValueSize}, {@code collateralPercentage}, {@code
 *       maxCollateralInputs} (the scalar additions; cost models / prices / ex-units are the
 *       non-scalar Conway-array fields handled in P3b).
 *   <li><b>Conway</b> adds the governance scalars: {@code committeeMinSize}, {@code
 *       committeeMaxTermLength}, {@code govActionLifetime}, {@code govActionDeposit}, {@code
 *       dRepDeposit}, {@code dRepActivity} (the chain then evolves these via enactment).
 * </ul>
 *
 * Babbage adds no new scalar in this set ({@code coinsPerUtxoByte} is a non-scalar Conway-array
 * field).
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by {@link GenesisStakingReplay}, itself driven only by {@code main()} drivers. Its output is
 * seed parameters for those drivers — a <b>harness result, not consensus evidence</b>: the node never consults it to
 * accept, reject, forge or serve anything, and a divergence here cannot by itself corrupt node
 * state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class EraPParamDefaults {

  private EraPParamDefaults() {}

  /** The scalar params Alonzo introduces, from {@code alonzo-genesis.json}. */
  public static Map<String, Long> alonzoScalars(String alonzoGenesisJson) {
    Map<?, ?> g = asObject(DiagnosticsJson.parse(alonzoGenesisJson));
    Map<String, Long> s = new LinkedHashMap<>();
    s.put("maxValueSize", asLong(g, "maxValueSize"));
    s.put("collateralPercentage", asLong(g, "collateralPercentage"));
    s.put("maxCollateralInputs", asLong(g, "maxCollateralInputs"));
    return s;
  }

  /** The governance scalar params Conway introduces, from {@code conway-genesis.json}. */
  public static Map<String, Long> conwayScalars(String conwayGenesisJson) {
    Map<?, ?> g = asObject(DiagnosticsJson.parse(conwayGenesisJson));
    Map<String, Long> s = new LinkedHashMap<>();
    s.put("committeeMinSize", asLong(g, "committeeMinSize"));
    s.put("committeeMaxTermLength", asLong(g, "committeeMaxTermLength"));
    s.put("govActionLifetime", asLong(g, "govActionLifetime"));
    s.put("govActionDeposit", asLong(g, "govActionDeposit"));
    s.put("dRepDeposit", asLong(g, "dRepDeposit"));
    s.put("dRepActivity", asLong(g, "dRepActivity"));
    return s;
  }

  private static long asLong(Map<?, ?> g, String key) {
    Object v = g.get(key);
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException("genesis: expected a number for '" + key + "'");
    }
    // Refuse a fractional or out-of-range scalar instead of truncating it (ZD208).
    try {
      return new java.math.BigDecimal(n.toString()).longValueExact();
    } catch (ArithmeticException | NumberFormatException e) {
      throw new IllegalArgumentException(
          "genesis: expected a whole number for '" + key + "', got " + n, e);
    }
  }

  private static Map<?, ?> asObject(Object o) {
    if (o instanceof Map<?, ?> m) {
      return m;
    }
    throw new IllegalArgumentException("expected a JSON object (era genesis)");
  }
}
