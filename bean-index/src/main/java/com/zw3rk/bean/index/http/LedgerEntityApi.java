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
package com.zw3rk.bean.index.http;

import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.LedgerProjection.GovernanceState;
import com.zw3rk.bean.index.LedgerProjection.PoolParams;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.GovernanceAction;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Proposal;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Role;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Vote;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Voter;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The Tier-2, ledger-accounting read model (ADR-0011) — the Koios-style pool-registry and
 * governance entities derived from {@link LedgerProjection}. Separate from {@link EntityApi}
 * (Tier-1: UTxO / asset / tx) because the data source is the ledger projection, not the index, and
 * the concern is distinct (stake pools, DReps, governance proposals/votes).
 *
 * <p><b>What it can and cannot serve.</b> The projection holds the <em>current</em> on-chain
 * registry state folded from certificates: pool params
 * (pledge/cost/margin/owners/relays/metadata/retirement), the registered DRep set + anchors, and
 * the tabled governance proposals + raw votes. It does <em>not</em> hold ledger epoch/reward state
 * — live stake-weighted voting power, per-epoch stake snapshots, reward amounts, committee
 * membership — so those fields are omitted (or surfaced as a {@code null} with a {@code *_note});
 * see {@code lode/plan/koios-parity-roadmap.md} Phase 4.
 *
 * <p>Pool ids are emitted as both hex and CIP-5 bech32 ({@code pool1…}); a pool id is the 28-byte
 * Blake2b-224 operator key hash, and the projection keys {@link LedgerProjection#poolParams()} by
 * its hex string.
 */
public final class LedgerEntityApi {

  private static final HexFormat HEX = HexFormat.of();

  /** Koios labels live-stake fields it cannot derive here; we omit the value and say why once. */
  private static final String NEEDS_LEDGER_STATE =
      "live stake/rewards require ledger epoch state (not indexed)";

  private final LedgerProjection ledger;

  public LedgerEntityApi(LedgerProjection ledger) {
    this.ledger = Objects.requireNonNull(ledger, "ledger");
  }

  // ============================== pools (Koios pool_*) ===========================================

  /** Pool list (Koios {@code pool_list}): every registered/retired pool with its core params. */
  public String pools() {
    Json.Arr arr = Json.arr();
    ledger.poolParams().forEach((idHex, p) -> arr.raw(poolRow(idHex, p)));
    return arr.build();
  }

  /**
   * Pool entity (Koios {@code pool_info} + {@code pool_relays} + {@code pool_metadata} + {@code
   * pool_retirements} for one pool): full current registry state. Empty when the pool id is not
   * (and never was) registered in the folded history.
   *
   * @param poolId the 28-byte operator key hash
   */
  public Optional<String> pool(byte[] poolId) {
    String idHex = HEX.formatHex(poolId);
    PoolParams p = ledger.poolParams().get(idHex);
    if (p == null) {
      return Optional.empty();
    }
    Json.Obj o = poolObj(idHex, p);
    ledger.poolVrf(poolId).ifPresent(vrf -> o.str("vrf_key_hash", HEX.formatHex(vrf)));
    ledger
        .poolMetadata(poolId)
        .ifPresentOrElse(ref -> o.raw("metadata", metadataObj(ref)), () -> o.nul("metadata"));
    return Optional.of(o.build());
  }

  /**
   * Pool delegators (Koios {@code pool_delegators}): the stake credentials currently delegating to
   * the pool (reverse index over {@link LedgerProjection#delegations()}). The live stake amount is
   * <em>not</em> available (needs ledger state); each row carries the credential only.
   *
   * @param poolId the 28-byte operator key hash
   */
  public Optional<String> poolDelegators(byte[] poolId) {
    String idHex = HEX.formatHex(poolId);
    if (!ledger.poolParams().containsKey(idHex)) {
      return Optional.empty();
    }
    Json.Arr arr = Json.arr();
    int count = 0;
    for (Map.Entry<Credential, byte[]> e : ledger.delegations().entrySet()) {
      if (HEX.formatHex(e.getValue()).equals(idHex)) {
        arr.raw(
            Json.obj()
                .str("stake_credential", credentialHex(e.getKey()))
                .bool("is_script", e.getKey().script())
                .nul("live_stake")
                .build());
        count++;
      }
    }
    return Optional.of(
        Json.obj()
            .str("pool_id", idHex)
            .str("pool_id_bech32", Bech32.encode("pool", poolId))
            .num("delegator_count", count)
            .str("live_stake_note", NEEDS_LEDGER_STATE)
            .raw("delegators", arr.build())
            .build());
  }

  /**
   * Pool updates (Koios {@code pool_updates}, current-state slice): the projection keeps the latest
   * folded registration only, so this returns a single-element array with the current params. Per-
   * epoch update history needs ledger state (Phase 4). Empty when the pool id is unknown.
   */
  public Optional<String> poolUpdates(byte[] poolId) {
    String idHex = HEX.formatHex(poolId);
    PoolParams p = ledger.poolParams().get(idHex);
    if (p == null) {
      return Optional.empty();
    }
    Json.Obj cur = poolObj(idHex, p);
    ledger.poolVrf(poolId).ifPresent(vrf -> cur.str("vrf_key_hash", HEX.formatHex(vrf)));
    ledger.poolMetadata(poolId).ifPresent(ref -> cur.raw("metadata", metadataObj(ref)));
    return Optional.of(
        Json.obj()
            .str("pool_id", idHex)
            .str("pool_id_bech32", Bech32.encode("pool", poolId))
            .str(
                "history_note",
                "current folded params only; per-epoch update history needs ledger state")
            .raw("updates", Json.arr().raw(cur.build()).build())
            .build());
  }

  /** Pool retirements (Koios {@code pool_retirements}): pools with a scheduled retirement epoch. */
  public String poolRetirements() {
    Json.Arr arr = Json.arr();
    ledger
        .poolParams()
        .forEach(
            (idHex, p) ->
                p.retiredEpoch()
                    .ifPresent(
                        epoch ->
                            arr.raw(
                                Json.obj()
                                    .str("pool_id", idHex)
                                    .str(
                                        "pool_id_bech32",
                                        Bech32.encode("pool", HEX.parseHex(idHex)))
                                    .num("retiring_epoch", epoch)
                                    .build())));
    return arr.build();
  }

  // ============================== governance (Koios gov / drep / vote) ===========================

  /**
   * Proposal list (Koios {@code proposal_list} + {@code proposal_votes} + {@code
   * proposal_voting_summary}): every tabled governance proposal with its action payload, return
   * address, metadata anchor, and the votes cast on it (per-voter + a yes/no/abstain tally). The
   * tally is a raw <em>vote count</em>, not stake-weighted power (which needs ledger state).
   */
  public String govProposals() {
    GovernanceState gov = ledger.governance();
    Map<ActionId, Map<Voter, Vote>> allVotes = gov.votes();
    Json.Arr arr = Json.arr();
    gov.tabledProposals()
        .forEach(
            (id, proc) -> {
              Map<Voter, Vote> votes = allVotes.getOrDefault(id, Map.of());
              arr.raw(proposalJson(id, proc, votes));
            });
    return arr.build();
  }

  /** Vote list (Koios {@code vote_list}): every on-chain vote, keyed to its proposal. */
  public String govVotes() {
    Json.Arr arr = Json.arr();
    ledger
        .governance()
        .votes()
        .forEach(
            (id, perVoter) ->
                perVoter.forEach((voter, vote) -> arr.raw(voteJson(id, voter, vote))));
    return arr.build();
  }

  /**
   * DRep list (Koios {@code drep_list}): every registered DRep credential + its metadata anchor.
   */
  public String dreps() {
    Map<Credential, Anchor> anchors = ledger.drepAnchors();
    Json.Arr arr = Json.arr();
    for (Credential drep : ledger.dreps()) {
      arr.raw(drepObj(drep, anchors.get(drep)).build());
    }
    return arr.build();
  }

  /**
   * DRep entity (Koios {@code drep_info} + {@code drep_metadata} + {@code drep_updates}, current
   * slice): registration + metadata anchor for one DRep credential. Empty when not registered. The
   * {@code hash} matches either a key- or script-credential DRep. Live voting power needs ledger
   * state and is omitted.
   */
  public Optional<String> drep(byte[] hash) {
    Credential found = matchingDrep(hash);
    if (found == null) {
      return Optional.empty();
    }
    return Optional.of(drepObj(found, ledger.drepAnchors().get(found)).build());
  }

  /** Votes cast by one DRep (Koios {@code drep_votes}). Empty when the DRep is not registered. */
  public Optional<String> drepVotes(byte[] hash) {
    Credential drep = matchingDrep(hash);
    if (drep == null) {
      return Optional.empty();
    }
    return Optional.of(votesByVoter(v -> matchesDrep(v, drep)));
  }

  /**
   * Committee votes (Koios {@code committee_votes}): all CC-hot votes (member mapping not tracked).
   */
  public String committeeVotes() {
    return votesByVoter(v -> v.role() == Role.CC_HOT_KEY || v.role() == Role.CC_HOT_SCRIPT);
  }

  /** Votes cast by one stake pool (Koios {@code pool_votes}). Empty when the pool is unknown. */
  public Optional<String> poolVotes(byte[] poolId) {
    if (!ledger.poolParams().containsKey(HEX.formatHex(poolId))) {
      return Optional.empty();
    }
    return Optional.of(
        votesByVoter(v -> v.role() == Role.POOL_KEY && matchesHash(v.hash(), poolId)));
  }

  // ---- governance helpers ----

  private static String proposalJson(ActionId id, Proposal proc, Map<Voter, Vote> votes) {
    int yes = 0;
    int no = 0;
    int abstain = 0;
    Json.Arr voteArr = Json.arr();
    for (Map.Entry<Voter, Vote> e : votes.entrySet()) {
      voteArr.raw(voterVoteJson(e.getKey(), e.getValue()));
      switch (e.getValue()) {
        case YES -> yes++;
        case NO -> no++;
        case ABSTAIN -> abstain++;
      }
    }
    Json.Obj summary = Json.obj().num("yes", yes).num("no", no).num("abstain", abstain);
    Json.Obj o =
        Json.obj()
            .str("proposal_id", proposalId(id))
            .str("tx_hash", HEX.formatHex(id.txId()))
            .num("index", id.index())
            .num("deposit", proc.deposit())
            .str("return_account", rewardAddr(proc.rewardAccount()))
            .raw("proposal_action", actionJson(proc.action()).build());
    proc.anchor().ifPresentOrElse(a -> o.raw("anchor", anchorJson(a)), () -> o.nul("anchor"));
    return o.raw("voting_summary", summary.build()).raw("votes", voteArr.build()).build();
  }

  private static String voteJson(ActionId id, Voter voter, Vote vote) {
    return Json.obj()
        .str("proposal_id", proposalId(id))
        .str("voter_role", voter.role().name().toLowerCase())
        .str("voter_hash", HEX.formatHex(voter.hash()))
        .str("vote", vote.name().toLowerCase())
        .build();
  }

  private static String voterVoteJson(Voter voter, Vote vote) {
    return Json.obj()
        .str("voter_role", voter.role().name().toLowerCase())
        .str("voter_hash", HEX.formatHex(voter.hash()))
        .str("vote", vote.name().toLowerCase())
        .build();
  }

  private static Json.Obj actionJson(GovernanceAction a) {
    Json.Obj o = Json.obj();
    switch (a) {
      case LedgerGovernanceProjection.ParameterChange pc ->
          o.str("type", "parameter_change")
              .str("param_update_cbor", HEX.formatHex(pc.protocolParameterUpdate()));
      case LedgerGovernanceProjection.HardForkInitiation hf ->
          o.str("type", "hard_fork_initiation")
              .num("major", hf.protocolVersion().major())
              .num("minor", hf.protocolVersion().minor());
      case LedgerGovernanceProjection.TreasuryWithdrawals tw ->
          o.str("type", "treasury_withdrawals")
              .num(
                  "total_withdrawal",
                  tw.withdrawals().stream()
                      .mapToLong(LedgerGovernanceProjection.Withdrawal::coin)
                      .reduce(0L, Math::addExact))
              .num("withdrawal_count", tw.withdrawals().size());
      case LedgerGovernanceProjection.NoConfidence ignored -> o.str("type", "no_confidence");
      case LedgerGovernanceProjection.UpdateCommittee uc ->
          o.str("type", "update_committee")
              .num("added", uc.added().size())
              .num("removed", uc.removed().size());
      case LedgerGovernanceProjection.NewConstitution ncn -> {
        o.str("type", "new_constitution");
        ncn.guardrailScriptHash().ifPresent(h -> o.str("guardrail_script_hash", HEX.formatHex(h)));
        ncn.anchor().ifPresent(an -> o.raw("constitution_anchor", anchorJson(an)));
      }
      case LedgerGovernanceProjection.InfoAction ignored -> o.str("type", "info_action");
    }
    return o;
  }

  private Json.Obj drepObj(Credential drep, Anchor anchor) {
    Json.Obj o =
        Json.obj()
            .str("drep_id", HEX.formatHex(drep.hash()))
            .bool("is_script", drep.script())
            .bool("registered", true);
    if (anchor != null) {
      o.raw("anchor", anchorJson(anchor));
    } else {
      o.nul("anchor");
    }
    return o;
  }

  /** Render all votes whose voter passes {@code keep} as a JSON array. */
  private String votesByVoter(java.util.function.Predicate<Voter> keep) {
    Json.Arr arr = Json.arr();
    ledger
        .governance()
        .votes()
        .forEach(
            (id, perVoter) ->
                perVoter.forEach(
                    (voter, vote) -> {
                      if (keep.test(voter)) {
                        arr.raw(voteJson(id, voter, vote));
                      }
                    }));
    return arr.build();
  }

  /** The registered DRep credential (key- or script-) matching {@code hash}, or null. */
  private Credential matchingDrep(byte[] hash) {
    if (hash.length != 28) {
      throw new IllegalArgumentException(
          "drep credential hash must be 28 bytes, was " + hash.length);
    }
    Credential key = new Credential(false, hash);
    if (ledger.dreps().contains(key)) {
      return key;
    }
    Credential script = new Credential(true, hash);
    return ledger.dreps().contains(script) ? script : null;
  }

  private static boolean matchesDrep(Voter voter, Credential drep) {
    Role expected = drep.script() ? Role.DREP_SCRIPT : Role.DREP_KEY;
    return voter.role() == expected && matchesHash(voter.hash(), drep.hash());
  }

  private static boolean matchesHash(byte[] a, byte[] b) {
    return java.util.Arrays.equals(a, b);
  }

  private static String proposalId(ActionId id) {
    return HEX.formatHex(id.txId()) + "#" + id.index();
  }

  private static String anchorJson(Anchor anchor) {
    return Json.obj().str("url", anchor.url()).str("hash", HEX.formatHex(anchor.hash())).build();
  }

  // ============================== helpers
  // =========================================================

  /** The shared core pool object (no vrf/metadata — those are added per route). */
  private static Json.Obj poolObj(String idHex, PoolParams p) {
    byte[] poolId = HEX.parseHex(idHex);
    Json.Arr owners = Json.arr();
    p.owners().forEach(o -> owners.str(HEX.formatHex(o)));
    Json.Arr relays = Json.arr();
    p.relays().forEach(relays::str);
    Json.Obj o =
        Json.obj()
            .str("pool_id", idHex)
            .str("pool_id_bech32", Bech32.encode("pool", poolId))
            .num("pledge", p.pledge())
            .num("fixed_cost", p.cost())
            .str("margin", Double.toString(p.margin()))
            .str("reward_account", rewardAddr(p.rewardAccount()))
            .raw("owners", owners.build())
            .raw("relays", relays.build())
            .bool("active", p.retiredEpoch().isEmpty());
    return p.retiredEpoch().isPresent()
        ? o.num("retiring_epoch", p.retiredEpoch().get())
        : o.nul("retiring_epoch");
  }

  /** A summary row for the pool list (core params; no owners/relays detail). */
  private static String poolRow(String idHex, PoolParams p) {
    Json.Obj o =
        Json.obj()
            .str("pool_id", idHex)
            .str("pool_id_bech32", Bech32.encode("pool", HEX.parseHex(idHex)))
            .num("pledge", p.pledge())
            .num("fixed_cost", p.cost())
            .str("margin", Double.toString(p.margin()))
            .bool("active", p.retiredEpoch().isEmpty());
    return (p.retiredEpoch().isPresent()
            ? o.num("retiring_epoch", p.retiredEpoch().get())
            : o.nul("retiring_epoch"))
        .build();
  }

  private static String metadataObj(Anchor ref) {
    return Json.obj().str("url", ref.url()).str("hash", HEX.formatHex(ref.hash())).build();
  }

  /**
   * Render a {@code key:HEX}/{@code script:HEX} stake credential as bare hex (Koios uses the hash).
   */
  private static String credentialHex(Credential cred) {
    return HEX.formatHex(cred.hash());
  }

  /** Best-effort bech32 of a 29-byte reward account; falls back to hex on any malformed input. */
  private static String rewardAddr(byte[] rewardAccount) {
    try {
      return CardanoAddress.toBech32(rewardAccount);
    } catch (RuntimeException e) {
      return HEX.formatHex(rewardAccount);
    }
  }
}
