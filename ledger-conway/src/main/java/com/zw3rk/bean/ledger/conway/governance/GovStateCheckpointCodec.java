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
package com.zw3rk.bean.ledger.conway.governance;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovState.ProposalMeta;
import com.zw3rk.bean.ledger.conway.Governance.CommitteeMember;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.UnitInterval;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Deterministic CBOR (de)serialization of the node's on-chain governance state — {@link GovState}
 * (tabled gov-action proposals, the votes cast on each, and the byte-exact {@code GovActionState}
 * meta of a followed-block-tabled proposal) plus {@link VoteDelegationState} (staker → DRep vote
 * delegations and the registered-DRep set) — the {@code #157} ledger-checkpoint plan's one
 * genuinely-new serializer (plan {@code lode/plan/157-ledger-checkpoint-resume.md} §WP-A): no codec
 * previously existed for either type. Mirrors {@code LedgerStateCheckpointCodec}'s conventions
 * exactly (magic + version header, deterministic map/set ordering, a byte-exact {@code
 * decode(encode(x)) ≡ x} round-trip, fail-loud decode).
 *
 * <p><b>Byte-exact contract.</b> Encoding is order-independent: every map/set is emitted with its
 * keys sorted (gov-action ids by {@code (txId, index)}, credentials by {@code (isScript, hash)},
 * voters by {@code (role, hash)}), so the same logical state always produces the identical byte
 * string regardless of the live {@link HashMap}/{@link HashSet} iteration order. An ordered {@code
 * List} field inside a single record (e.g. a {@code TreasuryWithdrawals}' {@code rewardAccounts},
 * an {@code UpdateCommittee}'s {@code removed}/{@code added}) is emitted in its original order —
 * only the top-level containers need canonicalizing.
 *
 * <p><b>Restoring full fidelity.</b> Neither {@link GovState} nor {@link VoteDelegationState}
 * exposed a public factory that restores every field a checkpoint needs: {@link GovState#seeded}
 * silently drops the per-proposal {@link ProposalMeta}, and {@link
 * VoteDelegationState#ofDelegations} silently drops the registered-DRep set (both by design — the
 * gap only this codec needed to close). This codec is paired with a small additive {@code
 * restore(...)} factory on each type (mirroring the existing {@code LedgerState.snapshot()} /
 * {@code restore()} checkpoint pattern), rather than reconstructing state through synthetic
 * transactions, which would silently depend on internal fold invariants a codec should not need to
 * know about.
 *
 * <p>Uses the in-repo {@code cbor} codec (the same {@code CborWriter}/{@code CborReader} {@code
 * LedgerStateCheckpointCodec} uses). This is pure (de)serialization: it takes / returns the public
 * {@link GovState} and {@link VoteDelegationState} values and never touches their internals.
 */
public final class GovStateCheckpointCodec {

  /** File/blob magic — guards against decoding an unrelated CBOR blob as a gov checkpoint. */
  private static final String MAGIC = "bean-gov-checkpoint";

  /**
   * Current wire version. Version 4 appends the {@link DRepActivity} of the state: every registered
   * DRep's expiry and the dormant-epoch counter, or null when the state tracks none. RATIFY needs
   * them to leave an expired DRep out of the ratio (cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Rules/Ratify.hs:267}), and they cannot be rebuilt from anything else a checkpoint holds:
   * they move with every DRep vote, {@code update_drep} and dormant epoch since the registration.
   * Versions 1 to 3 still decode, as a state that tracks none, and TRUST resume is refused for them
   * ({@link GovStateCheckpoint#legacyWithoutDRepActivity}).
   *
   * <p>Version 3 (WS87) appends {@code snapshotEpoch} and the snapshot DRep pulser's verbatim
   * {@code GovActionState} map, so a TRUST resume that does not re-read the Mithril snapshot can
   * still serve a snapshot-tabled proposal while the chain is still in the snapshot's own epoch
   * (before any RATIFY boundary) — the one window {@link GovState#proposalMeta} alone cannot cover
   * (see {@code SnapshotNodeQueryState#pulserView}'s first branch). Version 2 appends the enacted
   * protocol major and {@code drepDelegs}. Version 1 still decodes. A version-1 blob has no major,
   * so TRUST resume is refused.
   */
  public static final int FORMAT_VERSION = 4;

  private static final int FORMAT_VERSION_V1 = 1;

  /** Version 2's own current-at-the-time constant, kept as a named historical version. */
  private static final int FORMAT_VERSION_V2 = 2;

  private static final int FORMAT_VERSION_V3 = 3;

  private static final int FORMAT_VERSION_V4 = 4;

  /** Version 1: {@code [magic, version, tabled, votes, meta, delegations, dReps]}. */
  private static final int TOP_ARITY_V1 = 7;

  /** Version 2: version 1's seven fields, then the major, then {@code drepDelegs}. */
  private static final int TOP_ARITY_V2 = 9;

  /** Version 3: version 2's nine fields, then {@code snapshotEpoch}, then the pulser's raw map. */
  private static final int TOP_ARITY_V3 = TOP_ARITY_V2 + 2;

  /** Version 4: version 3's eleven fields, then the DRep activity (or null). */
  private static final int TOP_ARITY_V4 = TOP_ARITY_V3 + 1;

  /** Total order over gov-action ids: unsigned-lexicographic txId first, then the action index. */
  private static final Comparator<GovActionId> GOV_ACTION_ORDER =
      Comparator.comparing(GovActionId::txId, Arrays::compareUnsigned)
          .thenComparingInt(GovActionId::index);

  /** Total order over credentials: script flag first, then unsigned-lexicographic hash. */
  private static final Comparator<Credential> CRED_ORDER =
      Comparator.comparing(Credential::isScript)
          .thenComparing(Credential::hash, Arrays::compareUnsigned);

  /**
   * Total order over voters: role first (by CBOR tag ordinal), then unsigned-lexicographic hash.
   */
  private static final Comparator<Voter> VOTER_ORDER =
      Comparator.comparingInt((Voter v) -> v.role().ordinal())
          .thenComparing(Voter::hash, Arrays::compareUnsigned);

  private GovStateCheckpointCodec() {}

  /**
   * The decoded checkpoint. {@code legacyWithoutMajor} is true for format 1, which cannot say
   * whether the chain was still below major 10. TRUST resume must refuse that blob.
   *
   * <p>{@code snapshotEpoch}/{@code snapshotPulserRaw} (WS87, format 3 only) are the snapshot DRep
   * pulser's own epoch and verbatim {@code GovActionState} map, persisted so a TRUST resume can
   * {@code SnapshotNodeQueryState#bindSnapshotPulser} from the checkpoint instead of needing {@code
   * snapshotStateBytes}. Empty for format 1/2, and for a format-3 blob written when the node never
   * had a snapshot pulser to persist (from-genesis) or had already moved past its epoch.
   *
   * <p>{@code legacyWithoutDRepActivity} is true for formats 1 to 3, which hold no DRep expiry: the
   * decoded {@code gov} then carries {@link DRepActivity#UNTRACKED}. TRUST resume must refuse that
   * blob too, or the node tallies every later boundary without knowing who expired.
   */
  public record GovStateCheckpoint(
      GovState gov,
      VoteDelegationState voteDelegation,
      boolean legacyWithoutMajor,
      OptionalLong snapshotEpoch,
      Map<GovActionId, byte[]> snapshotPulserRaw,
      boolean legacyWithoutDRepActivity) {
    public GovStateCheckpoint {
      snapshotPulserRaw = Map.copyOf(snapshotPulserRaw);
    }
  }

  // ---- encode ---------------------------------------------------------------------------------

  /**
   * Serialize a governance checkpoint with no snapshot pulser to persist — the common case for
   * every caller that does not itself source the snapshot's DRep pulser (the settled-lag
   * checkpointer, the diagnostics soak engines, the #157 accounting codecs). Equivalent to {@link
   * #encode(GovState, VoteDelegationState, OptionalLong, Map)} with {@link OptionalLong#empty()}
   * and an empty pulser map.
   */
  public static byte[] encode(GovState gov, VoteDelegationState voteDelegation) {
    return encode(gov, voteDelegation, OptionalLong.empty(), Map.of());
  }

  /**
   * Serialize a governance checkpoint to a self-describing, deterministically-ordered CBOR blob
   * (format 4). {@code snapshotEpoch}/{@code snapshotPulserRaw} are the live boot's own {@code
   * SnapshotNodeQueryState#bindSnapshotPulser} values when it bound them from a freshly-read
   * Mithril snapshot (empty otherwise) — the one thing a later TRUST resume cannot re-derive on its
   * own, since it does not re-read {@code snapshotStateBytes}.
   */
  public static byte[] encode(
      GovState gov,
      VoteDelegationState voteDelegation,
      OptionalLong snapshotEpoch,
      Map<GovActionId, byte[]> snapshotPulserRaw) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(TOP_ARITY_V4).writeText(MAGIC).writeUInt(FORMAT_VERSION);
    writeTabledMap(w, gov.tabledProposals());
    writeVotesMap(w, gov.tabledProposals().keySet(), gov);
    writeMetaMap(w, metaMapOf(gov));
    writeDelegationsMap(w, voteDelegation.delegations());
    writeCredentialSet(w, voteDelegation.registeredDReps());
    w.writeUInt(voteDelegation.enactedMajor());
    writeDrepDelegs(w, voteDelegation.drepDelegs());
    writeOptLong(w, snapshotEpoch);
    writeRawGovActionStateMap(w, snapshotPulserRaw);
    writeDRepActivity(w, gov.drepActivity());
    return w.toByteArray();
  }

  /**
   * {@code null} for a state that tracks no DRep expiry, else {@code [numDormantEpochs, {credential
   * => drepExpiry}]} with the credentials sorted.
   */
  private static void writeDRepActivity(CborWriter w, DRepActivity activity) {
    if (!activity.tracked()) {
      w.writeNull();
      return;
    }
    Map<Credential, Long> expiries = activity.expiries();
    List<Credential> keys = new ArrayList<>(expiries.keySet());
    keys.sort(CRED_ORDER);
    w.writeArrayHeader(2).writeUInt(activity.numDormantEpochs());
    w.writeMapHeader(keys.size());
    for (Credential c : keys) {
      writeCredential(w, c);
      w.writeUInt(expiries.get(c));
    }
  }

  private static DRepActivity readDRepActivity(CborReader r) {
    if (readNullIfPresent(r)) {
      return DRepActivity.UNTRACKED;
    }
    requireArray(r, 2, "DRep activity");
    long dormant = r.readUInt();
    long n = requireMap(r, "DRep expiries");
    Map<Credential, Long> expiries = new LinkedHashMap<>();
    for (long i = 0; i < n; i++) {
      Credential c = readCredential(r);
      if (expiries.put(c, r.readUInt()) != null) {
        throw new IllegalStateException("duplicate DRep in the expiry map");
      }
    }
    return DRepActivity.of(expiries, dormant);
  }

  /**
   * The complete {@code gov-action-id -> ProposalMeta} map, over every currently-tabled id (a
   * superset of the old {@code postSnapshotProposalIds}-restricted domain — WS87 supervisor review
   * 2026-10-02: iterating every tabled id and filtering on presence here, rather than trusting
   * {@link GovState#postSnapshotProposalIds} to already be that exact set, does not depend on that
   * accessor's own invariant holding). A tabled id with no recorded meta (no followed-block
   * tabling, and no {@link GovState#withProposalMeta} attached) is simply absent from the output,
   * as before.
   */
  private static Map<GovActionId, ProposalMeta> metaMapOf(GovState gov) {
    Map<GovActionId, ProposalMeta> out = new LinkedHashMap<>();
    for (GovActionId id : gov.tabledProposals().keySet()) {
      gov.proposalMeta(id).ifPresent(m -> out.put(id, m));
    }
    return out;
  }

  private static void writeOptLong(CborWriter w, OptionalLong v) {
    if (v.isEmpty()) {
      w.writeNull();
    } else {
      w.writeUInt(v.getAsLong());
    }
  }

  /**
   * The snapshot pulser's raw {@code GovActionState} map, keyed by gov-action id (sorted for a
   * deterministic byte-exact encoding) — each value spliced in verbatim ({@link
   * CborWriter#writeEncoded}), since it is already a self-contained 7-field {@code GovActionState}
   * array ({@code SnapshotGovStateLoader#loadPulserGovActionStatesRaw}), not a typed record this
   * codec would otherwise reconstruct.
   */
  private static void writeRawGovActionStateMap(CborWriter w, Map<GovActionId, byte[]> raw) {
    List<GovActionId> keys = sortedGovActionIds(raw.keySet());
    w.writeMapHeader(keys.size());
    for (GovActionId id : keys) {
      writeGovActionId(w, id);
      w.writeEncoded(raw.get(id));
    }
  }

  /**
   * BEAN-AR-20260818-24 — the tabled map is written in the govstate's own ITERATION order, not
   * sorted, because for this one map the order is semantic rather than cosmetic.
   *
   * <p>{@code GovernanceEnactment} walks {@code govState.tabledProposals().entrySet()} to build the
   * ratification list, and {@code GovState} holds it in a {@code LinkedHashMap} — so live
   * ratification follows the order proposals were TABLED. Sorting on the way out and restoring into
   * a {@code LinkedHashMap} on the way back in meant a resumed node ratified in sorted order while
   * a continuous node ratified in arrival order: with two concurrently ratifiable actions the two
   * nodes could enact different winners, from the same chain. The round-trip test could not see it
   * because record equality ignores map order — replay differing from live is exactly the class of
   * bug a round-trip test is blind to.
   *
   * <p>Writing insertion order costs no determinism: two nodes that followed the same chain tabled
   * the same proposals in the same sequence, so they still produce byte-identical checkpoints. It
   * is also the SAFE direction — it changes only what the checkpoint records, leaving the live
   * ratification path (which is the one that has to match the network) untouched. Making the live
   * path sort instead would have been a consensus change made to fix a serialization bug.
   *
   * <p>Older checkpoints, written sorted, still decode: they simply restore in the order they were
   * written, which is the behaviour they already had. No format bump is needed for that.
   */
  private static void writeTabledMap(CborWriter w, Map<GovActionId, ProposalProcedure> tabled) {
    w.writeMapHeader(tabled.size());
    for (Map.Entry<GovActionId, ProposalProcedure> e : tabled.entrySet()) {
      writeGovActionId(w, e.getKey());
      writeProposalProcedure(w, e.getValue());
    }
  }

  /**
   * The votes map, keyed by gov-action id (sorted) then voter (sorted). Only ids with at least one
   * vote are emitted; {@code tabledIds} bounds the iteration to the ids we're checkpointing (a
   * {@link GovState} tracks votes only for ids it has tabled).
   */
  private static void writeVotesMap(CborWriter w, Set<GovActionId> tabledIds, GovState gov) {
    List<GovActionId> withVotes = new ArrayList<>();
    for (GovActionId id : tabledIds) {
      if (!gov.votesFor(id).isEmpty()) {
        withVotes.add(id);
      }
    }
    withVotes.sort(GOV_ACTION_ORDER);
    w.writeMapHeader(withVotes.size());
    for (GovActionId id : withVotes) {
      writeGovActionId(w, id);
      writeVoterVoteMap(w, gov.votesFor(id));
    }
  }

  private static void writeVoterVoteMap(CborWriter w, Map<Voter, Vote> votes) {
    List<Voter> keys = new ArrayList<>(votes.keySet());
    keys.sort(VOTER_ORDER);
    w.writeMapHeader(keys.size());
    for (Voter v : keys) {
      writeVoter(w, v);
      w.writeUInt(votes.get(v).ordinal());
    }
  }

  private static void writeMetaMap(CborWriter w, Map<GovActionId, ProposalMeta> meta) {
    // Meta stays sorted: it is looked up by id and nothing iterates it for a decision, so a
    // canonical order here is free (BEAN-AR-20260818-24 concerns the tabled map only).
    List<GovActionId> keys = sortedGovActionIds(meta.keySet());
    w.writeMapHeader(keys.size());
    for (GovActionId id : keys) {
      writeGovActionId(w, id);
      ProposalMeta m = meta.get(id);
      w.writeArrayHeader(3).writeUInt(m.proposedIn()).writeUInt(m.expiresAfter());
      w.writeBytes(m.rawProcedure());
    }
  }

  private static void writeDelegationsMap(CborWriter w, Map<Credential, DRep> delegations) {
    List<Credential> keys = new ArrayList<>(delegations.keySet());
    keys.sort(CRED_ORDER);
    w.writeMapHeader(keys.size());
    for (Credential c : keys) {
      writeCredential(w, c);
      writeDRep(w, delegations.get(c));
    }
  }

  private static void writeDrepDelegs(CborWriter w, Map<Credential, Set<Credential>> sets) {
    List<Credential> keys = new ArrayList<>(sets.keySet());
    keys.sort(CRED_ORDER);
    w.writeMapHeader(keys.size());
    for (Credential drep : keys) {
      writeCredential(w, drep);
      writeCredentialSet(w, sets.get(drep));
    }
  }

  private static void writeCredentialSet(CborWriter w, Set<Credential> creds) {
    List<Credential> keys = new ArrayList<>(creds);
    keys.sort(CRED_ORDER);
    w.writeArrayHeader(keys.size());
    for (Credential c : keys) {
      writeCredential(w, c);
    }
  }

  private static List<GovActionId> sortedGovActionIds(Set<GovActionId> ids) {
    List<GovActionId> keys = new ArrayList<>(ids);
    keys.sort(GOV_ACTION_ORDER);
    return keys;
  }

  private static void writeGovActionId(CborWriter w, GovActionId id) {
    w.writeArrayHeader(2).writeBytes(id.txId()).writeUInt(id.index());
  }

  private static void writeOptGovActionId(CborWriter w, Optional<GovActionId> id) {
    if (id.isEmpty()) {
      w.writeNull();
    } else {
      writeGovActionId(w, id.get());
    }
  }

  private static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeBool(c.isScript()).writeBytes(c.hash());
  }

  private static void writeOptBytes(CborWriter w, Optional<byte[]> bytes) {
    if (bytes.isEmpty()) {
      w.writeNull();
    } else {
      w.writeBytes(bytes.get());
    }
  }

  private static void writeOptAnchor(CborWriter w, Optional<Cert.Anchor> anchor) {
    if (anchor.isEmpty()) {
      w.writeNull();
      return;
    }
    Cert.Anchor a = anchor.get();
    w.writeArrayHeader(2).writeText(a.url()).writeBytes(a.hash());
  }

  private static void writeProtocolVersion(CborWriter w, ProtocolVersion pv) {
    w.writeArrayHeader(2).writeUInt(pv.major()).writeUInt(pv.minor());
  }

  private static void writeUnitInterval(CborWriter w, UnitInterval ui) {
    w.writeArrayHeader(2).writeInteger(ui.numerator()).writeInteger(ui.denominator());
  }

  private static void writeCommitteeMember(CborWriter w, CommitteeMember m) {
    writeCredential(w, m.coldCredential());
    w.writeUInt(m.epoch());
  }

  private static void writeBytesList(CborWriter w, List<byte[]> list) {
    w.writeArrayHeader(list.size());
    for (byte[] b : list) {
      w.writeBytes(b);
    }
  }

  private static void writeLongList(CborWriter w, List<Long> list) {
    w.writeArrayHeader(list.size());
    for (long v : list) {
      w.writeUInt(v);
    }
  }

  private static void writeCredentialList(CborWriter w, List<Credential> list) {
    w.writeArrayHeader(list.size());
    for (Credential c : list) {
      writeCredential(w, c);
    }
  }

  private static void writeCommitteeMemberList(CborWriter w, List<CommitteeMember> list) {
    w.writeArrayHeader(list.size());
    for (CommitteeMember m : list) {
      writeCommitteeMember(w, m);
    }
  }

  /**
   * {@link GovAction} on the wire as {@code [discriminant, ...fields]}, one array per variant sized
   * to that variant's own field count (not the on-chain CDDL's wire tags/arity — this is a
   * checkpoint-internal encoding, free to be simpler than the consensus format it round-trips the
   * decoded value of).
   */
  private static void writeGovAction(CborWriter w, GovAction action) {
    switch (action) {
      case GovAction.ParameterChange a -> {
        w.writeArrayHeader(4).writeUInt(0);
        writeOptGovActionId(w, a.prevActionId());
        w.writeBytes(a.protocolParamUpdate());
        writeOptBytes(w, a.guardrailScriptHash());
      }
      case GovAction.HardForkInitiation a -> {
        w.writeArrayHeader(3).writeUInt(1);
        writeOptGovActionId(w, a.prevActionId());
        writeProtocolVersion(w, a.protocolVersion());
      }
      case GovAction.TreasuryWithdrawals a -> {
        w.writeArrayHeader(5).writeUInt(2);
        writeBytesList(w, a.rewardAccounts());
        writeLongList(w, a.coins());
        // Byte-identical to the prior writeUInt for every total a `long` field could hold: for a
        // value ≤ 2^64-1 writeInteger emits the same major-0 uint. Only a Σ that exceeds uint64
        // (legal upstream — Coin is an unbounded Integer; A-HIGH-13) reaches the tag-2 bignum arm,
        // which readUnsignedInteger below unwraps.
        w.writeInteger(a.totalWithdrawal());
        writeOptBytes(w, a.guardrailScriptHash());
      }
      case GovAction.NoConfidence a -> {
        w.writeArrayHeader(2).writeUInt(3);
        writeOptGovActionId(w, a.prevActionId());
      }
      case GovAction.UpdateCommittee a -> {
        w.writeArrayHeader(5).writeUInt(4);
        writeOptGovActionId(w, a.prevActionId());
        writeCredentialList(w, a.removed());
        writeCommitteeMemberList(w, a.added());
        writeUnitInterval(w, a.quorum());
      }
      case GovAction.NewConstitution a -> {
        w.writeArrayHeader(4).writeUInt(5);
        writeOptGovActionId(w, a.prevActionId());
        writeOptBytes(w, a.scriptHash());
        writeOptAnchor(w, a.anchor());
      }
      case GovAction.InfoAction ignored -> w.writeArrayHeader(1).writeUInt(6);
    }
  }

  /**
   * {@link DRep} on the wire as {@code [discriminant, ...fields]} — checkpoint-internal tags (0
   * Credentialed / 1 Abstain / 2 NoConfidence), distinct from the on-chain {@code drep} CDDL tags
   * (which fold key/script credentials into separate discriminants 0/1; here the nested {@link
   * Credential}'s own {@code isScript} flag already disambiguates).
   */
  private static void writeDRep(CborWriter w, DRep drep) {
    switch (drep) {
      case DRep.Credentialed d -> {
        w.writeArrayHeader(2).writeUInt(0);
        writeCredential(w, d.credential());
      }
      case DRep.Abstain ignored -> w.writeArrayHeader(1).writeUInt(1);
      case DRep.NoConfidence ignored -> w.writeArrayHeader(1).writeUInt(2);
    }
  }

  private static void writeVoter(CborWriter w, Voter voter) {
    w.writeArrayHeader(2).writeUInt(voter.role().ordinal()).writeBytes(voter.hash());
  }

  private static void writeProposalProcedure(CborWriter w, ProposalProcedure p) {
    w.writeArrayHeader(4).writeUInt(p.deposit());
    w.writeBytes(p.rewardAccount());
    writeGovAction(w, p.action());
    writeOptAnchor(w, p.anchor());
  }

  // ---- decode ---------------------------------------------------------------------------------

  /**
   * Parse a governance checkpoint. Fails loudly (an unchecked exception) on a wrong magic/version,
   * a malformed or truncated stream, or trailing data — never returns a partially-restored state.
   */
  public static GovStateCheckpoint decode(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    long arity = requireArrayNonNeg(r, "gov state checkpoint");
    if (arity != TOP_ARITY_V1
        && arity != TOP_ARITY_V2
        && arity != TOP_ARITY_V3
        && arity != TOP_ARITY_V4) {
      throw new IllegalStateException(
          "gov state checkpoint expected "
              + TOP_ARITY_V1
              + ", "
              + TOP_ARITY_V2
              + ", "
              + TOP_ARITY_V3
              + " or "
              + TOP_ARITY_V4
              + " entries but found "
              + arity);
    }
    String magic = r.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported gov checkpoint magic: " + magic);
    }
    int version = Math.toIntExact(r.readUInt());
    if ((version == FORMAT_VERSION_V1 && arity != TOP_ARITY_V1)
        || (version == FORMAT_VERSION_V2 && arity != TOP_ARITY_V2)
        || (version == FORMAT_VERSION_V3 && arity != TOP_ARITY_V3)
        || (version == FORMAT_VERSION_V4 && arity != TOP_ARITY_V4)
        || (version != FORMAT_VERSION_V1
            && version != FORMAT_VERSION_V2
            && version != FORMAT_VERSION_V3
            && version != FORMAT_VERSION_V4)) {
      throw new IllegalStateException("unsupported gov checkpoint version: " + version);
    }
    Map<GovActionId, ProposalProcedure> tabled = readTabledMap(r);
    Map<GovActionId, Map<Voter, Vote>> votes = readVotesMap(r);
    Map<GovActionId, ProposalMeta> meta = readMetaMap(r);
    Map<Credential, DRep> delegations = readDelegationsMap(r);
    Set<Credential> registeredDReps = readCredentialSet(r);
    GovState gov = GovState.restore(tabled, votes, meta);
    if (version == FORMAT_VERSION_V1) {
      requireConsumed(r);
      // Format 1 has no major and no multi-sets. Rebuild the post-migration shape. Resume refuses
      // it: the major might have been below 10, and a 1:1 index would drop stale membership.
      return new GovStateCheckpoint(
          gov,
          VoteDelegationState.restore(delegations, registeredDReps),
          true,
          OptionalLong.empty(),
          Map.of(),
          true);
    }
    int major = Math.toIntExact(r.readUInt());
    Map<Credential, Set<Credential>> drepDelegs = readDrepDelegs(r);
    VoteDelegationState voteDelegation =
        VoteDelegationState.restore(delegations, registeredDReps, drepDelegs, major);
    if (version == FORMAT_VERSION_V2) {
      requireConsumed(r);
      return new GovStateCheckpoint(
          gov, voteDelegation, false, OptionalLong.empty(), Map.of(), true);
    }
    // WS87, format 3: the snapshot pulser's own epoch + verbatim GovActionState map.
    OptionalLong snapshotEpoch = readOptLong(r);
    Map<GovActionId, byte[]> snapshotPulserRaw = readRawGovActionStateMap(r);
    if (version == FORMAT_VERSION_V3) {
      requireConsumed(r);
      return new GovStateCheckpoint(
          gov, voteDelegation, false, snapshotEpoch, snapshotPulserRaw, true);
    }
    // Format 4: the DRep expiries and the dormant-epoch counter.
    DRepActivity activity = readDRepActivity(r);
    requireConsumed(r);
    return new GovStateCheckpoint(
        gov.withDRepActivity(activity),
        voteDelegation,
        false,
        snapshotEpoch,
        snapshotPulserRaw,
        false);
  }

  /**
   * BEAN-AR-20260818-24 — LinkedHashMap, because the ENCODED order is the ratification order.
   *
   * <p>This read into a {@code HashMap}, so the restored order was neither the written order nor
   * the sorted one: it was hash order, decided by {@code GovActionId.hashCode()}. {@code
   * GovState.restore} then froze that into a {@code LinkedHashMap} and {@code GovernanceEnactment}
   * ratified in it. The encode-side sort was the only thing making any of this look stable, and it
   * was never the order the live node used.
   */
  private static Map<GovActionId, ProposalProcedure> readTabledMap(CborReader r) {
    long n = requireMap(r, "tabled proposals map");
    Map<GovActionId, ProposalProcedure> out = new LinkedHashMap<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      GovActionId id = readGovActionId(r);
      out.put(id, readProposalProcedure(r));
    }
    return out;
  }

  private static Map<GovActionId, Map<Voter, Vote>> readVotesMap(CborReader r) {
    long n = requireMap(r, "votes map");
    Map<GovActionId, Map<Voter, Vote>> out = new HashMap<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      GovActionId id = readGovActionId(r);
      out.put(id, readVoterVoteMap(r));
    }
    return out;
  }

  private static Map<Voter, Vote> readVoterVoteMap(CborReader r) {
    long n = requireMap(r, "voter->vote map");
    Map<Voter, Vote> out = new HashMap<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      Voter voter = readVoter(r);
      out.put(voter, readVote(r));
    }
    return out;
  }

  private static Map<GovActionId, ProposalMeta> readMetaMap(CborReader r) {
    long n = requireMap(r, "proposal meta map");
    Map<GovActionId, ProposalMeta> out = new HashMap<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      GovActionId id = readGovActionId(r);
      requireArray(r, 3, "proposal meta");
      long proposedIn = r.readUInt();
      long expiresAfter = r.readUInt();
      byte[] rawProcedure = readBytes(r);
      out.put(id, new ProposalMeta(proposedIn, expiresAfter, rawProcedure));
    }
    return out;
  }

  private static Map<Credential, DRep> readDelegationsMap(CborReader r) {
    long n = requireMap(r, "delegations map");
    Map<Credential, DRep> out = new HashMap<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      Credential c = readCredential(r);
      out.put(c, readDRep(r));
    }
    return out;
  }

  private static Map<Credential, Set<Credential>> readDrepDelegs(CborReader r) {
    long n = requireMap(r, "drepDelegs");
    Map<Credential, Set<Credential>> out = new LinkedHashMap<>();
    for (long i = 0; i < n; i++) {
      Credential drep = readCredential(r);
      out.put(drep, readCredentialSet(r));
    }
    return out;
  }

  private static Set<Credential> readCredentialSet(CborReader r) {
    long n = requireArrayNonNeg(r, "credential set");
    Set<Credential> out = new HashSet<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      out.add(readCredential(r));
    }
    return out;
  }

  private static GovActionId readGovActionId(CborReader r) {
    requireArray(r, 2, "gov action id");
    byte[] txId = readBytes(r);
    if (txId.length != 32) {
      throw new IllegalArgumentException("gov action txId must be 32 bytes, got " + txId.length);
    }
    long rawIx = r.readUInt();
    if (rawIx < 0 || rawIx > 0xFFFFL) {
      throw new IllegalArgumentException(
          "gov action index out of Word16 range: " + Long.toUnsignedString(rawIx));
    }
    return new GovActionId(txId, (int) rawIx);
  }

  private static Optional<GovActionId> readOptGovActionId(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    return Optional.of(readGovActionId(r));
  }

  private static Credential readCredential(CborReader r) {
    requireArray(r, 2, "credential");
    boolean isScript = r.readBool();
    return new Credential(isScript, readBytes(r));
  }

  private static Optional<byte[]> readOptBytes(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    return Optional.of(readBytes(r));
  }

  private static Optional<Cert.Anchor> readOptAnchor(CborReader r) {
    if (readNullIfPresent(r)) {
      return Optional.empty();
    }
    requireArray(r, 2, "anchor");
    String url = r.readTextString();
    byte[] hash = readBytes(r);
    return Optional.of(new Cert.Anchor(url, hash));
  }

  private static ProtocolVersion readProtocolVersion(CborReader r) {
    requireArray(r, 2, "protocol version");
    return new ProtocolVersion(r.readUInt(), r.readUInt());
  }

  private static UnitInterval readUnitInterval(CborReader r) {
    requireArray(r, 2, "unit interval");
    return new UnitInterval(r.readBigInteger(), r.readBigInteger());
  }

  private static CommitteeMember readCommitteeMember(CborReader r) {
    Credential cred = readCredential(r);
    return new CommitteeMember(cred, r.readUInt());
  }

  private static List<byte[]> readBytesList(CborReader r) {
    long n = requireArrayNonNeg(r, "bytes list");
    List<byte[]> out = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      out.add(readBytes(r));
    }
    return out;
  }

  private static List<Long> readLongList(CborReader r) {
    long n = requireArrayNonNeg(r, "long list");
    List<Long> out = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      out.add(r.readUInt());
    }
    return out;
  }

  private static List<Credential> readCredentialList(CborReader r) {
    long n = requireArrayNonNeg(r, "credential list");
    List<Credential> out = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      out.add(readCredential(r));
    }
    return out;
  }

  private static List<CommitteeMember> readCommitteeMemberList(CborReader r) {
    long n = requireArrayNonNeg(r, "committee member list");
    List<CommitteeMember> out = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      out.add(readCommitteeMember(r));
    }
    return out;
  }

  private static GovAction readGovAction(CborReader r) {
    long n = requireArrayNonNeg(r, "gov action");
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 0 -> {
        requireLen(n, 4, "ParameterChange");
        Optional<GovActionId> prev = readOptGovActionId(r);
        byte[] ppUpdate = readBytes(r);
        Optional<byte[]> guardrail = readOptBytes(r);
        yield new GovAction.ParameterChange(prev, ppUpdate, guardrail);
      }
      case 1 -> {
        requireLen(n, 3, "HardForkInitiation");
        Optional<GovActionId> prev = readOptGovActionId(r);
        ProtocolVersion pv = readProtocolVersion(r);
        yield new GovAction.HardForkInitiation(prev, pv);
      }
      case 2 -> {
        requireLen(n, 5, "TreasuryWithdrawals");
        List<byte[]> accounts = readBytesList(r);
        List<Long> coins = readLongList(r);
        BigInteger total = readUnsignedInteger(r);
        Optional<byte[]> guardrail = readOptBytes(r);
        yield new GovAction.TreasuryWithdrawals(accounts, coins, total, guardrail);
      }
      case 3 -> {
        requireLen(n, 2, "NoConfidence");
        yield new GovAction.NoConfidence(readOptGovActionId(r));
      }
      case 4 -> {
        requireLen(n, 5, "UpdateCommittee");
        Optional<GovActionId> prev = readOptGovActionId(r);
        List<Credential> removed = readCredentialList(r);
        List<CommitteeMember> added = readCommitteeMemberList(r);
        UnitInterval quorum = readUnitInterval(r);
        yield new GovAction.UpdateCommittee(prev, removed, added, quorum);
      }
      case 5 -> {
        requireLen(n, 4, "NewConstitution");
        Optional<GovActionId> prev = readOptGovActionId(r);
        Optional<byte[]> scriptHash = readOptBytes(r);
        Optional<Cert.Anchor> anchor = readOptAnchor(r);
        yield new GovAction.NewConstitution(prev, scriptHash, anchor);
      }
      case 6 -> {
        requireLen(n, 1, "InfoAction");
        yield new GovAction.InfoAction();
      }
      default -> throw new IllegalStateException("unknown gov_action discriminant: " + tag);
    };
  }

  private static DRep readDRep(CborReader r) {
    long n = requireArrayNonNeg(r, "drep");
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 0 -> {
        requireLen(n, 2, "DRep.Credentialed");
        yield new DRep.Credentialed(readCredential(r));
      }
      case 1 -> {
        requireLen(n, 1, "DRep.Abstain");
        yield new DRep.Abstain();
      }
      case 2 -> {
        requireLen(n, 1, "DRep.NoConfidence");
        yield new DRep.NoConfidence();
      }
      default -> throw new IllegalStateException("unknown drep discriminant: " + tag);
    };
  }

  private static Voter readVoter(CborReader r) {
    requireArray(r, 2, "voter");
    int roleOrdinal = Math.toIntExact(r.readUInt());
    Role[] roles = Role.values();
    if (roleOrdinal < 0 || roleOrdinal >= roles.length) {
      throw new IllegalStateException("unknown voter role ordinal: " + roleOrdinal);
    }
    return new Voter(roles[roleOrdinal], readBytes(r));
  }

  private static Vote readVote(CborReader r) {
    long v = r.readUInt();
    Vote[] votes = Vote.values();
    if (v < 0 || v >= votes.length) {
      throw new IllegalStateException("unknown vote ordinal: " + v);
    }
    return votes[(int) v];
  }

  private static ProposalProcedure readProposalProcedure(CborReader r) {
    requireArray(r, 4, "proposal procedure");
    long deposit = r.readUInt();
    byte[] rewardAccount = readBytes(r);
    GovAction action = readGovAction(r);
    Optional<Cert.Anchor> anchor = readOptAnchor(r);
    return new ProposalProcedure(deposit, rewardAccount, action, anchor);
  }

  private static byte[] readBytes(CborReader r) {
    return CborSegments.bytes(r.readByteString());
  }

  /**
   * Read a non-negative integer written by {@link CborWriter#writeInteger}: a major-0 uint for
   * anything up to {@code 2^64-1} (the shared reader already treats that as unsigned), or a tag-2
   * positive bignum beyond it. The shared {@code CborReader.readBigInteger} does not handle
   * bignums, so the tag is unwrapped here — the treasury-withdrawal total is the one checkpointed
   * field whose exact value can exceed uint64 (A-HIGH-13).
   */
  private static BigInteger readUnsignedInteger(CborReader r) {
    if (r.peekMajorType() != 6) {
      return r.readBigInteger();
    }
    long tag = r.readTag();
    if (tag != 2) {
      throw new IllegalStateException("expected positive-bignum tag 2, got " + tag);
    }
    return new BigInteger(1, readBytes(r));
  }

  private static OptionalLong readOptLong(CborReader r) {
    if (readNullIfPresent(r)) {
      return OptionalLong.empty();
    }
    return OptionalLong.of(r.readUInt());
  }

  /** The inverse of {@link #writeRawGovActionStateMap}: each value read back as raw CBOR bytes. */
  private static Map<GovActionId, byte[]> readRawGovActionStateMap(CborReader r) {
    long n = requireMap(r, "snapshot pulser raw GovActionState map");
    Map<GovActionId, byte[]> out = new LinkedHashMap<>(Math.max(16, (int) (n * 2)));
    for (long i = 0; i < n; i++) {
      GovActionId id = readGovActionId(r);
      out.put(id, r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    return out;
  }

  private static boolean readNullIfPresent(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return true;
    }
    return false;
  }

  private static long requireArray(CborReader r, long expected, String what) {
    long n = r.readArrayHeader();
    if (n != expected) {
      throw new IllegalStateException(what + " expected " + expected + " entries but found " + n);
    }
    return n;
  }

  private static long requireArrayNonNeg(CborReader r, String what) {
    long n = r.readArrayHeader();
    if (n < 0) {
      throw new IllegalStateException(what + " must be definite-length");
    }
    return n;
  }

  private static long requireMap(CborReader r, String what) {
    long n = r.readMapHeader();
    if (n < 0) {
      throw new IllegalStateException(what + " must be definite-length");
    }
    return n;
  }

  private static void requireLen(long actual, long expected, String what) {
    if (actual != expected) {
      throw new IllegalStateException(
          what + " expected " + expected + " entries but found " + actual);
    }
  }

  private static void requireConsumed(CborReader r) {
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing data after gov state checkpoint");
    }
  }
}
