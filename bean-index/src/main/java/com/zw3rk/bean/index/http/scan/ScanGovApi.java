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

import com.zw3rk.bean.index.CommitteeStateTracker;
import com.zw3rk.bean.index.GovernanceStateTracker;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;

/**
 * Reshapes on-chain governance into cardanoscan.io's shapes ({@code /drep/:x}, {@code
 * /govAction/:x}, {@code /votes/*}, DRep list). The tabled proposals, votes (raw NO/YES/ABSTAIN
 * tally), and the DRep registry + anchors are on-chain-derivable from {@link LedgerProjection}'s
 * {@link GovState}.
 *
 * <p>A DRep's stake-weighted <b>voting power</b> ({@code /drep/:x}) is served when a {@link
 * GovernanceStateTracker} (the vote-delegation graph) <em>and</em> a per-credential stake source
 * are wired: it is the sum of the active stake of every credential vote-delegated to the DRep.
 * Without either (e.g. an index whose accounting stake snapshot is not seeded), it falls back to
 * the honest null stub (see {@link ScanStubs}). The per-<em>action</em> stake weighting (SPO +
 * committee) stays stubbed — it needs ratification state that is out of the accounting scope.
 *
 * <p>The current <b>constitutional-committee state</b> ({@code /governance/committee}) — the
 * members (cold → hot credential + term epoch), the quorum threshold, and whether the committee
 * stands — is served from a {@link CommitteeStateTracker} (the seeded committee folded with the
 * followed blocks' {@code auth_committee_hot} / {@code resign_committee_cold} certs) when one is
 * wired, evaluating each member's active/expired status against the current epoch; without the
 * tracker it falls back to the honest null stub. Enactment of a proposed {@code update_committee} /
 * {@code no_confidence} is gated on the ratify wiring (tasks&nbsp;#68/#71) — see {@link
 * CommitteeStateTracker}.
 */
public final class ScanGovApi {

  private static final HexFormat HEX = HexFormat.of();

  private final LedgerProjection ledger;
  private final GovernanceStateTracker gov; // nullable — vote-delegation graph for voting power
  private final ToLongFunction<Credential> stakeOf; // nullable — per-credential active stake
  private final CommitteeStateTracker committee; // nullable — constitutional-committee fold
  private final LongSupplier currentEpoch; // nullable — the epoch member statuses are evaluated at

  public ScanGovApi(LedgerProjection ledger) {
    this(ledger, null, null);
  }

  /**
   * With the vote-delegation graph ({@code gov}) and a per-credential active-stake source ({@code
   * stakeOf}) so a DRep's {@code votingPower} is served as the stake-weighted sum over its
   * vote-delegators. Both are nullable; when either is absent, {@code votingPower} stays
   * null-stubbed. No committee tracker (committee state then stays null-stubbed).
   */
  public ScanGovApi(
      LedgerProjection ledger, GovernanceStateTracker gov, ToLongFunction<Credential> stakeOf) {
    this(ledger, gov, stakeOf, null, null);
  }

  /**
   * Fullest form: also with the constitutional-committee fold ({@code committee}) and the
   * current-epoch source ({@code currentEpoch}) that {@link #committeeState()} evaluates member
   * term expiry against. Both nullable; when {@code committee} is absent the committee state stays
   * null-stubbed, and when {@code currentEpoch} is absent members are served without an
   * epoch-relative active/expired status.
   */
  public ScanGovApi(
      LedgerProjection ledger,
      GovernanceStateTracker gov,
      ToLongFunction<Credential> stakeOf,
      CommitteeStateTracker committee,
      LongSupplier currentEpoch) {
    this.ledger = ledger;
    this.gov = gov;
    this.stakeOf = stakeOf;
    this.committee = committee;
    this.currentEpoch = currentEpoch;
  }

  /** {@code /governance/dRep/list}: every registered DRep credential + its anchor. */
  public String dreps() {
    Map<Credential, Cert.Anchor> anchors = ledger.drepAnchors();
    Json.Arr arr = Json.arr();
    for (Credential drep : ledger.dreps()) {
      arr.raw(drepJson(drep, anchors.get(drep)));
    }
    return arr.build();
  }

  /**
   * {@code /drep/:x} + {@code /api/v1/governance/dRep}: a DRep's registration, anchor, and votes.
   */
  public Optional<String> drep(Credential drep) {
    if (!ledger.isRegisteredDRep(drep)) {
      return Optional.empty();
    }
    Json.Obj o =
        Json.obj()
            .str("drepIdHex", HEX.formatHex(drep.hash()))
            .bool("isScript", drep.isScript())
            .bool("registered", true);
    Cert.Anchor anchor = ledger.drepAnchors().get(drep);
    o = anchor == null ? o.nul("anchor") : o.raw("anchor", anchorJson(anchor));
    o.raw("votes", votesByVoter(drep));
    // Stake-weighted voting power = Σ active stake of the credentials that vote-delegate to this
    // DRep — served when the vote-delegation graph + a stake source are wired, else honestly null.
    if (gov != null && stakeOf != null) {
      o.num("votingPower", gov.votingPowerOfCredential(drep, stakeOf));
    } else {
      ScanStubs.nul(o, "votingPower");
    }
    return Optional.of(o.build());
  }

  /** {@code /governance/action/list}: every tabled governance action + its raw vote tally. */
  public String proposals() {
    GovState gov = ledger.governance();
    Json.Arr arr = Json.arr();
    gov.tabledProposals().forEach((id, p) -> arr.raw(actionJson(gov, id, p)));
    return arr.build();
  }

