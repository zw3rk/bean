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
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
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
 * committee) and the current committee membership/threshold state stay stubbed — they need
 * ratification state that is out of the accounting scope.
 */
public final class ScanGovApi {

  private static final HexFormat HEX = HexFormat.of();

  private final LedgerProjection ledger;
  private final GovernanceStateTracker gov; // nullable — vote-delegation graph for voting power
  private final ToLongFunction<Credential> stakeOf; // nullable — per-credential active stake

  public ScanGovApi(LedgerProjection ledger) {
    this(ledger, null, null);
  }

  /**
   * With the vote-delegation graph ({@code gov}) and a per-credential active-stake source ({@code
   * stakeOf}) so a DRep's {@code votingPower} is served as the stake-weighted sum over its
   * vote-delegators. Both are nullable; when either is absent, {@code votingPower} stays
   * null-stubbed.
   */
  public ScanGovApi(
      LedgerProjection ledger, GovernanceStateTracker gov, ToLongFunction<Credential> stakeOf) {
    this.ledger = ledger;
    this.gov = gov;
    this.stakeOf = stakeOf;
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
