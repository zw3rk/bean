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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.node.localclient.LiveUtxo;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * #159 — the σ-exactness invariant: bean's incrementally-maintained per-credential UTxO stake (the
 * UTxO half of σ, kept by {@link IncrementalStake} via produce/consume as blocks fold) MUST equal a
 * fresh full re-scan of the live UTxO.
 *
 * <p>Both sides apply the <em>same</em> address→staking-credential extraction, so any mismatch is a
 * produce/consume/undo <b>drift</b> — not an extraction quirk — i.e. a block fold that missed a
 * spend, double-counted a create, or mis-applied a reorg undo. That drift is exactly the σ residual
 * that false-rejects razor-thin marginal leadership blocks (#158): bean's σ is byte-exact in stable
 * epochs and drifts when an unusually large UTxO movement folds through. The diff pins the exact
 * diverging credentials (→ pool → tx), and {@link Result#netDelta} is the overall σ
 * over/under-count.
 *
 * <p>Self-contained (no external oracle), so it runs both as a live diagnostic at each epoch freeze
 * and as a from-genesis CI assertion over a replay.
 */
public final class StakeConsistencyCheck {

  private StakeConsistencyCheck() {}

  /** One credential whose incrementally-maintained stake disagrees with the UTxO re-scan. */
  public record Divergence(Credential credential, long live, long scan) {
    /** {@code live − scan}: positive ⇒ the incremental stake over-counts this credential. */
    public long delta() {
      return live - scan;
    }
  }

  /**
   * The outcome of a check: the per-credential divergences plus the net and absolute totals. {@code
   * netDelta = Σ(live − scan)} is how much σ is over(+)/under(−)-counted overall; {@code absDelta =
   * Σ|live − scan|} bounds the worst per-pool error.
   */
  public record Result(List<Divergence> divergences, long netDelta, long absDelta) {
    /** True iff the incremental stake exactly matches the UTxO re-scan (the invariant holds). */
    public boolean exact() {
      return divergences.isEmpty();
    }
  }

  /**
   * Diff the live incremental per-credential stake against a fresh UTxO-derived map. Pure: the
   * invariant is {@code live.equals(scanDerived)}. Divergences are reported in a stable order (live
   * keys first, then any extra scan keys).
   */
  public static Result diff(Map<Credential, Long> live, Map<Credential, Long> scanDerived) {
    Set<Credential> all = new LinkedHashSet<>(live.keySet());
    all.addAll(scanDerived.keySet());
    List<Divergence> divergences = new ArrayList<>();
    long netDelta = 0L;
    long absDelta = 0L;
    for (Credential c : all) {
      long l = live.getOrDefault(c, 0L);
      long s = scanDerived.getOrDefault(c, 0L);
      if (l != s) {
        divergences.add(new Divergence(c, l, s));
        netDelta += l - s;
        absDelta += Math.abs(l - s);
      }
    }
    return new Result(List.copyOf(divergences), netDelta, absDelta);
  }

  /**
   * Re-derive the per-credential UTxO stake from a fresh full scan of the live UTxO — the
   * independent reference the live {@link IncrementalStake} must equal. Applies the identical
   * produce path the bootstrap seed uses, so it captures only maintenance drift. O(n) in the UTxO;
   * a diagnostic, never a hot path.
   */
  public static Map<Credential, Long> scanDerivedStake(LiveUtxo utxo) {
    IncrementalStake fresh = new IncrementalStake();
    utxo.forEachLiveOutput(fresh::produce);
    return fresh.byCredential();
  }

  /**
   * Run the full check: re-scan the UTxO and diff it against {@code liveIncrementalStake}. A
   * convenience for the live diagnostic.
   */
  public static Result check(LiveUtxo utxo, Map<Credential, Long> liveIncrementalStake) {
    return diff(liveIncrementalStake, scanDerivedStake(utxo));
  }
}
