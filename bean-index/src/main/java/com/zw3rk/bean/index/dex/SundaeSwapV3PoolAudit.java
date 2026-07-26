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
package com.zw3rk.bean.index.dex;

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.dex.SundaeSwapV3.PoolDecodeStatus;
import com.zw3rk.bean.index.http.Json;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

/** Operator audit for the SundaeSwap V3 pool decoder backfill gate. */
public final class SundaeSwapV3PoolAudit {

  private static final SundaeSwapV3 DEF = new SundaeSwapV3();

  private SundaeSwapV3PoolAudit() {}

  /** Scan the current UTxO view for Sundae V3 pool candidates under the pool policy. */
  public static Summary scan(QueryIndex index) {
    if (index instanceof OffHeapIndex offHeap) {
      Accumulator acc = new Accumulator();
      offHeap.forEachMatchByPolicy(SundaeSwapV3.POOL_POLICY, acc::accept);
      return acc.summary();
    }
    return scan(index.matchesByPolicy(SundaeSwapV3.POOL_POLICY));
  }

  static Summary scan(Iterable<Match> matches) {
    Accumulator acc = new Accumulator();
    for (Match match : matches) {
      acc.accept(match);
    }
    return acc.summary();
  }

  private static final class Accumulator {
    private final EnumMap<PoolDecodeStatus, Long> statuses = new EnumMap<>(PoolDecodeStatus.class);
    private long policyMatches;
    private long unspentPolicyMatches;
    private long poolCandidates;
    private long decoded;
    private long asymmetricFees;

    private void accept(Match match) {
      policyMatches++;
      if (!match.isUnspent()) {
        return;
      }
      unspentPolicyMatches++;
      byte[] inline =
          match.datum().kind() == Match.DatumRef.Kind.INLINE ? match.datum().inline() : null;
      SundaeSwapV3.PoolDecodeDiagnostic diagnostic =
          DEF.diagnosePool(match.assets(), match.coin(), inline, match.address());
      PoolDecodeStatus status = diagnostic.status();
      if (status == PoolDecodeStatus.NOT_POOL_CANDIDATE) {
        return;
      }
      poolCandidates++;
      statuses.merge(status, 1L, Long::sum);
      if (diagnostic.hasDirectionalFees()) {
        asymmetricFees++;
      }
      if (status == PoolDecodeStatus.DECODED) {
        decoded++;
      }
    }

    private Summary summary() {
      return new Summary(
          policyMatches,
          unspentPolicyMatches,
          poolCandidates,
          decoded,
          asymmetricFees,
          Map.copyOf(statuses));
    }
  }

  public record Summary(
      long policyMatches,
      long unspentPolicyMatches,
      long poolCandidates,
      long decoded,
      long asymmetricFees,
      Map<PoolDecodeStatus, Long> statuses) {

    public long count(PoolDecodeStatus status) {
      return statuses.getOrDefault(status, 0L);
    }

    public String toJson() {
      Json.Obj statusJson = Json.obj();
      for (PoolDecodeStatus status : PoolDecodeStatus.values()) {
        long count = count(status);
        if (count > 0) {
          statusJson.num(jsonKey(status), count);
        }
      }
      return Json.obj()
          .str("dex", Dex.SUNDAESWAP_V3.name())
          .str("pool_policy", SundaeSwapV3.POOL_CRED_HEX)
          .num("policy_matches", policyMatches)
          .num("unspent_policy_matches", unspentPolicyMatches)
          .num("pool_candidates", poolCandidates)
          .num("decoded", decoded)
          .num("asymmetric_fees", asymmetricFees)
          .raw("statuses", statusJson.build())
          .build();
    }
  }

  private static String jsonKey(PoolDecodeStatus status) {
    return switch (status) {
      case NOT_POOL_CANDIDATE -> "not_pool_candidate";
      case WRONG_POOL_ADDRESS -> "wrong_pool_address";
      case MISSING_INLINE_DATUM -> "missing_inline_datum";
      case MALFORMED_DATUM -> "malformed_datum";
      case POOL_ID_MISMATCH -> "pool_id_mismatch";
      case SAME_ASSET_PAIR -> "same_asset_pair";
      case ASYMMETRIC_FEES -> "asymmetric_fees";
      case EXTRA_TRADED_ASSET -> "extra_traded_asset";
      case MISSING_RESERVE -> "missing_reserve";
      case PROTOCOL_FEES_EXCEED_COIN -> "protocol_fees_exceed_coin";
      case DECODED -> "decoded";
    };
  }

  public static Optional<String> failureAdvice(Summary summary) {
    if (summary.count(PoolDecodeStatus.ASYMMETRIC_FEES) > 0) {
      return Optional.of(
          "SundaeSwap V3 has asymmetric-fee pool candidates; extend directional fee schema before"
              + " registration/backfill or document why these rows are intentionally excluded.");
    }
    return Optional.empty();
  }
}
