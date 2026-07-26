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
import java.util.Locale;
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
 * <p>The win rate deliberately excludes <b>pending</b> ({@code UNKNOWN}) blocks from the
 * denominator: {@code winRate = landed / (landed + orphaned)}. This is the whole fix — the
 * follow-back tracker folded "could not tell" into ORPHANED and reported ~0%; here pending is a
 * first-class, separate bucket, so a stranded producer's undecided blocks never drag the headline
 * to zero.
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
      return String.format(
          Locale.ROOT,
          "network=%s  authoritative on-chain win rate: %.0f%% (landed %d / decided %d)%n"
              + "  landed=%d  orphaned=%d  pending=%d  (total forged %d)%n"
              + "  losses: inherent(VRF slot-battle/dominant-run)=%d  "
              + "fixable(propagation forge-on-fork)=%d  unclassified=%d",
          network,
          winRatePct,
          landed,
          decided,
          landed,
          orphaned,
          pending,
          total,
          inherentLoss,
          fixableLoss,
          unclassifiedLoss);
    }
  }

  /**
   * Reduce only the most recent {@code window} verdicts (the tail of a slot-ascending list) into a
   * {@link Summary}. A {@code window <= 0} or {@code window >= verdicts.size()} means "all". This is
   * how the rolling {@code make forge-winrate} monitor reports a <b>recent</b> win rate (e.g. after
   * a peer-rank change) without re-scoring all-time history — while the full verdict list is still
   * written to the authoritative cache CSV. It assumes {@code verdicts} is in forge (slot-ascending)
   * order, as produced by {@link ForgeAdoptionAuthoritative#refresh} over a slot-sorted metrics CSV,
   * so the tail is the most-recent slice.
   */
  public static Summary ofWindow(
      List<Verdict> verdicts, int window, Map<String, String> lossKindByHash) {
    List<Verdict> slice =
        (window <= 0 || window >= verdicts.size())
            ? verdicts
            : verdicts.subList(verdicts.size() - window, verdicts.size());
    return of(slice, lossKindByHash);
  }

  /**
   * Reduce the verdicts into a {@link Summary}, classifying each orphan via {@code lossKindByHash}
   * ({@code vrf} → inherent, {@code propagation} → fixable, else unclassified).
   */
  public static Summary of(List<Verdict> verdicts, Map<String, String> lossKindByHash) {
    int landed = 0;
    int orphaned = 0;
    int pending = 0;
    int inherent = 0;
    int fixable = 0;
    int unclassified = 0;
    for (Verdict v : verdicts) {
      switch (v.status()) {
        case ADOPTED -> landed++;
        case UNKNOWN -> pending++;
        case ORPHANED -> {
          orphaned++;
          String key = AuthoritativeVerdictCsv.canonHash(v.hash());
          String kind = key == null ? null : lossKindByHash.get(key);
          if (kind == null) {
            unclassified++;
          } else {
            switch (kind.trim().toLowerCase(Locale.ROOT)) {
              case "vrf" -> inherent++;
              case "propagation" -> fixable++;
              default -> unclassified++;
            }
          }
        }
      }
    }
    int decided = landed + orphaned;
    double winRatePct = decided == 0 ? 0.0 : 100.0 * landed / decided;
    return new Summary(
        verdicts.size(),
        decided,
        landed,
        orphaned,
        pending,
        inherent,
        fixable,
        unclassified,
        winRatePct);
  }
}
