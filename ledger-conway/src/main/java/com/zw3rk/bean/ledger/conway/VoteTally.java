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
import java.util.List;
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
 * whose {@code reCurrentEpoch > drepExpiry} — {@code reCurrentEpoch} being the epoch that just
 * COMPLETED, one behind the boundary being entered). The DRep distribution already excludes
 * unregistered credentials (see {@link DRepStakeDistribution}); expiry — which the distribution
 * does not track — is therefore injected here, matching upstream where the registration+expiry
 * check lives in the tally rather than the distribution.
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
    return dRepAcceptedRatio(distr, dRepVotes, govActionIsNoConfidence, isExpired, c -> true);
  }

  /**
   * As above, with one more gate for a caller that cannot know every DRep's expiry exactly
   * (L-RATFRZ): a <b>Yes</b> from a credentialed DRep for which {@code yesProvablyActive} is false
   * is ignored entirely — neither numerator nor total. Dropping a Yes can only LOWER the ratio, so
   * a caller that reports "not expired" for every DRep it cannot place (keeping every No and every
   * non-vote in the total, which also only lowers the ratio) and gates each Yes on a proof of
   * activity gets a ratio that is never above the one upstream computes: it may under-ratify, it
   * cannot over-ratify.
   */
  public static Ratio dRepAcceptedRatio(
      DRepStakeDistribution distr,
      Map<Credential, Vote> dRepVotes,
      boolean govActionIsNoConfidence,
      Predicate<Credential> isExpired,
      Predicate<Credential> yesProvablyActive) {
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
                if (yesProvablyActive.test(c.credential())) {
                  yes += stake;
                  total += stake;
                } // else: a Yes we cannot prove comes from an unexpired DRep — ignored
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

  /**
   * A stake pool's default vote when it does not vote on an action — derived from what its
   * reward-account is delegated to (upstream {@code defaultStakePoolVote}): an always-no-confidence
   * DRep ⇒ {@link #NO_CONFIDENCE}, an always-abstain DRep ⇒ {@link #ABSTAIN}, anything else ⇒
   * {@link #NO}.
   */
  public enum DefaultVote {
    NO,
    ABSTAIN,
    NO_CONFIDENCE
  }

  /**
   * One pool's contribution to the SPO tally: its active {@code stake}, its explicit {@code vote}
   * (or {@code null} if it did not vote on the action), and its {@link DefaultVote} (used only when
   * it did not vote and the action is not a hard fork and we are past the bootstrap phase).
   */
  public record PoolVote(long stake, Vote vote, DefaultVote defaultVote) {}

  /**
   * The SPO accepted ratio {@code yes / (totalActiveStake - abstain)} for a governance action,
   * exactly per upstream {@code spoAcceptedRatio} (cardano-ledger {@code Conway/Rules/Ratify.hs}):
   *
   * <ul>
   *   <li>an explicit vote counts <b>Yes</b> → numerator, <b>Abstain</b> → removed from the
   *       denominator, <b>No</b> → denominator only;
   *   <li>a pool that did <em>not</em> vote: for a {@code HardForkInitiation} it is a No (stays in
   *       the denominator); in the Conway bootstrap phase it abstains; otherwise it falls back to
   *       its {@link DefaultVote} — {@code ABSTAIN} ⇒ abstain, {@code NO_CONFIDENCE} ⇒ Yes only for
   *       a {@code NoConfidence} action (else No), {@code NO} ⇒ No.
   * </ul>
   *
   * Returns {@link Ratio#ZERO} when the denominator is not positive (the {@code %?} safe division).
   *
   * @param pools each active pool's stake + (nullable) vote + default vote
   * @param totalActiveStake the total active stake (the {@code PoolDistr} total)
   * @param isHardForkInitiation whether the action is a {@code HardForkInitiation}
   * @param isNoConfidence whether the action is a {@code NoConfidence}
   * @param bootstrapPhase whether the protocol is still in the Conway bootstrap phase (major 9)
   */
  public static Ratio spoAcceptedRatio(
      List<PoolVote> pools,
      long totalActiveStake,
      boolean isHardForkInitiation,
      boolean isNoConfidence,
      boolean bootstrapPhase) {
    long yes = 0;
    long abstain = 0;
    for (PoolVote p : pools) {
      long stake = p.stake();
      Vote v = p.vote();
      if (v == null) {
        if (isHardForkInitiation) {
          // a non-voting pool counts as No on a hard fork (stays in the denominator)
        } else if (bootstrapPhase) {
          abstain += stake; // bootstrap: non-voters abstain
        } else {
          switch (p.defaultVote()) {
            case NO_CONFIDENCE -> {
              if (isNoConfidence) {
                yes += stake; // default-no-confidence backs a NoConfidence action
              }
              // otherwise No (denominator only)
            }
            case ABSTAIN -> abstain += stake;
            case NO -> {
              /* No (denominator only) */
            }
          }
        }
      } else {
        switch (v) {
          case YES -> yes += stake;
          case ABSTAIN -> abstain += stake;
          case NO -> {
            /* No (denominator only) */
          }
        }
      }
    }
    long denominator = totalActiveStake - abstain;
    return denominator <= 0 ? Ratio.ZERO : Ratio.of(yes, denominator);
  }

  /**
   * The SPO accepted ratio as {@link #spoAcceptedRatio(List, long, boolean, boolean, boolean)},
   * joining each pool's stake/default with its vote directly instead of materialising an
   * intermediate {@link PoolVote} list. Numerically identical to building that list and delegating.
   */
  static Ratio spoAcceptedRatio(
      List<GovernanceEnactment.SpoStake> pools,
      Map<Credential, Vote> poolVotes,
      long totalActiveStake,
      boolean isHardForkInitiation,
      boolean isNoConfidence,
      boolean bootstrapPhase) {
    long yes = 0;
    long abstain = 0;
    for (GovernanceEnactment.SpoStake pool : pools) {
      long stake = pool.stake();
      Vote v = poolVotes.get(pool.poolId());
      if (v == null) {
        if (isHardForkInitiation) {
          // a non-voting pool counts as No on a hard fork (stays in the denominator)
        } else if (bootstrapPhase) {
          abstain += stake; // bootstrap: non-voters abstain
        } else {
          switch (pool.defaultVote()) {
            case NO_CONFIDENCE -> {
              if (isNoConfidence) {
                yes += stake; // default-no-confidence backs a NoConfidence action
              }
              // otherwise No (denominator only)
            }
            case ABSTAIN -> abstain += stake;
            case NO -> {
              /* No (denominator only) */
            }
          }
        }
      } else {
        switch (v) {
          case YES -> yes += stake;
          case ABSTAIN -> abstain += stake;
          case NO -> {
            /* No (denominator only) */
          }
        }
      }
    }
    long denominator = totalActiveStake - abstain;
    return denominator <= 0 ? Ratio.ZERO : Ratio.of(yes, denominator);
  }

  /**
   * One constitutional-committee member's contribution to the committee tally. {@code counts} is
   * false when the member does not count toward the vote at all — upstream {@code
   * committeeAcceptedRatio} excludes a member whose term has <em>expired</em> ({@code currentEpoch
   * > expiry}), who has <em>resigned</em>, or who has <em>no hot credential</em> registered. When
   * it counts, {@code vote} is its hot-credential's vote on the action ({@code null} if it did not
   * vote).
   */
  public record CommitteeVote(boolean counts, Vote vote) {}

  /**
   * The constitutional-committee accepted ratio {@code yes / totalExcludingAbstain}, exactly per
   * upstream {@code committeeAcceptedRatio} (cardano-ledger {@code Conway/Rules/Ratify.hs}). The
   * committee votes by <b>head count</b> (one per member), not by stake: a counting member's
   * <b>Yes</b> → numerator + total, <b>No</b> or <em>did not vote</em> → total only, <b>Abstain</b>
   * → neither; a non-counting member (expired / resigned / no hot credential) is ignored. Returns
   * {@link Ratio#ZERO} when the total is 0.
   */
  public static Ratio committeeAcceptedRatio(List<CommitteeVote> members) {
    long yes = 0;
    long total = 0;
    for (CommitteeVote m : members) {
      if (!m.counts()) {
        continue; // expired / resigned / no hot credential — ignored
      }
      Vote v = m.vote();
      if (v == null) {
        total += 1; // did not vote → counts as No (denominator only)
      } else {
        switch (v) {
          case YES -> {
            yes += 1;
            total += 1;
          }
          case NO -> total += 1;
          case ABSTAIN -> {
            /* abstain — removed from the total */
          }
        }
      }
    }
    return total == 0 ? Ratio.ZERO : Ratio.of(yes, total);
  }

  /**
   * The constitutional-committee accepted ratio as {@link #committeeAcceptedRatio(List)}, reading
   * each member's counting state and hot-credential vote directly instead of materialising an
   * intermediate {@link CommitteeVote} list. Numerically identical to building that list and
   * delegating.
   */
  /**
   * As {@link #committeeAcceptedRatio(GovernanceEnactment.CommitteeState, Map)}, over a precomputed
   * active hot-credential set: the per-epoch caller builds it once and shares it across every
   * action's tally instead of re-scanning the members per action.
   */
  static Ratio committeeAcceptedRatio(
      List<Credential> activeHotCredentials, Map<Credential, Vote> committeeVotes) {
    long yes = 0;
    long total = 0;
    for (Credential hot : activeHotCredentials) {
      Vote v = committeeVotes.get(hot);
      if (v == null) {
        total += 1; // did not vote → counts as No (denominator only)
      } else {
        switch (v) {
          case YES -> {
            yes += 1;
            total += 1;
          }
          case NO -> total += 1;
          case ABSTAIN -> {
            /* abstain — removed from the total */
          }
        }
      }
    }
    return total == 0 ? Ratio.ZERO : Ratio.of(yes, total);
  }

  static Ratio committeeAcceptedRatio(
      GovernanceEnactment.CommitteeState committee, Map<Credential, Vote> committeeVotes) {
    long yes = 0;
    long total = 0;
    for (GovernanceEnactment.CommitteeMember m : committee.members()) {
      if (!(m.active() && m.hotCredential().isPresent())) {
        continue; // expired / resigned / no hot credential — ignored
      }
      Vote v = committeeVotes.get(m.hotCredential().get());
      if (v == null) {
        total += 1; // did not vote → counts as No (denominator only)
      } else {
        switch (v) {
          case YES -> {
            yes += 1;
            total += 1;
          }
          case NO -> total += 1;
          case ABSTAIN -> {
            /* abstain — removed from the total */
          }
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
