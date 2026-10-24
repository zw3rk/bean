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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.lang.foreign.MemorySegment;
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
 * <p><b>Which checks remain monitor-only.</b> Unlike the stateless GOV checks ({@code
 * ProposalDepositIncorrect}, network-id, {@code ZeroTreasuryWithdrawals} — already enforced in
 * {@link LedgerValidator#requireGovernanceProposals}) and the static role×action matrix ({@code
 * DisallowedVoters} — enforced in {@link LedgerValidator#requireDisallowedVoters} for resolvable
 * actions), action existence/expiry and prev-action chaining judge against bean's accumulated
 * governance view. Those checks retain the documented monitor/enforcement posture. Return-account
 * existence is different: the live certificate tracker is authoritative and forkable, so {@link
 * LedgerValidator} enforces it against the exact post-CERTS state.
 *
 * <p>All methods are side-effect-free and null-tolerant at the state boundary (a missing map/epoch
 * disables the corresponding pure check rather than throwing). Production construction sites add
 * their own fail-closed completeness guards before calling an enforcing check.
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
   * Deposit-return-account existence ({@code ProposalReturnAccountDoesNotExist}): a proposal's
   * deposit is refunded to its return account, and that account must be registered. A {@code null}
   * {@link CertState} disables this pure helper; armed production validators reject missing
   * certificate state before calling it.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:505-508}: {@code isAccountRegistered
   * (refundAddress ^. accountAddressCredentialL) (certDState ^. accountsL)}. The return address is
   * an {@code AccountAddress}, so its credential exists only for exactly 29 bytes with header
   * {@code e0}, {@code e1}, {@code f0} or {@code f1}, and bit 4 of the header says whether it is a
   * script ({@link Addresses#isAccountAddress}, {@link Addresses#rewardAccountCredential}). The
   * relays' {@code cardano-ledger-conway-1.22.1.0} has the same rule ({@code
   * Rules/Gov.hs:516-519}).
   *
   * <p>T9: bytes that are no account address are flagged too. They name no account, so none is
   * registered under them, whatever is registered under the 28 bytes that follow their first byte.
   * Upstream never judges such a proposal: its transaction does not decode.
   */
  public static List<Divergence> unregisteredReturnAccounts(
      List<ProposalProcedure> proposals, CertState certState) {
    List<Divergence> out = new ArrayList<>();
    if (proposals == null || certState == null) {
      return out;
    }
    for (ProposalProcedure p : proposals) {
      if (!Addresses.isAccountAddress(p.rewardAccount())) {
        out.add(
            new Divergence(
                "ProposalReturnAccountDoesNotExist",
                "proposal return account is not an account address (29 bytes, header e0, e1, f0"
                    + " or f1), so no account is registered under it"));
      } else if (!certState.isStakeRegistered(
          Addresses.rewardAccountCredential(p.rewardAccount()))) {
        out.add(
            new Divergence(
                "ProposalReturnAccountDoesNotExist",
                "proposal return account stake credential not registered"));
      }
    }
    return out;
  }

  /**
   * Treasury-withdrawal beneficiary registration ({@code
   * TreasuryWithdrawalReturnAccountsDoNotExist}): outside the Conway bootstrap phase every
   * beneficiary account a {@code TreasuryWithdrawals} action pays must be a registered stake
   * account. A {@code null} proposals list or {@code null} {@link CertState} disables this pure
   * helper; armed production validators reject missing certificate state before calling it.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:509-520}: {@code
   * TreasuryWithdrawalReturnAccountsDoNotExist}, the per-target form of the deposit-return-account
   * rule ({@link #unregisteredReturnAccounts}). Bytes that are no account address are flagged too:
   * they name no account, so none is registered under them.
   */
  public static List<Divergence> unregisteredTreasuryWithdrawalAccounts(
      List<ProposalProcedure> proposals, CertState certState) {
    List<Divergence> out = new ArrayList<>();
    if (proposals == null || certState == null) {
      return out;
    }
    for (ProposalProcedure p : proposals) {
      if (!(p.action() instanceof GovAction.TreasuryWithdrawals withdrawals)) {
        continue;
      }
      for (byte[] target : withdrawals.rewardAccounts()) {
        if (!Addresses.isAccountAddress(target)) {
          out.add(
              new Divergence(
                  "TreasuryWithdrawalReturnAccountsDoNotExist",
                  "treasury withdrawal target is not an account address (29 bytes, header e0,"
                      + " e1, f0 or f1), so no account is registered under it"));
        } else if (!certState.isStakeRegistered(Addresses.rewardAccountCredential(target))) {
          out.add(
              new Divergence(
                  "TreasuryWithdrawalReturnAccountsDoNotExist",
                  "treasury withdrawal target stake credential not registered"));
        }
      }
    }
    return out;
  }

  /**
   * {@code pvMajor pv < natVersion @11 || isValid (/= 0) ppuNOptL}: the first protocol major at
   * which a parameter change may not set {@code nOpt} to 0.
   */
  static final int N_OPT_NONZERO_MAJOR = 11;

  /**
   * {@code MalformedProposal} (GOV Sum 1): why the {@code protocol_param_update} of {@code action}
   * is not well formed at {@code protocolMajor}, or empty.
   *
   * <p>GOV runs {@code actionWellFormed} on every proposal (cardano-ledger {@code a8202cd7f3},
   * {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:393-399}, called at {@code
   * :501-502}); for a {@code ParameterChange} it is {@code ppuWellFormed pv ppd} ({@code
   * Conway/PParams.hs:936-956}, Dijkstra's at {@code Dijkstra/PParams.hs:1149-1166}). Of its tests
   * this judges the empty update ({@code ppu /= emptyPParamsUpdate}) and every non-zero test:
   *
   * <ul>
   *   <li>ungated {@code /= 0}: keys {@code 2} ({@code maxBlockBodySize}), {@code 3} ({@code
   *       maxTxSize}), {@code 4} ({@code maxBlockHeaderSize}), {@code 6} ({@code poolDeposit}),
   *       {@code 22} ({@code maxValueSize}), {@code 23} ({@code collateralPercentage}), {@code 28}
   *       ({@code committeeMaxTermLength}), {@code 29} ({@code govActionLifetime}), {@code 30}
   *       ({@code govActionDeposit}), {@code 31} ({@code dRepDeposit}). A lifetime of 0 expires a
   *       proposal in the epoch after it is tabled and returns its deposit one boundary later; with
   *       {@code nOpt} 0 the reward formula pays every pool nothing. Dijkstra's instance has the
   *       {@code nOpt} test without the version guard ({@code
   *       eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:895-913}), and Dijkstra is
   *       major 12, so one bound serves both eras.
   *   <li>{@code protocolMajor != 9}: key {@code 17} ({@code coinsPerUtxoByte /= 0}).
   *   <li>{@code protocolMajor >= 11}: key {@code 8} ({@code nOpt /= 0}).
   *   <li>{@code protocolMajor >= 12}: key {@code 7} ({@code poolRetireMaxEpoch} / {@code eMax /=
   *       0}).
   * </ul>
   *
   * A field the update does not set passes ({@code isValid}'s {@code SNothing}). The relays' {@code
   * cardano-ledger-conway-1.22.1.0} has the same tests ({@code Conway/PParams.hs:934-954}, {@code
   * Conway/Rules/Gov.hs:404-410}, called at {@code :512-513}).
   *
   * <p>An update that does not decode is not judged either. The decoder is the verdict on its
   * shape, and every wire, block and replay path has typed the update with the reader used here
   * ({@code PParamUpdateGrammar}) before a rule sees the transaction; only a hand-built action can
   * carry bytes it refuses.
   */
  public static Optional<String> malformedParameterChange(GovAction action, int protocolMajor) {
    if (!(action instanceof GovAction.ParameterChange change)) {
      return Optional.empty();
    }
    byte[] raw = change.protocolParamUpdate();
    try {
      CborReader head = new CborReader(MemorySegment.ofArray(raw));
      long len = head.readMapHeader();
      if (len == 0 || (len < 0 && head.tryReadBreak())) {
        return Optional.of("empty protocol_param_update");
      }
    } catch (RuntimeException notAMap) {
      return Optional.empty();
    }
    long[] badKey = {-1};
    try {
      PParamUpdateGrammar.read(
          new CborReader(MemorySegment.ofArray(raw)),
          PParamUpdateGrammar.storedRules(),
          new PParamUpdateGrammar.Sink() {
            @Override
            public void word(long key, long value) {
              if (value != 0 || badKey[0] >= 0) {
                return;
              }
              if (key == 2
                  || key == 3
                  || key == 4
                  || key == 6
                  || key == 22
                  || key == 23
                  || key == 28
                  || key == 29
                  || key == 30
                  || key == 31
                  || (key == 17 && protocolMajor != 9)
                  || (key == 8 && protocolMajor >= N_OPT_NONZERO_MAJOR)
                  || (key == 7 && protocolMajor >= 12)) {
                badKey[0] = key;
              }
            }
          });
    } catch (RuntimeException unreadable) {
      return malformedParameterChangeLegacy(change, protocolMajor);
    }
    return badKey[0] >= 0
        ? Optional.of("protocol_param_update sets key " + badKey[0] + " to 0")
        : Optional.empty();
  }

  /**
   * The pre-LED9-1 verdict (A10): the two update fields σ keeps itself, read through {@link
   * EnactedParamUpdate}. The grammar walk above reads the same bytes with the same reader, so this
   * runs only when that walk refuses them.
   */
  private static Optional<String> malformedParameterChangeLegacy(
      GovAction.ParameterChange change, int protocolMajor) {
    EnactedParamUpdate update;
    try {
      update = EnactedParamUpdate.decode(change.protocolParamUpdate());
    } catch (RuntimeException unreadable) {
      return Optional.empty();
    }
    if (update.govActionLifetime().isPresent() && update.govActionLifetime().getAsLong() == 0) {
      return Optional.of("govActionLifetime to 0");
    }
    if (protocolMajor >= N_OPT_NONZERO_MAJOR
        && update.nOpt().isPresent()
        && update.nOpt().getAsLong() == 0) {
      return Optional.of("nOpt to 0");
    }
    return Optional.empty();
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

  private static String idStr(GovActionId id) {
    return java.util.HexFormat.of().formatHex(id.txId()) + "#" + id.index();
  }
}
