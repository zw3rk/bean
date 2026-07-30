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

import com.zw3rk.bean.index.BeanRatifyInputs;
import com.zw3rk.bean.index.CommitteeStateTracker;
import com.zw3rk.bean.index.GovernanceStateTracker;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovVotes;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteTally;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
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
 * the honest null stub (see {@link ScanStubs}).
 *
 * <p>A gov action's per-<em>action</em> stake-weighted RATIFY tally ({@code /govAction/:x}'s {@code
 * votingPower}) is served when the vote-delegation graph <em>and</em> the {@link
 * LedgerAccountingProjection} are both wired: {@link #appendVotingPower} assembles the ratify
 * {@link Inputs} from bean-index's folded state ({@link BeanRatifyInputs#assemble} — the DRep stake
 * distribution weighted by the ledger set-snapshot + the per-pool set stake), projects this
 * action's votes per body ({@link GovVotes#project}), and emits the <b>DRep</b> + <b>SPO</b>
 * accepted ratios ({@link VoteTally#dRepAcceptedRatio}/{@link VoteTally#spoAcceptedRatio})
 * alongside the raw NO/YES/ABSTAIN counts. The <b>committee</b> accepted ratio is served too when
 * the {@link CommitteeStateTracker} + current-epoch source are wired (task&nbsp;#77): the folded
 * committee is bridged as-of the current epoch ({@link BeanRatifyInputs#committeeStateFrom}) and
 * the head-count {@link VoteTally#committeeAcceptedRatio} is computed over the counting members'
 * hot-credential votes; without the committee fold (e.g. a from-genesis index that seeds none) the
 * committee ratio stays {@code null}. Falls back to the honest null stub when either the graph or
 * the accounting projection is absent.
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
  private final LedgerAccountingProjection accounting; // nullable — set-snapshot stake + pool distr

  public ScanGovApi(LedgerProjection ledger) {
    this(ledger, null, null);
  }

  /**
   * With the vote-delegation graph ({@code gov}) and a per-credential active-stake source ({@code
   * stakeOf}) so a DRep's {@code votingPower} is served as the stake-weighted sum over its
   * vote-delegators. Both are nullable; when either is absent, {@code votingPower} stays
   * null-stubbed. No committee tracker (committee state then stays null-stubbed) and no accounting
   * projection (the per-action RATIFY tally then stays null-stubbed).
   */
  public ScanGovApi(
      LedgerProjection ledger, GovernanceStateTracker gov, ToLongFunction<Credential> stakeOf) {
    this(ledger, gov, stakeOf, null, null, null);
  }

  /**
   * Additionally with the {@link LedgerAccountingProjection} ({@code accounting}) — the ledger
   * set-snapshot stake + per-pool set distribution — so a gov action's per-action stake-weighted
   * RATIFY tally (DRep + SPO accepted ratios) is served on {@code /govAction/:x}'s {@code
   * votingPower}. Nullable; absent (together with {@code gov}), the action tally stays
   * null-stubbed. {@code stakeOf} remains the DRep {@code /drep/:x} voting-power source (in
   * production the same {@code accounting.ledger()::setSnapshotStakeOf}). No committee tracker
   * (committee state then stays null-stubbed).
   */
  public ScanGovApi(
      LedgerProjection ledger,
      GovernanceStateTracker gov,
      ToLongFunction<Credential> stakeOf,
      LedgerAccountingProjection accounting) {
    this(ledger, gov, stakeOf, null, null, accounting);
  }

  /**
   * Additionally with the constitutional-committee fold ({@code committee}) and the current-epoch
   * source ({@code currentEpoch}) that {@link #committeeState()} evaluates member term expiry
   * against. Both nullable; when {@code committee} is absent the committee state stays
   * null-stubbed, and when {@code currentEpoch} is absent members are served without an
   * epoch-relative active/expired status. No accounting projection (the per-action RATIFY tally
   * then stays null-stubbed).
   */
  public ScanGovApi(
      LedgerProjection ledger,
      GovernanceStateTracker gov,
      ToLongFunction<Credential> stakeOf,
      CommitteeStateTracker committee,
      LongSupplier currentEpoch) {
    this(ledger, gov, stakeOf, committee, currentEpoch, null);
  }

  /**
   * Fullest form: with the constitutional-committee fold ({@code committee}) + current-epoch source
   * ({@code currentEpoch}) that {@link #committeeState()} evaluates member term expiry against, and
   * the {@link LedgerAccountingProjection} ({@code accounting}) that backs the per-action RATIFY
   * tally on {@code /govAction/:x}'s {@code votingPower}. All nullable; each absent input degrades
   * only its own surface to the honest null stub.
   */
  public ScanGovApi(
      LedgerProjection ledger,
      GovernanceStateTracker gov,
      ToLongFunction<Credential> stakeOf,
      CommitteeStateTracker committee,
      LongSupplier currentEpoch,
      LedgerAccountingProjection accounting) {
    this.ledger = ledger;
    this.gov = gov;
    this.stakeOf = stakeOf;
    this.committee = committee;
    this.currentEpoch = currentEpoch;
    this.accounting = accounting;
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
    if (gov != null && stakeOf != null) {
      o.num("votingPower", gov.votingPowerOfCredential(rawCredential(drep), stakeOf));
    } else {
      ScanStubs.GOVERNANCE.stub(o, "votingPower");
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
      return ScanStubs.GOVERNANCE.stub(o, "committeeState").build();
    }
    OptionalLong epoch =
        currentEpoch == null ? OptionalLong.empty() : OptionalLong.of(currentEpoch.getAsLong());
    return o.raw("committeeState", committeeJson(committee, epoch)).build();
  }

  /** The committee body: confidence + quorum/threshold + members (statuses as-of {@code epoch}). */
  private static String committeeJson(CommitteeStateTracker c, OptionalLong epoch) {
    Json.Obj o = Json.obj().bool("confidence", c.hasCommittee());
    o = epoch.isPresent() ? o.num("asOfEpoch", epoch.getAsLong()) : o.nul("asOfEpoch");
    o.raw("threshold", committeeRatioJson(c.threshold()))
        .raw("quorum", committeeRatioJson(c.threshold()))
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

  /** The committee threshold/quorum as {@code {numerator, denominator}} (no decimal value). */
  private static String committeeRatioJson(Ratio r) {
    return Json.obj().num("numerator", r.numerator()).num("denominator", r.denominator()).build();
  }

  // ---- helpers -------------------------------------------------------------------------------

  private String drepJson(LedgerStateEventProjection.Credential drep, Anchor anchor) {
    Json.Obj o =
        Json.obj().str("drepIdHex", HEX.formatHex(drep.hash())).bool("isScript", drep.script());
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
    appendVotingPower(o, gov, id, p.action());
    return o.build();
  }

  /**
   * Emit this action's per-body stake-weighted RATIFY tally as {@code votingPower}: the DRep + SPO
   * accepted ratios (each body's active stake backing the action, exactly {@link
   * VoteTally#dRepAcceptedRatio}/{@link VoteTally#spoAcceptedRatio}), served when the
   * vote-delegation graph ({@link #gov}) <em>and</em> the accounting projection ({@link
   * #accounting}) are both wired. Assembles the ratify {@link Inputs} from bean-index's folded
   * state via {@link BeanRatifyInputs#assemble} (the DRep registry is the ledger's registered-DRep
   * set; DRep expiry / per-action expiry are best-effort — they gate RATIFY's expiry, not the
   * accepted ratios; the committee is the folded {@link CommitteeStateTracker} bridged as-of the
   * current epoch when both are wired, else the empty placeholder), projects this action's votes
   * per body ({@link GovVotes#project}), and computes the three ratios. The committee accepted
   * ratio is the head-count {@link VoteTally#committeeAcceptedRatio} over the counting members'
   * hot-credential votes (task&nbsp;#77); it stays {@code null} only when no committee fold is
   * wired (e.g. a from-genesis index that seeds none — its members-less committee would be a
   * meaningless 0/0). Falls back to the honest null stub for the whole {@code votingPower} when
   * either the graph or the accounting projection is absent (e.g. an index whose accounting stake
   * snapshot is not seeded).
   */
  private void appendVotingPower(Json.Obj o, GovState govState, GovActionId id, GovAction action) {
    if (gov == null || accounting == null) {
      ScanStubs.GOVERNANCE.stub(o, "votingPower");
      return;
    }
    // The constitutional-committee state as-of the current epoch, when both the committee fold and
    // the epoch source are wired; else null → the empty #69 placeholder (committee ratio null).
    CommitteeState cs =
        (committee != null && currentEpoch != null)
            ? BeanRatifyInputs.committeeStateFrom(committee, currentEpoch.getAsLong())
            : null;
    Inputs inputs =
        BeanRatifyInputs.assemble(
            gov,
            accounting,
            rawDReps(), // the DRep registry (registered credentials the tracker does not fold)
            cred -> false, // best-effort: no DRep-expiry info (does not affect the accepted ratios)
            cs, // the folded committee as-of the current epoch (null ⇒ empty placeholder)
            actionId -> Long.MAX_VALUE); // best-effort expiry (unused by the accepted-ratio tally)
    GovVotes votes = GovVotes.project(govState.votesFor(id));
    boolean noConfidence = action instanceof GovAction.NoConfidence;
    boolean hardFork = action instanceof GovAction.HardForkInitiation;
    Ratio dRep =
        VoteTally.dRepAcceptedRatio(
            inputs.dRepDistribution(), votes.dRepVotes(), noConfidence, inputs.dRepExpired());
    Ratio spo =
        VoteTally.spoAcceptedRatio(
            poolVotes(inputs.spoStakes(), votes.poolVotes()),
            inputs.totalActiveStake(),
            hardFork,
            noConfidence,
            bootstrapPhase());
    Json.Obj votingPower = Json.obj().raw("drep", ratioJson(dRep)).raw("spo", ratioJson(spo));
    if (cs != null) {
      // Committee accepted ratio: head-count of the counting members' hot-credential votes on the
      // action (upstream committeeAcceptedRatio), reusing the exact ledger-side vote join.
      Ratio committeeRatio =
          VoteTally.committeeAcceptedRatio(
              GovernanceEnactment.committeeVotes(cs, votes.committeeVotes()));
      votingPower.raw("committee", ratioJson(committeeRatio));
    } else {
      votingPower.nul("committee"); // no committee fold wired ⇒ honestly null (an empty 0/0)
    }
    o.raw("votingPower", votingPower.build());
  }

  /** Join each pool's set-stake with its (nullable) vote on the action — the SPO tally entries. */
  private static List<VoteTally.PoolVote> poolVotes(
      List<SpoStake> pools, Map<Credential, Vote> poolVotes) {
    List<VoteTally.PoolVote> out = new ArrayList<>(pools.size());
    for (SpoStake pool : pools) {
      out.add(
          new VoteTally.PoolVote(pool.stake(), poolVotes.get(pool.poolId()), pool.defaultVote()));
    }
    return out;
  }

  /**
   * Whether the protocol is in the Conway bootstrap phase (major 9) — during which a non-voting SPO
   * abstains rather than defaulting to No (upstream {@code spoAcceptedRatio}). Derived from the
   * snapshot-decoded raw pparams the accounting projection retains; defaults to {@code false} (past
   * bootstrap, the live-network reality) when no pparams is retained (e.g. a from-genesis index
   * that never installed one) or it fails to decode.
   */
  private boolean bootstrapPhase() {
    return accounting
        .rawProtocolParams()
        .map(
            pp -> {
              try {
                return Enact.protocolVersionOf(pp).major() == 9;
              } catch (RuntimeException e) {
                return false;
              }
            })
        .orElse(false);
  }

  /**
   * An accepted ratio as {@code {numerator, denominator, ratio}}: the reduced rational + its
   * decimal value (6 dp). {@link VoteTally} returns a reduced {@link Ratio} (e.g. 350/500 → 7/10),
   * so numerator/denominator are the reduced accept ratio, not the raw stake sums.
   */
  private static String ratioJson(Ratio r) {
    return Json.obj()
        .num("numerator", r.numerator())
        .num("denominator", r.denominator())
        .str("ratio", decimal(r))
        .build();
  }

  private static String decimal(Ratio r) {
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

  private static Credential rawCredential(LedgerStateEventProjection.Credential credential) {
    return new Credential(credential.script(), credential.hash());
  }

  private Set<Credential> rawDReps() {
    return ledger.dreps().stream()
        .map(ScanGovApi::rawCredential)
        .collect(java.util.stream.Collectors.toUnmodifiableSet());
  }

  private static String actionId(GovActionId id) {
    return HEX.formatHex(id.txId()) + "#" + id.index();
  }

  private static String anchorJson(Cert.Anchor anchor) {
    return Json.obj().str("url", anchor.url()).str("hash", HEX.formatHex(anchor.hash())).build();
  }

  private static String anchorJson(Anchor anchor) {
    return Json.obj().str("url", anchor.url()).str("hash", HEX.formatHex(anchor.hash())).build();
  }
}
