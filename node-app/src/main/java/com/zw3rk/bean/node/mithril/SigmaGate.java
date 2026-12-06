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
package com.zw3rk.bean.node.mithril;

import java.lang.System.Logger.Level;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The σ-equivalence startup gate (OQ-8) with a per-epoch verdict cache.
 *
 * <p>Building σ for the whole network ({@code BeanMithrilChainObserver#stakeDistribution}) copies
 * the full pool distribution (~2.6k pools on mainnet, 700-800 MiB of garbage per sweep). While the
 * gate refuses — a pool newly registered in epoch {@code E} has stake 0 until {@code E+2} — the
 * signer loop re-asks every 30 s tick, and each sweep provoked a multi-second GC pause on the
 * producer. The snapshot for epoch {@code E} is immutable once the ledger is <em>at</em> {@code E}
 * and it holds stake, so the verdict is computed once per epoch.
 *
 * <p><b>What is cached.</b> Only a verdict computed from a complete snapshot: {@code total > 0} and
 * {@code tipEpoch >= epoch}. A transient miss — σ not available yet, an empty distribution, a
 * ledger still behind {@code epoch} (catch-up) — is never cached and is recomputed next tick. One
 * verdict is kept (the loop only ever asks for the current epoch); a different epoch replaces it.
 * Confined to the signer thread, but synchronized so a test or a second caller stays safe.
 */
final class SigmaGate {

  private static final System.Logger LOG = System.getLogger(SigmaGate.class.getName());

  /** A cached verdict: the epoch it was computed for and the refusal reason, if any. */
  private record Verdict(long epoch, Optional<String> reason) {}

  private final String signingPoolIdHex;
  private Verdict cached;

  SigmaGate(String signingPoolIdHex) {
    this.signingPoolIdHex = signingPoolIdHex;
  }

  /**
   * The reason to refuse registration for {@code epoch}, or empty to proceed.
   *
   * @param tipEpoch the ledger's current epoch, read only on a cache miss.
   * @param sigma bean's σ for {@code epoch}; may throw when not available yet. Called only on a
   *     cache miss, so a repeated tick in the same epoch allocates nothing.
   */
  synchronized Optional<String> check(
      long epoch, LongSupplier tipEpoch, Supplier<Map<String, Long>> sigma) {
    if (cached != null && cached.epoch() == epoch) {
      return cached.reason();
    }
    Map<String, Long> dist;
    try {
      dist = sigma.get();
    } catch (RuntimeException notReady) {
      // The σ snapshot for the signing epoch is not available yet (pre-genesis / rolled back / too
      // far ahead) — refuse for now, retry next cycle once the ledger folds it into view.
      return Optional.of(
          "σ for epoch " + epoch + " is not available yet: " + notReady.getMessage());
    }
    long ownStake = dist.getOrDefault(signingPoolIdHex, 0L);
    long totalStake = dist.values().stream().mapToLong(Long::longValue).sum();
    // Deliverable: log bean's per-pool σ for the signing epoch (the value the aggregator will
    // check). Cached verdicts log once per epoch; transient misses log per tick, as before.
    LOG.log(
        Level.INFO,
        () ->
            "mithril: σ gate for epoch "
                + epoch
                + " — pool "
                + signingPoolIdHex
                + " stake="
                + ownStake
                + " of total="
                + totalStake
                + " across "
                + dist.size()
                + " pools");
    Optional<String> reason =
        ownStake > 0
            ? Optional.empty()
            : Optional.of(
                "pool "
                    + signingPoolIdHex
                    + " has no stake in bean's σ for epoch "
                    + epoch
                    + " (the aggregator would reject the registration; the node may still be"
                    + " catching up — cross-check against `cardano-cli query stake-distribution`)");
    if (totalStake > 0 && tipEpoch.getAsLong() >= epoch) {
      cached = new Verdict(epoch, reason);
    }
    return reason;
  }
}
