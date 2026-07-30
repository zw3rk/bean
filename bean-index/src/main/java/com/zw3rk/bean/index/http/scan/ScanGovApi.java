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
package com.zw3rk.bean.index.http.scan;

import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.LedgerProjection.GovernanceState;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.GovernanceAction;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Proposal;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Rational;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Role;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Vote;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Voter;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Reshapes on-chain governance into cardanoscan.io's shapes ({@code /drep/:x}, {@code
 * /govAction/:x}, {@code /votes/*}, DRep list). The tabled proposals, votes (raw NO/YES/ABSTAIN
 * tally), and the DRep registry + anchors are on-chain-derivable from {@link LedgerProjection}.
 *
 * <p>Stake-weighted DRep/action values and committee state arrive through the owner-neutral {@link
 * GovernanceQueryService}. Missing values retain the historical honest null stubs.
 */
public final class ScanGovApi {

  private static final HexFormat HEX = HexFormat.of();

  private final LedgerProjection ledger;
  private final GovernanceQueryService query;

  public ScanGovApi(LedgerProjection ledger) {
    this(ledger, GovernanceQueryService.EMPTY);
  }

  public ScanGovApi(LedgerProjection ledger, GovernanceQueryService query) {
    this.ledger = java.util.Objects.requireNonNull(ledger, "ledger");
    this.query = query == null ? GovernanceQueryService.EMPTY : query;
  }

  /** Neutral read service implemented by the temporary root accounting adapter. */
  public interface GovernanceQueryService {
    GovernanceQueryService EMPTY =
        new GovernanceQueryService() {
          @Override
          public OptionalLong drepVotingPower(LedgerStateEventProjection.Credential drep) {
            return OptionalLong.empty();
          }

          @Override
          public Optional<ActionVotingPower> actionVotingPower(ActionId action) {
            return Optional.empty();
          }

          @Override
          public Optional<CommitteeSnapshot> committeeState() {
            return Optional.empty();
          }
        };

    OptionalLong drepVotingPower(LedgerStateEventProjection.Credential drep);

    Optional<ActionVotingPower> actionVotingPower(ActionId action);

    Optional<CommitteeSnapshot> committeeState();
  }

  public record ActionVotingPower(Rational drep, Rational spo, Optional<Rational> committee) {
    public ActionVotingPower {
      java.util.Objects.requireNonNull(drep, "drep");
      java.util.Objects.requireNonNull(spo, "spo");
      committee = java.util.Objects.requireNonNull(committee, "committee");
    }
  }

  public record CommitteeSnapshot(
      boolean confidence,
      OptionalLong asOfEpoch,
      Rational threshold,
      List<CommitteeMemberSnapshot> members) {
    public CommitteeSnapshot {
      asOfEpoch = java.util.Objects.requireNonNull(asOfEpoch, "asOfEpoch");
      java.util.Objects.requireNonNull(threshold, "threshold");
      members = List.copyOf(java.util.Objects.requireNonNull(members, "members"));
    }
  }

  public record CommitteeMemberSnapshot(
      LedgerStateEventProjection.Credential cold,
      Optional<LedgerStateEventProjection.Credential> hot,
      long termEpoch,
      boolean resigned) {
    public CommitteeMemberSnapshot {
      java.util.Objects.requireNonNull(cold, "cold");
      hot = java.util.Objects.requireNonNull(hot, "hot");
      if (termEpoch < 0) {
        throw new IllegalArgumentException("termEpoch must be nonnegative");
      }
    }
  }

  /** {@code /governance/dRep/list}: every registered DRep credential + its anchor. */
  public String dreps() {
    Map<LedgerStateEventProjection.Credential, Anchor> anchors = ledger.drepAnchors();
    Json.Arr arr = Json.arr();
    for (LedgerStateEventProjection.Credential drep : ledger.dreps()) {
      arr.raw(drepJson(drep, anchors.get(drep)));
    }
    return arr.build();
  }

  /**
   * {@code /drep/:x} + {@code /api/v1/governance/dRep}: a DRep's registration, anchor, and votes.
   */
  public Optional<String> drep(LedgerStateEventProjection.Credential drep) {
    if (!ledger.isRegisteredDRep(drep)) {
      return Optional.empty();
    }
    Json.Obj o =
        Json.obj()
            .str("drepIdHex", HEX.formatHex(drep.hash()))
            .bool("isScript", drep.script())
            .bool("registered", true);
    Anchor anchor = ledger.drepAnchors().get(drep);
    o = anchor == null ? o.nul("anchor") : o.raw("anchor", anchorJson(anchor));
    o.raw("votes", votesByVoter(drep));
    // Stake-weighted voting power = Σ active stake of the credentials that vote-delegate to this
    // DRep — served when the vote-delegation graph + a stake source are wired, else honestly null.
    OptionalLong votingPower = query.drepVotingPower(drep);
    if (votingPower.isPresent()) {
      o.num("votingPower", votingPower.getAsLong());
    } else {
      ScanStubs.GOVERNANCE.stub(o, "votingPower");
    }
    return Optional.of(o.build());
  }

  /** {@code /governance/action/list}: every tabled governance action + its raw vote tally. */
  public String proposals() {
    GovernanceState gov = ledger.governance();
    Json.Arr arr = Json.arr();
    gov.tabledProposals().forEach((id, p) -> arr.raw(actionJson(gov, id, p)));
    return arr.build();
  }

  /**
   * {@code /govAction/:x} + {@code /api/v1/governance/action}: one action's detail + vote tally.
   */
  public Optional<String> action(ActionId id) {
    GovernanceState gov = ledger.governance();
    return gov.proposal(id).map(p -> actionJson(gov, id, p));
  }

  /** {@code /votes/byAction}: the per-voter votes cast on an action. */
  public String votesByAction(ActionId id) {
    Json.Arr arr = Json.arr();
    ledger
        .governance()
        .votesFor(id)
        .forEach(
            (voter, vote) ->
                arr.raw(
                    Json.obj()
                        .str("voterRole", voter.role().name())
                        .str("voterHex", HEX.formatHex(voter.hash()))
                        .str("vote", vote.name())
                        .build()));
    return arr.build();
  }

  /**
   * {@code /governance/committee}: the current constitutional-committee state — its members (cold →
   * hot credential + term epoch, with each member's status evaluated as of the current epoch), the
   * quorum threshold, and whether it stands. The field is the honest {@code null} stub when the
   * neutral query service has no committee snapshot.
   */
  public String committeeState() {
    Json.Obj o = Json.obj();
    Optional<CommitteeSnapshot> committee = query.committeeState();
    if (committee.isEmpty()) {
      return ScanStubs.GOVERNANCE.stub(o, "committeeState").build();
    }
    return o.raw("committeeState", committeeJson(committee.orElseThrow())).build();
  }

  /** The committee body: confidence + quorum/threshold + members (statuses as-of {@code epoch}). */
  private static String committeeJson(CommitteeSnapshot committee) {
    OptionalLong epoch = committee.asOfEpoch();
    Json.Obj o = Json.obj().bool("confidence", committee.confidence());
    o = epoch.isPresent() ? o.num("asOfEpoch", epoch.getAsLong()) : o.nul("asOfEpoch");
    o.raw("threshold", ratioWithoutDecimal(committee.threshold()))
        .raw("quorum", ratioWithoutDecimal(committee.threshold()))
        .num("memberCount", committee.members().size());
    o =
        epoch.isPresent()
            ? o.num(
                "activeMemberCount",
                committee.members().stream()
                    .filter(member -> active(member, epoch.getAsLong()))
                    .count())
            : o.nul("activeMemberCount");
    Json.Arr members = Json.arr();
    committee.members().forEach(member -> members.raw(memberJson(member, epoch)));
    return o.raw("members", members.build()).build();
  }

  /**
   * One committee member: cold + hot credential, term epoch, and its status as-of {@code epoch}.
   */
  private static String memberJson(CommitteeMemberSnapshot member, OptionalLong epoch) {
    LedgerStateEventProjection.Credential cold = member.cold();
    Json.Obj o =
        Json.obj()
            .str("coldKeyHex", HEX.formatHex(cold.hash()))
            .bool("coldIsScript", cold.script());
    if (member.hot().isPresent()) {
      LedgerStateEventProjection.Credential hot = member.hot().orElseThrow();
      o.str("hotKeyHex", HEX.formatHex(hot.hash())).bool("hotIsScript", hot.script());
    } else {
      o.nul("hotKeyHex").nul("hotIsScript");
    }
    o.num("termEpoch", member.termEpoch());
    if (epoch.isPresent()) {
      o.bool("expired", expired(member, epoch.getAsLong()))
          .str("status", status(member, epoch.getAsLong()));
    } else {
      // No epoch source: term expiry cannot be evaluated, so report only the authorization state.
      o.nul("expired").str("status", authStatus(member));
    }
    return o.build();
  }

  /** The member's status as-of {@code epoch}: expired ⊳ resigned ⊳ notAuthorized ⊳ active. */
  private static String status(CommitteeMemberSnapshot member, long epoch) {
    if (expired(member, epoch)) {
      return "expired";
    }
    return authStatus(member);
  }

  /** The epoch-independent authorization state: resigned ⊳ notAuthorized ⊳ active. */
  private static String authStatus(CommitteeMemberSnapshot member) {
    if (member.resigned()) {
      return "resigned";
    }
    return member.hot().isEmpty() ? "notAuthorized" : "active";
  }

  private static boolean expired(CommitteeMemberSnapshot member, long epoch) {
    return epoch > member.termEpoch();
  }

  private static boolean active(CommitteeMemberSnapshot member, long epoch) {
    return !member.resigned() && member.hot().isPresent() && !expired(member, epoch);
  }

  /** The committee threshold/quorum as {@code {numerator, denominator}} (no decimal value). */
  private static String ratioWithoutDecimal(Rational r) {
    return Json.obj().num("numerator", r.numerator()).num("denominator", r.denominator()).build();
  }

  // ---- helpers -------------------------------------------------------------------------------

  private String drepJson(LedgerStateEventProjection.Credential drep, Anchor anchor) {
    Json.Obj o =
        Json.obj().str("drepIdHex", HEX.formatHex(drep.hash())).bool("isScript", drep.script());
    return (anchor == null ? o.nul("anchor") : o.raw("anchor", anchorJson(anchor))).build();
  }

  private String actionJson(GovernanceState gov, ActionId id, Proposal p) {
    Json.Obj o =
        Json.obj()
            .str("actionId", actionId(id))
            .str("actionType", p.action().getClass().getSimpleName())
            .num("deposit", p.deposit())
            .str("rewardAccount", HEX.formatHex(p.rewardAccount()));
    appendActionPayload(o, p.action());
    o = p.anchor().isPresent() ? o.raw("anchor", anchorJson(p.anchor().get())) : o.nul("anchor");
    // Raw vote tally (NO/YES/ABSTAIN head counts) — the stake-weighted ratios follow in
    // votingPower.
    int yes = 0;
    int no = 0;
    int abstain = 0;
    for (Vote v : gov.votesFor(id).values()) {
      switch (v) {
        case YES -> yes++;
        case NO -> no++;
        case ABSTAIN -> abstain++;
      }
    }
    o.raw("tally", Json.obj().num("yes", yes).num("no", no).num("abstain", abstain).build());
    Optional<ActionVotingPower> votingPower = query.actionVotingPower(id);
    if (votingPower.isEmpty()) {
      ScanStubs.GOVERNANCE.stub(o, "votingPower");
    } else {
      ActionVotingPower power = votingPower.orElseThrow();
      Json.Obj value =
          Json.obj().raw("drep", ratioJson(power.drep())).raw("spo", ratioJson(power.spo()));
      power
          .committee()
          .ifPresentOrElse(
              committee -> value.raw("committee", ratioJson(committee)),
              () -> value.nul("committee"));
      o.raw("votingPower", value.build());
    }
    return o.build();
  }

  private static void appendActionPayload(Json.Obj out, GovernanceAction action) {
    switch (action) {
      case LedgerGovernanceProjection.ParameterChange parameter ->
          out.str("parameterUpdateCbor", HEX.formatHex(parameter.protocolParameterUpdate()));
      case LedgerGovernanceProjection.HardForkInitiation hardFork ->
          out.num("protocolMajor", hardFork.protocolVersion().major())
              .num("protocolMinor", hardFork.protocolVersion().minor());
      case LedgerGovernanceProjection.TreasuryWithdrawals treasury -> {
        long total =
            treasury.withdrawals().stream()
                .mapToLong(LedgerGovernanceProjection.Withdrawal::coin)
                .reduce(0L, Math::addExact);
        out.num("totalWithdrawal", total).num("withdrawalCount", treasury.withdrawals().size());
      }
      case LedgerGovernanceProjection.NoConfidence ignored -> {}
      case LedgerGovernanceProjection.UpdateCommittee committee ->
          out.num("addedMemberCount", committee.added().size())
              .num("removedMemberCount", committee.removed().size());
      case LedgerGovernanceProjection.NewConstitution constitution ->
          constitution
              .guardrailScriptHash()
              .ifPresent(hash -> out.str("guardrailScriptHash", HEX.formatHex(hash)));
      case LedgerGovernanceProjection.InfoAction ignored -> {}
    }
  }

  /**
   * An accepted ratio as {@code {numerator, denominator, ratio}}: the reduced rational + its
   * decimal value (6 dp). Numerator/denominator are the reduced accept ratio, not raw stake sums.
   */
  private static String ratioJson(Rational r) {
    return Json.obj()
        .num("numerator", r.numerator())
        .num("denominator", r.denominator())
        .str("ratio", decimal(r))
        .build();
  }

  private static String decimal(Rational r) {
    return new BigDecimal(r.numerator())
        .divide(new BigDecimal(r.denominator()), 6, RoundingMode.HALF_UP)
        .toPlainString();
  }

  private String votesByVoter(LedgerStateEventProjection.Credential drep) {
    Json.Arr arr = Json.arr();
    ledger
        .governance()
        .votes()
        .forEach(
            (id, byVoter) ->
                byVoter.forEach(
                    (voter, vote) -> {
                      if (matchesDrep(voter, drep)) {
                        arr.raw(
                            Json.obj()
                                .str("actionId", actionId(id))
                                .str("vote", vote.name())
                                .build());
                      }
                    }));
    return arr.build();
  }

  /**
   * Whether {@code voter} is the DRep {@code drep} — matching the credential <b>type</b> (key vs
   * script), not just the 28-byte hash. A key-hash DRep ({@code DREP_KEY}) and a script-hash DRep
   * ({@code DREP_SCRIPT}) can share the same hash yet be distinct voters, so a hash-only match
   * would leak a key DRep's votes onto a script DRep's page (and vice versa). Non-DRep voters (CC /
   * pool) never match.
   */
  static boolean matchesDrep(Voter voter, LedgerStateEventProjection.Credential drep) {
    Role want = drep.script() ? Role.DREP_SCRIPT : Role.DREP_KEY;
    return voter.role() == want && Arrays.equals(voter.hash(), drep.hash());
  }

  private static String actionId(ActionId id) {
    return HEX.formatHex(id.txId()) + "#" + id.index();
  }

  private static String anchorJson(Anchor anchor) {
    return Json.obj().str("url", anchor.url()).str("hash", HEX.formatHex(anchor.hash())).build();
  }
}
