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
package com.zw3rk.bean.consensus.peras;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * The bootstrap seam for VR-2B recovery from an initial cooldown before any certificate is on
 * chain (upstream {@code Origin} case in {@code Peras/Voting/Rules.hs} {@code perasVR2B}).
 *
 * <p>Upstream treats {@code Origin} as round {@code -1}, so the first recovery round is {@code
 * K - 1} ({@code currRound mod K == K - 1}). Explicit {@code perasBootstrapRound} rules are still
 * open upstream (OC PR #2444), so this interface is the single seam where they plug in without
 * touching {@link PerasVotingRules}: the default policy derived from {@link PerasParams} permits
 * recovery at the upstream congruence round and, when an explicit bootstrap round is configured
 * (ledger key 53), not before it.
 */
@FunctionalInterface
public interface PerasBootstrapPolicy {

  /**
   * Whether bootstrap (no-cert-on-chain yet) recovery may fire VR-2B in {@code currRound} under
   * {@code params}. Consulted only for the {@code Origin} latest-cert-on-chain case; the mod-K
   * congruence check itself stays in {@link PerasVotingRules}.
   */
  boolean allowsBootstrapRecovery(PerasRoundNo currRound, PerasParams params);

  /** Pure upstream behaviour: the congruence alone governs, any configured bootstrap round aside. */
  PerasBootstrapPolicy STRICT_UPSTREAM = (currRound, params) -> true;

  /** Default policy derived from {@link PerasParams#bootstrapRound()}: unset permits any round. */
  static PerasBootstrapPolicy fromParams(PerasParams params) {
    Objects.requireNonNull(params, "params");
    OptionalLong bootstrap = params.bootstrapRound();
    if (bootstrap.isEmpty()) {
      return STRICT_UPSTREAM;
    }
    long bootstrapRound = bootstrap.getAsLong();
    return (currRound, p) -> {
      Objects.requireNonNull(currRound, "currRound");
      Objects.requireNonNull(p, "params");
      return Long.compareUnsigned(currRound.value(), bootstrapRound) >= 0;
    };
  }
}
