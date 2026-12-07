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
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The initial constitutional committee from {@code conway-genesis.json} — the starting committee a
 * from-genesis replay needs for the RATIFY best-effort inputs (#48), the genesis counterpart of the
 * snapshot's {@code committeeMembers}. The JSON shape (cardano's Conway genesis):
 *
 * <pre>
 *   "committee": {
 *     "members":   { "keyHash-&lt;hex&gt;" | "scriptHash-&lt;hex&gt;" : &lt;expiryEpoch&gt;, ... },
 *     "threshold": { "numerator": n, "denominator": d }   // or a bare number
 *   }
 * </pre>
 *
 * <p>This carries the cold credentials + their term-expiry epoch + the acceptance threshold.
 * Hot-key authorizations are <em>not</em> in genesis — committee members authorize a hot credential
 * later via {@code AuthorizeCommitteeHot} actions (folded over the chain), so the {@code
 * CommitteeState} that feeds RATIFY is assembled from this membership plus the folded hot
 * authorizations.
 *
 * @param members cold credential → term-expiry epoch
 * @param threshold the committee's acceptance quorum (a unit-interval rational)
 *     <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 *     reachable from {@code FullNodeMain} calls this class; it is driven by {@link
 *     GenesisStakingReplay} / {@link GenesisStakingReplayMain}, driven only by {@code main()}
 *     drivers. Its output is a parsed genesis committee for those drivers — a <b>harness result,
 *     not consensus evidence</b>: the node never consults it to accept, reject, forge or serve
 *     anything, and a divergence here cannot by itself corrupt node state.
 *     <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics
 *     that has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test
 *     depth, so wiring it into a follow or resume path puts a shadow ledger on the consensus path —
 *     the exact hazard F3 names. If a production path needs this rule, take it from {@code
 *     ledger-conway} (or {@code ledger-dijkstra}) instead of reaching in here.
 */
public record ConwayGenesisCommittee(Map<Credential, Long> members, Ratio threshold) {

  public ConwayGenesisCommittee {
    members = Map.copyOf(members);
  }

  /** Parse the {@code committee} object out of a {@code conway-genesis.json} document. */
  public static ConwayGenesisCommittee parse(String conwayGenesisJson) {
    Object root = DiagnosticsJson.parse(conwayGenesisJson);
    Map<?, ?> committee = (Map<?, ?>) asObject(root).get("committee");
    if (committee == null) {
      return new ConwayGenesisCommittee(Map.of(), Ratio.ZERO);
    }
    Map<Credential, Long> members = new LinkedHashMap<>();
    Map<?, ?> rawMembers = (Map<?, ?>) committee.get("members");
    if (rawMembers != null) {
      for (Map.Entry<?, ?> e : rawMembers.entrySet()) {
        members.put(parseCredential((String) e.getKey()), expiryEpoch(e.getKey(), e.getValue()));
      }
    }
    return new ConwayGenesisCommittee(members, parseThreshold(committee.get("threshold")));
  }

  /**
   * AD142: a member's expiry is an {@code EpochNo} (Word64) upstream, so a fractional or negative
   * value is refused rather than truncated.
   */
  private static long expiryEpoch(Object member, Object value) {
    try {
      long epoch = new java.math.BigDecimal(value.toString()).longValueExact();
      if (epoch < 0) {
        throw new ArithmeticException("negative");
      }
      return epoch;
    } catch (ArithmeticException | NumberFormatException e) {
      throw new IllegalArgumentException(
          "conway-genesis committee member " + member + " has a non-epoch expiry: " + value, e);
    }
  }

  /** {@code keyHash-<hex>} → key credential, {@code scriptHash-<hex>} → script credential. */
  private static Credential parseCredential(String tagged) {
    int dash = tagged.indexOf('-');
    if (dash < 0) {
      throw new IllegalArgumentException("malformed committee credential: " + tagged);
    }
    String kind = tagged.substring(0, dash);
    byte[] hash = HexFormat.of().parseHex(tagged.substring(dash + 1));
    return switch (kind) {
      case "keyHash" -> Credential.keyHash(hash);
      case "scriptHash" -> Credential.scriptHash(hash);
      default -> throw new IllegalArgumentException("unknown credential kind: " + kind);
    };
  }

  /**
   * A {@code {numerator, denominator}} object or a JSON decimal → the exact {@link Ratio}, as the
   * node parser {@code ConwayGenesis.rational} reads it. A present committee must carry a numeric
   * threshold: cardano-ledger {@code Conway/Governance/Procedures.hs:654} (a8202cd7f3; :588 in
   * conway-1.22.1.0) reads it with {@code o .: "threshold"}, which fails when it is missing.
   */
  private static Ratio parseThreshold(Object threshold) {
    return ConwayGenesis.unitInterval(threshold);
  }

  private static Map<?, ?> asObject(Object o) {
    if (o instanceof Map<?, ?> m) {
      return m;
    }
    throw new IllegalArgumentException("expected a JSON object at the conway-genesis root");
  }
}