  /**
   * {@code /govAction/:x} + {@code /api/v1/governance/action}: one action's detail + vote tally.
   */
  public Optional<String> action(GovActionId id) {
    GovState gov = ledger.governance();
    return gov.proposal(id).map(p -> actionJson(gov, id, p));
  }

  /** {@code /votes/byAction}: the per-voter votes cast on an action. */
  public String votesByAction(GovActionId id) {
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
   * quorum threshold, and whether it stands. Served from the {@link CommitteeStateTracker} when
   * wired; the {@code committeeState} field is the honest {@code null} stub otherwise (see {@link
   * ScanStubs}).
   */
  public String committeeState() {
    Json.Obj o = Json.obj();
    if (committee == null) {
      return ScanStubs.nul(o, "committeeState").build();
    }
    OptionalLong epoch =
        currentEpoch == null ? OptionalLong.empty() : OptionalLong.of(currentEpoch.getAsLong());
    return o.raw("committeeState", committeeJson(committee, epoch)).build();
  }

  /** The committee body: confidence + quorum/threshold + members (statuses as-of {@code epoch}). */
  private static String committeeJson(CommitteeStateTracker c, OptionalLong epoch) {
    Json.Obj o = Json.obj().bool("confidence", c.hasCommittee());
    o = epoch.isPresent() ? o.num("asOfEpoch", epoch.getAsLong()) : o.nul("asOfEpoch");
    o.raw("threshold", ratioJson(c.threshold()))
        .raw("quorum", ratioJson(c.threshold()))
        .num("memberCount", c.memberCount());
    o =
        epoch.isPresent()
            ? o.num("activeMemberCount", c.activeCountAt(epoch.getAsLong()))
            : o.nul("activeMemberCount");
    Json.Arr members = Json.arr();
    c.members().forEach((cold, m) -> members.raw(memberJson(cold, m, epoch)));
    return o.raw("members", members.build()).build();
  }

  /**
   * One committee member: cold + hot credential, term epoch, and its status as-of {@code epoch}.
   */
  private static String memberJson(
      Credential cold, CommitteeStateTracker.Member m, OptionalLong epoch) {
    Json.Obj o =
        Json.obj()
            .str("coldKeyHex", HEX.formatHex(cold.hash()))
            .bool("coldIsScript", cold.isScript());
    if (m.hotCredential().isPresent()) {
      Credential hot = m.hotCredential().get();
      o.str("hotKeyHex", HEX.formatHex(hot.hash())).bool("hotIsScript", hot.isScript());
    } else {
      o.nul("hotKeyHex").nul("hotIsScript");
    }
    o.num("termEpoch", m.termEpoch());
    if (epoch.isPresent()) {
      o.bool("expired", m.expiredAt(epoch.getAsLong())).str("status", status(m, epoch.getAsLong()));
    } else {
      // No epoch source: term expiry cannot be evaluated, so report only the authorization state.
      o.nul("expired").str("status", authStatus(m));
    }
    return o.build();
  }

  /** The member's status as-of {@code epoch}: expired ⊳ resigned ⊳ notAuthorized ⊳ active. */
  private static String status(CommitteeStateTracker.Member m, long epoch) {
    if (m.expiredAt(epoch)) {
      return "expired";
    }
    return authStatus(m);
  }

  /** The epoch-independent authorization state: resigned ⊳ notAuthorized ⊳ active. */
  private static String authStatus(CommitteeStateTracker.Member m) {
    if (m.resigned()) {
      return "resigned";
    }
    return m.hotCredential().isEmpty() ? "notAuthorized" : "active";
  }

  private static String ratioJson(Ratio r) {
    return Json.obj().num("numerator", r.numerator()).num("denominator", r.denominator()).build();
  }

  // ---- helpers -------------------------------------------------------------------------------

  private String drepJson(Credential drep, Cert.Anchor anchor) {
    Json.Obj o =
        Json.obj().str("drepIdHex", HEX.formatHex(drep.hash())).bool("isScript", drep.isScript());
    return (anchor == null ? o.nul("anchor") : o.raw("anchor", anchorJson(anchor))).build();
  }

  private String actionJson(GovState gov, GovActionId id, ProposalProcedure p) {
    Json.Obj o =
        Json.obj()
            .str("actionId", actionId(id))
            .str("actionType", p.action().getClass().getSimpleName())
            .num("deposit", p.deposit())
            .str("rewardAccount", HEX.formatHex(p.rewardAccount()));
    o = p.anchor().isPresent() ? o.raw("anchor", anchorJson(p.anchor().get())) : o.nul("anchor");
    // Raw vote tally (NO/YES/ABSTAIN counts) — stake-weighted power is stubbed.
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
    ScanStubs.nul(o, "votingPower");
    return o.build();
  }

  private String votesByVoter(Credential drep) {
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
  static boolean matchesDrep(Voter voter, Credential drep) {
    Role want = drep.isScript() ? Role.DREP_SCRIPT : Role.DREP_KEY;
    return voter.role() == want && Arrays.equals(voter.hash(), drep.hash());
  }

  private static String actionId(GovActionId id) {
    return HEX.formatHex(id.txId()) + "#" + id.index();
  }

  private static String anchorJson(Cert.Anchor anchor) {
    return Json.obj().str("url", anchor.url()).str("hash", HEX.formatHex(anchor.hash())).build();
  }
}
