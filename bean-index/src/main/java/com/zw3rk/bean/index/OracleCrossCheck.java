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
package com.zw3rk.bean.index;

import com.zw3rk.bean.kalxas.model.MultiAsset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Cross-check the index's live UTxO against a trusted oracle (ADR-0011 — "the real proof the index
 * is correct on live data") — typically a co-located node's {@code LocalStateQuery query utxo}
 * (e.g. the Preview bean on {@code aarch64-darwin-2.lan}), the same chain-as-oracle method the node
 * uses elsewhere. This is the comparison engine: it diffs the index's unspent {@link Match}es
 * against the oracle's {@code (coin, assets)} per output reference and reports any divergence.
 *
 * <p>The oracle <em>feed</em> (querying a node's LSQ over N2C) is supplied by a co-located runner —
 * the N2C client lives in {@code node-app}/{@code bean-wallet}, so it is passed in as a map rather
 * than dialed from here (keeping bean-index a leaf). A clean ({@link Report#isClean()}) report on a
 * full Preview snapshot is the correctness gate.
 */
public final class OracleCrossCheck {

  private OracleCrossCheck() {}

  /** The oracle's view of one unspent output. */
  public record OracleUtxo(long coin, MultiAsset assets) {
    public OracleUtxo {
      Objects.requireNonNull(assets, "assets");
    }
  }

  /** Divergences between the index and the oracle. Empty everywhere == the index matches. */
  public record Report(
      List<OutputRef> missingInBean, List<OutputRef> extraInBean, List<OutputRef> mismatched) {

    public boolean isClean() {
      return missingInBean.isEmpty() && extraInBean.isEmpty() && mismatched.isEmpty();
    }

    public int divergences() {
      return missingInBean.size() + extraInBean.size() + mismatched.size();
    }
  }

  /** Diff the index's current unspent set against {@code oracle}. */
  public static Report compareUtxo(InMemoryIndex index, Map<OutputRef, OracleUtxo> oracle) {
    Map<OutputRef, Match> beanUnspent = new HashMap<>();
    for (Match m : index.allMatches()) {
      if (m.isUnspent()) {
        beanUnspent.put(m.ref(), m);
      }
    }

    List<OutputRef> missingInBean = new ArrayList<>();
    List<OutputRef> mismatched = new ArrayList<>();
    for (Map.Entry<OutputRef, OracleUtxo> e : oracle.entrySet()) {
      Match m = beanUnspent.get(e.getKey());
      if (m == null) {
        missingInBean.add(e.getKey());
      } else if (m.coin() != e.getValue().coin() || !m.assets().equals(e.getValue().assets())) {
        mismatched.add(e.getKey());
      }
    }

    List<OutputRef> extraInBean = new ArrayList<>();
    for (OutputRef ref : beanUnspent.keySet()) {
      if (!oracle.containsKey(ref)) {
        extraInBean.add(ref);
      }
    }
    return new Report(
        List.copyOf(missingInBean), List.copyOf(extraInBean), List.copyOf(mismatched));
  }
}
