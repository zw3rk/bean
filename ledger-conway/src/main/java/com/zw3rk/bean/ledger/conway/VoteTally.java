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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The Conway ratification vote tally — what fraction of each voting body accepts a governance
 * action. Increment 4a of the live-pparams enactment milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}); this part is the <b>DRep</b> accepted ratio,
 * ported verbatim from upstream {@code dRepAcceptedRatio} (cardano-ledger {@code
 * Conway/Rules/Ratify.hs}). SPO and constitutional-committee ratios, the per-action threshold
 * selection, and the full RATIFY rule (quorum, expiry, one-HFI-per-epoch, ordering/delay) are the
 * remaining parts of increments 4–5.
 *
 * <p>Pure: callers supply the DRep stake distribution, the DRep-role votes on the action, whether
 * the action is {@code NoConfidence}, and an {@code isExpired} predicate (the ledger drops a DRep
 * whose {@code currentEpoch > drepExpiry}). The DRep distribution already excludes unregistered
 * credentials (see {@link DRepStakeDistribution}); expiry — which the distribution does not track —
 * is therefore injected here, matching upstream where the registration+expiry check lives in the
 * tally rather than the distribution.
 */
public final class VoteTally {

  private VoteTally() {}

  /**
   * The DRep accepted ratio {@code yes / totalExcludingAbstain} for a governance action, exactly
   * per upstream {@code dRepAcceptedRatio}:
   *
   * <ul>
   *   <li>a credentialed DRep that has <em>expired</em> is ignored (neither numerator nor total);
   *   <li>otherwise it counts by its vote: <b>Yes</b> → numerator + total, <b>No</b> or <em>did not
   *       vote</em> → total only, <b>Abstain</b> → neither (removed from the total);
   *   <li>the {@code always-no-confidence} pseudo-DRep joins the numerator + total for a {@code
   *       NoConfidence} action, else the total only;
   *   <li>the {@code always-abstain} pseudo-DRep is excluded from the total.
   * </ul>
   *
   * Returns {@link Ratio#ZERO} when the total is 0 (upstream's {@code %?} safe division).
   *
   * @param distr the DRep stake distribution (registered credentialed DReps + the two pseudo-DReps)
   * @param dRepVotes the DReps' votes on this action, by their credential
   * @param govActionIsNoConfidence whether the action being tallied is a {@code NoConfidence}
   * @param isExpired {@code true} for a DRep credential whose registration has expired
   */
  public static Ratio dRepAcceptedRatio(
      DRepStakeDistribution distr,
      Map<Credential, Vote> dRepVotes,
      boolean govActionIsNoConfidence,
      Predicate<Credential> isExpired) {
    long yes = 0;
    long total = 0;
    for (Map.Entry<DRep, Long> e : distr.perDRep().entrySet()) {
      long stake = e.getValue();
      switch (e.getKey()) {
        case DRep.Credentialed c -> {
          if (isExpired.test(c.credential())) {
            continue; // expired DRep — ignored entirely
          }
          Vote v = dRepVotes.get(c.credential());
          if (v == null) {
            total += stake; // did not vote → counts as No (denominator only)
          } else {
            switch (v) {
              case YES -> {
                yes += stake;
                total += stake;
              }
              case NO -> total += stake;
              case ABSTAIN -> {
                /* explicit abstain — removed from the total entirely */
              }
            }
          }
        }
        case DRep.NoConfidence n -> {
          total += stake;
          if (govActionIsNoConfidence) {
            yes += stake; // always-no-confidence backs a NoConfidence action
          }
        }
        case DRep.Abstain a -> {
          /* always-abstain — excluded from the total */
        }
      }
    }
    return total == 0 ? Ratio.ZERO : Ratio.of(yes, total);
  }

  /** Whether an accepted ratio meets a voting threshold: {@code ratio >= threshold}. */
  public static boolean accepts(Ratio acceptedRatio, Ratio threshold) {
    return acceptedRatio.compareTo(threshold) >= 0;
  }
}
