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
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The Conway GOV rule's <em>state-dependent</em> vote/proposal checks (HE-B3, {@code
 * lode/plan/honest-enforcing-node.md}): {@code GovActionsDoNotExist}, {@code
 * VotingOnExpiredGovAction}, {@code InvalidPrevGovActionId}, and deposit-return-account existence.
 * Each is a <b>pure function</b> of the transaction plus the governance/cert state it judges
 * against, returning the violations it finds rather than throwing — so it is exhaustively
 * unit-testable in controlled state (the reject corpus, {@code GovRejectCorpusTest}) and can be run
 * either as an enforcing gate (in known state) or as monitor-only telemetry on the live follow.
 *
 * <p><b>Why monitor-only on the live follow (the flip is gated).</b> Unlike the stateless GOV
 * checks ({@code ProposalDepositIncorrect}, network-id, {@code ZeroTreasuryWithdrawals} — already
 * enforced in {@link LedgerValidator#requireGovernanceProposals}) and the static role×action matrix
 * ({@code DisallowedVoters} — enforced in {@link LedgerValidator#requireDisallowedVoters} for
 * resolvable actions), these four judge against bean's <em>accumulated</em> governance view. While
 * bean is catching up, or within a block whose earlier txs table the action a later tx votes on,
 * that view can legitimately lag the chain — so rejecting on it risks a self-inflicted split. They
 * therefore run as detections feeding {@link com.zw3rk.bean.node.RejectTelemetry}; the
 * enforce flip is gated on a soak that confirms zero divergence once the live GovState is
 * authoritative (the same monitor→enforce discipline as the phase-2 {@code is_valid} recompute).
 *
 * <p>All methods are side-effect-free and null-tolerant at the state boundary (a missing map/epoch
 * disables the corresponding check rather than throwing), keeping the live wiring fail-open.
 */
public final class GovStateChecks {

  private GovStateChecks() {}

  /** One detected governance divergence: the rule name and a human-readable detail. */
  public record Divergence(String rule, String detail) {}

  /**
   * {@code GovActionsDoNotExist}: every gov-action a vote targets must be currently known — either
   * tabled on-chain or enacted/expired this epoch (cardano-ledger {@code GovActionsDoNotExist}, the
   * {@code proposalsActionsMap} membership test). A vote on an id outside {@code knownActionIds} is
   * flagged. An empty/absent known-set disables the check (returns no divergences) to stay
   * fail-open before the live GovState is seeded.
   */
  public static List<Divergence> votesOnUnknownActions(
      TxGovernance gov, Set<GovActionId> knownActionIds) {
    List<Divergence> out = new ArrayList<>();
    if (gov == null || knownActionIds == null || knownActionIds.isEmpty()) {
      return out;
    }
    for (Map.Entry<Voter, Map<GovActionId, Vote>> e : gov.votes().entrySet()) {
      for (GovActionId id : e.getValue().keySet()) {
        if (!knownActionIds.contains(id)) {
          out.add(new Divergence("GovActionsDoNotExist", "vote on unknown action " + idStr(id)));
        }
      }
    }
    return out;
  }

  /**
   * {@code VotingOnExpiredGovAction}: a gov action expires {@code govActionLifetime} epochs after
   * the epoch it was proposed in; a vote in an epoch later than {@code proposedEpoch + lifetime} is
   * on an expired action (cardano-ledger {@code VotingOnExpiredGovAction}, {@code
   * gasExpiresAfter}). A {@code null}/empty {@code proposedEpoch} map disables the check (fail-open
   * until proposal epochs are tracked live).
   */
  public static List<Divergence> votesOnExpiredActions(
      TxGovernance gov,
      Map<GovActionId, Long> proposedEpoch,
      long govActionLifetime,
      long currentEpoch) {
    List<Divergence> out = new ArrayList<>();
    if (gov == null || proposedEpoch == null || proposedEpoch.isEmpty()) {
      return out;
    }
    for (Map.Entry<Voter, Map<GovActionId, Vote>> e : gov.votes().entrySet()) {
      for (GovActionId id : e.getValue().keySet()) {
        Long proposed = proposedEpoch.get(id);
        if (proposed != null && currentEpoch > proposed + govActionLifetime) {
          out.add(
              new Divergence(
                  "VotingOnExpiredGovAction",
                  "vote on action "
                      + idStr(id)
                      + " expired at epoch "
                      + (proposed + govActionLifetime)
                      + " (now "
                      + currentEpoch
                      + ")"));
        }
      }
    }
    return out;
  }

  /**
   * The per-purpose enacted-root pointers a proposal's {@code prevActionId} must chain from — the
   * Conway {@code GovRelation} roots (the latest enacted action of each independent lineage).
   * {@code Optional.empty()} root = genesis (nothing enacted yet for that purpose).
   */
  public record PrevRoots(
      Optional<GovActionId> pparamUpdate,
      Optional<GovActionId> hardFork,
      Optional<GovActionId> committee,
      Optional<GovActionId> constitution) {

    /** No lineage enacted yet (every root genesis) — the from-snapshot starting point. */
    public static final PrevRoots GENESIS =
        new PrevRoots(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
  }

  /**
   * {@code InvalidPrevGovActionId}: a proposal that chains (every action except {@code
   * TreasuryWithdrawals}/{@code InfoAction}) must point its {@code prevActionId} at the current
   * root of its lineage <em>or</em> at another action already tabled in the same lineage forest
   * (cardano-ledger {@code checkPrevActIds} over the {@code Proposals} forest). {@code
   * NoConfidence} and {@code UpdateCommittee} share the committee lineage. This is the conservative
   * monitor form: a {@code prevActionId} matching neither the enacted root nor a tabled id is
   * flagged. Because the full forest-sibling test needs the live proposal tree, it stays
   * monitor-only.
   *
   * @param tabledIds the set of currently-tabled gov-action ids (valid sibling targets)
   */
  public static List<Divergence> invalidPrevActionIds(
      List<ProposalProcedure> proposals, PrevRoots roots, Set<GovActionId> tabledIds) {
    List<Divergence> out = new ArrayList<>();
    if (proposals == null || roots == null) {
      return out;
    }
    for (ProposalProcedure p : proposals) {
      GovAction a = p.action();
      Optional<GovActionId> prev = prevOf(a);
      Optional<GovActionId> root = rootFor(a, roots);
      if (root == null) {
        continue; // a non-chaining action (TreasuryWithdrawals/InfoAction)
      }
      boolean ok =
          prev.equals(root)
              || (prev.isPresent() && tabledIds != null && tabledIds.contains(prev.get()));
      if (!ok) {
        out.add(
            new Divergence(
                "InvalidPrevGovActionId",
                a.getClass().getSimpleName()
                    + " prevActionId "
                    + prev.map(GovStateChecks::idStr).orElse("none")
                    + " does not chain from root "
                    + root.map(GovStateChecks::idStr).orElse("genesis")));
      }
    }
    return out;
  }

  /**
   * Deposit-return-account existence: a proposal's deposit is refunded to its reward account, whose
   * stake credential must be registered (cardano-ledger's proposal {@code returnAddr} /
   * reward-account check). A {@code null} {@link CertState} disables the check (fail-open before
   * the live cert state is seeded — {@code [[deployable-bundle-make-dist]]} / HE-B2.6 snapshot
   * seed).
   */
  public static List<Divergence> unregisteredReturnAccounts(
      List<ProposalProcedure> proposals, CertState certState) {
    List<Divergence> out = new ArrayList<>();
    if (proposals == null || certState == null) {
      return out;
    }
    for (ProposalProcedure p : proposals) {
      Optional<Credential> cred = accountCredential(p.rewardAccount());
      if (cred.isPresent() && !certState.isStakeRegistered(cred.get())) {
        out.add(
            new Divergence(
                "ProposalReturnAccountDoesNotExist",
                "proposal return account stake credential not registered"));
      }
    }
    return out;
  }

  // ---- helpers ------------------------------------------------------------------------------

  /**
   * The {@code prevActionId} of a chaining action; {@code Optional.empty()} means "genesis root".
   */
  private static Optional<GovActionId> prevOf(GovAction a) {
    return switch (a) {
      case GovAction.ParameterChange pc -> pc.prevActionId();
      case GovAction.HardForkInitiation hf -> hf.prevActionId();
      case GovAction.NoConfidence nc -> nc.prevActionId();
      case GovAction.UpdateCommittee uc -> uc.prevActionId();
      case GovAction.NewConstitution ncn -> ncn.prevActionId();
      default -> Optional.empty();
    };
  }

  /**
   * The lineage root a chaining action must point at, or {@code null} for the two non-chaining
   * actions ({@code TreasuryWithdrawals}, {@code InfoAction}) which carry no {@code prevActionId}.
   */
  private static Optional<GovActionId> rootFor(GovAction a, PrevRoots roots) {
    return switch (a) {
      case GovAction.ParameterChange pc -> roots.pparamUpdate();
      case GovAction.HardForkInitiation hf -> roots.hardFork();
      case GovAction.NoConfidence nc -> roots.committee();
      case GovAction.UpdateCommittee uc -> roots.committee();
      case GovAction.NewConstitution ncn -> roots.constitution();
      default -> null;
    };
  }

  /**
   * The bare stake {@link Credential} of a {@code header ‖ 28-byte hash} reward account (header bit
   * {@code 0x10} set ⇒ script credential); {@code Optional.empty()} for a malformed account.
   */
  private static Optional<Credential> accountCredential(byte[] account) {
    if (account == null || account.length != 29) {
      return Optional.empty();
    }
    byte[] hash = new byte[28];
    System.arraycopy(account, 1, hash, 0, 28);
    boolean script = (account[0] & 0x10) != 0;
    return Optional.of(script ? Credential.scriptHash(hash) : Credential.keyHash(hash));
  }

  private static String idStr(GovActionId id) {
    return java.util.HexFormat.of().formatHex(id.txId()) + "#" + id.index();
  }
}
