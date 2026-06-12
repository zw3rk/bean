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

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import java.util.Optional;

/**
 * The structural RATIFY guards — increment 5 of the live-pparams enactment milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}). Ported verbatim from upstream {@code
 * ratifyTransition} / {@code delayingAction} / {@code prevActionAsExpected} (cardano-ledger {@code
 * Conway/Rules/Ratify.hs}).
 *
 * <p>To enact a tabled action at the epoch boundary, {@code ratifyTransition} requires, in order:
 * {@code prevActionAsExpected} (its prev-action chain matches) ∧ a valid committee term (for {@code
 * UpdateCommittee}) ∧ {@code not rsDelayed} (no delaying action already enacted this epoch) ∧ the
 * treasury can cover a withdrawal ∧ {@code acceptedByEveryone} (the votes — {@link Ratify}). A
 * non-enacted action whose {@code expiresAfter < currentEpoch} is dropped; otherwise it carries to
 * the next epoch. This class provides the exact, self-contained guards: {@link #delayingAction},
 * {@link #isExpired}, and {@link #prevActionAsExpected}.
 *
 * <p>The surrounding fold — which threads an evolving enact-state through the ordered proposals (an
 * enacted {@code ParameterChange} shifts the pparams, hence the thresholds, that later same-epoch
 * proposals are judged against) and applies {@link Enact} — plus the live wiring (feeding the
 * stake/committee/expiry inputs from the chain at the epoch boundary) are the remaining integration
 * work; see the plan.
 */
public final class RatifyRules {

  private RatifyRules() {}

  /**
   * Whether enacting {@code action} delays all further enactment for the rest of the epoch
   * (upstream {@code delayingAction}): the four "delaying" actions are {@code NoConfidence}, {@code
   * HardForkInitiation}, {@code UpdateCommittee}, and {@code NewConstitution}.
   */
  public static boolean delayingAction(GovAction action) {
    return switch (action) {
      case GovAction.NoConfidence a -> true;
      case GovAction.HardForkInitiation a -> true;
      case GovAction.UpdateCommittee a -> true;
      case GovAction.NewConstitution a -> true;
      case GovAction.TreasuryWithdrawals a -> false;
      case GovAction.ParameterChange a -> false;
      case GovAction.InfoAction a -> false;
    };
  }

  /**
   * Whether a tabled action has expired (upstream {@code gasExpiresAfter < reCurrentEpoch}): an
   * action is still live in its expiry epoch and is dropped only once the current epoch passes it.
   */
  public static boolean isExpired(long expiresAfterEpoch, long currentEpoch) {
    return expiresAfterEpoch < currentEpoch;
  }

  /** The chained governance-action purposes (each keeps its own prev-action chain). */
  public enum Purpose {
    COMMITTEE,
    CONSTITUTION,
    HARD_FORK,
    PPARAMS
  }

  /**
   * The chain purpose of an action, or empty for the actions that do not chain ({@code InfoAction},
   * {@code TreasuryWithdrawals}). {@code NoConfidence} and {@code UpdateCommittee} share the
   * committee chain.
   */
  public static Optional<Purpose> purposeOf(GovAction action) {
    return switch (action) {
      case GovAction.NoConfidence a -> Optional.of(Purpose.COMMITTEE);
      case GovAction.UpdateCommittee a -> Optional.of(Purpose.COMMITTEE);
      case GovAction.NewConstitution a -> Optional.of(Purpose.CONSTITUTION);
      case GovAction.HardForkInitiation a -> Optional.of(Purpose.HARD_FORK);
      case GovAction.ParameterChange a -> Optional.of(Purpose.PPARAMS);
      case GovAction.TreasuryWithdrawals a -> Optional.empty();
      case GovAction.InfoAction a -> Optional.empty();
    };
  }

  /**
   * The currently-enacted parent action id for each chained purpose (upstream {@code GovRelation};
   * empty at the chain root). A proposal's {@code prevGovActionId} must equal the parent of its
   * purpose for it to be eligible.
   */
  public record GovRelation(
      Optional<GovActionId> committee,
      Optional<GovActionId> constitution,
      Optional<GovActionId> hardFork,
      Optional<GovActionId> pparams) {

    public static final GovRelation ROOT =
        new GovRelation(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());

    public Optional<GovActionId> forPurpose(Purpose purpose) {
      return switch (purpose) {
        case COMMITTEE -> committee;
        case CONSTITUTION -> constitution;
        case HARD_FORK -> hardFork;
        case PPARAMS -> pparams;
      };
    }

    /** This relation with the given purpose's parent advanced to {@code id} (on enactment). */
    public GovRelation withEnacted(Purpose purpose, GovActionId id) {
      Optional<GovActionId> e = Optional.of(id);
      return switch (purpose) {
        case COMMITTEE -> new GovRelation(e, constitution, hardFork, pparams);
        case CONSTITUTION -> new GovRelation(committee, e, hardFork, pparams);
        case HARD_FORK -> new GovRelation(committee, constitution, e, pparams);
        case PPARAMS -> new GovRelation(committee, constitution, hardFork, e);
      };
    }
  }

  /**
   * Whether {@code action}'s prev-action chain matches the currently-enacted parent for its purpose
   * (upstream {@code prevActionAsExpected}). Actions that do not chain ({@code InfoAction}, {@code
   * TreasuryWithdrawals}) are always "as expected".
   */
  public static boolean prevActionAsExpected(GovAction action, GovRelation enacted) {
    Optional<Purpose> purpose = purposeOf(action);
    if (purpose.isEmpty()) {
      return true; // does not participate in any prev-action chain
    }
    return action.prevActionId().equals(enacted.forPurpose(purpose.get()));
  }
}
