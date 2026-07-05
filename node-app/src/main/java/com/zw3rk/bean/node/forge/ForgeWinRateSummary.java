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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.node.forge.AuthoritativeVerdictCsv.Verdict;
import java.util.List;
import java.util.Map;

/**
 * The authoritative win-rate summary (task #152): reduces the per-block {@link Verdict}s (from the
 * {@link ForgeAdoptionOracle}) into the headline the forge report should tell — <b>landed / decided
 * blocks</b> — and splits the losses into the two categories an operator can act on differently:
 *
 * <ul>
 *   <li><b>inherent</b> (VRF slot-battle / within-Δ dominant-run) — irreducible luck, {@code
 *       loss_kind == vrf};
 *   <li><b>fixable</b> (propagation forge-on-fork beyond Δ) — {@code loss_kind == propagation};
 *   <li><b>unclassified</b> — an orphan with no {@code loss_kind} recorded yet.
 * </ul>
 *
 * <p>The win rate deliberately excludes <b>pending</b> ({@code UNKNOWN}) blocks from the denominator:
 * {@code winRate = landed / (landed + orphaned)}. This is the whole fix — the follow-back tracker
 * folded "could not tell" into ORPHANED and reported ~0%; here pending is a first-class, separate
 * bucket, so a stranded producer's undecided blocks never drag the headline to zero.
 */
public final class ForgeWinRateSummary {

  private ForgeWinRateSummary() {}

  /** The reduced headline + loss split for one network. */
  public record Summary(
      int total,
      int decided,
      int landed,
      int orphaned,
      int pending,
      int inherentLoss,
      int fixableLoss,
      int unclassifiedLoss,
      double winRatePct) {

    /** A compact, human-readable multi-line summary for the console / a sidecar summary file. */
    public String render(String network) {
      throw new UnsupportedOperationException("stub");
    }
  }

  /**
   * Reduce the verdicts into a {@link Summary}, classifying each orphan via {@code lossKindByHash}
   * ({@code vrf} → inherent, {@code propagation} → fixable, else unclassified).
   */
  public static Summary of(List<Verdict> verdicts, Map<String, String> lossKindByHash) {
    throw new UnsupportedOperationException("stub");
  }
}
