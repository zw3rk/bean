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
package com.zw3rk.bean.diagnostics.phase2;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The PlutusV1 cost model from {@code alonzo-genesis.json} — the on-chain seed of the from-genesis
 * phase-2 cost-model fold (the chain-derived per-epoch cost-model source, ADR-0027 G2.5/G4). The V1
 * cost model activates at the Alonzo hard fork, and its initial value is part of the chain's
 * <b>genesis configuration</b> ({@code alonzo-genesis.json}'s {@code costModels.PlutusV1}) — so it
 * is available on any network without a vendored koios table.
 *
 * <p><b>Two forms.</b> The {@code costModels.PlutusV1} value is either a <em>named object</em>
 * ({@code { "addInteger-cpu-arguments-intercept": 197209, ... }} — the form cardano-node ships) or
 * a <em>flat array</em> ({@code [197209, 0, 1, ...]} — the wire form). The on-chain {@code
 * cost_models} field is the flat, ordered list; the names are defined by upstream's PlutusV1 {@code
 * ParamName} enumeration ({@link CostModelParamOrder}). This class flattens the named form into
 * that canonical order — the same {@code zip(order, values)} cardano-node does — so the seed is
 * byte-identical to the chain's deployed Alonzo V1 vector.
 *
 * <p><b>Legacy names.</b> The Alonzo-era {@code alonzo-genesis.json} uses the <em>original</em>
 * PlutusV1 parameter names ({@code blake2b}, {@code verifySignature}); upstream later renamed two
 * builtins ({@code blake2b → blake2b_256}, {@code verifySignature → verifyEd25519Signature}). The
 * canonical {@link CostModelParamOrder} carries the new names, so we map them back to the legacy
 * ones when looking a name up in the genesis object (verified byte-exact vs the koios preprod e7
 * vector).
 */
public final class AlonzoGenesisCostModels {

  private AlonzoGenesisCostModels() {}

  /**
   * The canonical-name → alonzo-genesis-legacy-name aliases. Only two PlutusV1 builtins were
   * renamed upstream after Alonzo; each contributes its cpu-intercept / cpu-slope / memory
   * sub-parameters.
   */
  private static final Map<String, String> LEGACY_ALIAS =
      Map.of("blake2b_256", "blake2b", "verifyEd25519Signature", "verifySignature");

  /**
   * The flat, canonically-ordered PlutusV1 cost vector from {@code alonzo-genesis.json}'s {@code
   * costModels.PlutusV1}, or empty if the genesis carries none. Handles both the named-object and
   * flat-array forms.
   */
  public static Optional<long[]> plutusV1(String alonzoGenesisJson) {
    Object root = DiagnosticsJson.parse(alonzoGenesisJson);
    if (!(root instanceof Map<?, ?> g) || !(g.get("costModels") instanceof Map<?, ?> cms)) {
      return Optional.empty();
    }
    Object v1 = cms.get("PlutusV1");
    if (v1 == null) {
      return Optional.empty();
    }
    if (v1 instanceof List<?> flat) {
      return Optional.of(toFlat(flat)); // already the wire order
    }
    if (v1 instanceof Map<?, ?> named) {
      return Optional.of(flattenNamed(named));
    }
    throw new IllegalArgumentException(
        "alonzo-genesis costModels.PlutusV1: expected an array or a named object");
  }

  /** Flatten a named PlutusV1 cost-model object into the canonical {@link CostModelParamOrder}. */
  private static long[] flattenNamed(Map<?, ?> named) {
    // The on-chain V1 vector is a PREFIX of the full V1 ParamName order: Alonzo activated 166 of
    // the
    // V1 params; the canonical order's tail (the vanRossem additions) is not present in the
    // genesis.
    // Take exactly the names the genesis object carries, in canonical order, so the flat length and
    // ordering match the chain's deployed vector.
    List<String> order = CostModelParamOrder.names(PlutusLanguage.PLUTUS_V1);
    long[] out = new long[named.size()];
    int n = 0;
    for (String name : order) {
      Object value = lookup(named, name);
      if (value == null) {
        continue; // a canonical-order param not present in this (prefix) genesis — skip it
      }
      if (!(value instanceof Number num)) {
        throw new IllegalArgumentException(
            "alonzo-genesis costModels.PlutusV1: non-integer for '" + name + "'");
      }
      if (n == out.length) {
        throw new IllegalArgumentException(
            "alonzo-genesis costModels.PlutusV1: more matched params than entries");
      }
      out[n++] =
          CostModelNumbers.exactLong(num, "alonzo-genesis costModels.PlutusV1 '" + name + "'");
    }
    if (n != out.length) {
      throw new IllegalArgumentException(
          "alonzo-genesis costModels.PlutusV1: "
              + (named.size() - n)
              + " genesis param(s) not in the canonical V1 order (unrecognized name?)");
    }
    return out;
  }

  /** Look a canonical name up in the genesis object, falling back to its legacy alias. */
  private static Object lookup(Map<?, ?> named, String canonical) {
    Object direct = named.get(canonical);
    if (direct != null) {
      return direct;
    }
    for (Map.Entry<String, String> alias : LEGACY_ALIAS.entrySet()) {
      if (canonical.startsWith(alias.getKey() + "-")) {
        return named.get(alias.getValue() + canonical.substring(alias.getKey().length()));
      }
    }
    return null;
  }

  /** Convert a JSON integer array into a {@code long[]}. */
  private static long[] toFlat(List<?> list) {
    long[] out = new long[list.size()];
    for (int i = 0; i < out.length; i++) {
      if (!(list.get(i) instanceof Number num)) {
        throw new IllegalArgumentException("alonzo-genesis costModels.PlutusV1: non-integer entry");
      }
      out[i] = CostModelNumbers.exactLong(num, "alonzo-genesis costModels.PlutusV1 entry " + i);
    }
    return out;
  }
}
