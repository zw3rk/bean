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

import static com.zw3rk.bean.ledger.conway.ConwayCbor.readCredential;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * Decodes the bootstrap snapshot's {@code ConwayGovState} into the seed the live enactment engine
 * needs — increment 6 step 4. Grounded against the <b>real</b> PreProd e293 snapshot (cross-checked
 * vs a stock {@code cardano-cli query gov-state}: 14 committee members, threshold 2/3, the van
 * Rossem {@code HardForkInitiation} proposal with its votes).
 *
 * <p>Layout (verified): {@code ConwayGovState} is a 7-element array; this reads idx 0 {@code
 * proposals} and idx 1 {@code committee}, skipping the rest. {@code proposals = [roots, omap]}
 * where {@code roots} is a 4-element array of {@code StrictMaybe GovActionId} (the per-purpose
 * enacted chain) and {@code omap} is an array of {@code GovActionState}. A {@code GovActionState}
 * is a 7-element array {@code [gasId, gasCommitteeVotes, gasDRepVotes, gasStakePoolVotes,
 * gasProposalProcedure, gasProposedIn, gasExpiresAfter]} — the committee/DRep votes are maps keyed
 * by {@code credential = [type, hash]}, the pool votes by a bare 28-byte key-hash. {@code committee
 * = StrictMaybe [members : {credential => epoch}, threshold : unit_interval]}. {@code StrictMaybe}
 * encodes as a CBOR array: {@code []} = absent, {@code [x]} = present.
 *
 * <p>This seeds the proposals + their accumulated votes (as a {@link GovState}), the committee
 * (cold-credential members → term epoch + the quorum), each proposal's expiry epoch, and the
 * per-purpose enacted-action roots. The follow path then folds later votes on top (increment 6a);
 * {@link GovernanceEnactment} consumes it at the epoch boundary.
 *
 * <p><b>The pre-computed ratification distributions</b> (increment 6 step 4, completing the seed)
 * are read from {@code ConwayGovState} idx 6, the {@code dRepPulsingState}. It serialises as {@code
 * [PulsingSnapshot, RatifyState]} (the {@code DRComplete} form; upstream {@code DRepPulser.hs}
 * {@code EncCBOR (DRepPulsingState)}), and {@code PulsingSnapshot = [psProposals, psDRepDistr,
 * psDRepState, psPoolDistr]}. We take three: {@code psDRepDistr = {DRep => CompactForm Coin}} (the
 * DRep stake distribution — {@code DRep = [0,kh]/[1,sh]/[2 always-abstain]/[3
 * always-no-confidence]}), {@code psDRepState = {Credential => DRepState}} (each DRep's expiry;
 * {@code DRepState} field 0 is {@code drepExpiry}), and {@code psPoolDistr = {KeyHash =>
 * CompactForm Coin}} (per-pool active stake). These are exactly the distributions the ledger
 * ratifies the <b>next</b> epoch boundary with (the pulser snapshots them at the start of the
 * epoch), so for a node bootstrapping at epoch {@code E} they are the correct inputs for the {@code
 * E → E+1} boundary — the alignment the van Rossem fork soak depends on. The maps are
 * <b>indefinite-length</b> in the snapshot.
 *
 * <p>The constitutional-committee <b>hot-credential</b> authorisations (needed because committee
 * votes are keyed by hot credential) live in the {@code CertState} {@code VState}, not in {@code
 * ConwayGovState}; {@link #decodeCommitteeAuthorizations} reads them from {@link
 * SnapshotLoader#rawVState}.
 */
public final class SnapshotGovStateLoader {

  private SnapshotGovStateLoader() {}

  /**
   * The decoded seed: the tabled proposals + votes, the committee, the expiry epochs, the roots,
   * and the pre-computed ratification distributions (DRep stake + expiry, per-pool active stake).
   *
   * <p>{@code committeeElected} is the committee's {@code StrictMaybe} tag: {@code SJust} for an
   * elected committee, even one with no member left, {@code SNothing} after a motion of no
   * confidence. RATIFY reads the tag, not the member count ({@code isElectedCommittee = isSJust
   * ensCommittee}, cardano-ledger {@code a8202cd7f3} {@code Conway/Governance/Internal.hs:371,
   * :502}).
   */
  public record SnapshotGovState(
      GovState govState,
      Map<Credential, Long> committeeMembers,
      Ratio committeeThreshold,
      Map<GovActionId, Long> expiresAfter,
      List<Optional<GovActionId>> roots,
      DRepStakeDistribution dRepDistribution,
      Map<Credential, Long> dRepExpiry,
      Map<Credential, Long> poolStakes,
      boolean committeeElected) {

    /**
     * A seed whose committee is elected exactly when it has members: what a caller that builds the
     * seed by hand, without the snapshot's {@code StrictMaybe} tag, has to go by.
     */
    public SnapshotGovState(
        GovState govState,
        Map<Credential, Long> committeeMembers,
        Ratio committeeThreshold,
        Map<GovActionId, Long> expiresAfter,
        List<Optional<GovActionId>> roots,
        DRepStakeDistribution dRepDistribution,
        Map<Credential, Long> dRepExpiry,
        Map<Credential, Long> poolStakes) {
      this(
          govState,
          committeeMembers,
          committeeThreshold,
          expiresAfter,
          roots,
          dRepDistribution,
          dRepExpiry,
          poolStakes,
          !committeeMembers.isEmpty());
    }

    /**
     * The per-purpose enacted-action chain ({@link GovRelation}) from the 4 decoded roots. Upstream
     * {@code GovRelation} encodes in the order {@code [grPParamUpdate, grHardFork, grCommittee,
     * grConstitution]} (cardano-ledger {@code DRep.hs}/{@code Procedures.hs} — verified against
     * master), so the roots list is {@code [pparams, hardFork, committee, constitution]}; bean's
     * {@link GovRelation} constructor takes {@code (committee, constitution, hardFork, pparams)}.
     */
    public GovRelation govRelation() {
      return new GovRelation(roots.get(2), roots.get(3), roots.get(1), roots.get(0));
    }
  }

  /** Decode the {@code ConwayGovState} array bytes ({@link SnapshotLoader#rawConwayGovState}). */
  public static SnapshotGovState decode(byte[] rawConwayGovState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    r.readArrayHeader(); // ConwayGovState = 7-element array

    // idx 0: proposals = [roots, omap]
    r.readArrayHeader(); // [roots, omap]
    List<Optional<GovActionId>> roots = decodeRoots(r);
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    Map<GovActionId, Map<Voter, Vote>> votes = new LinkedHashMap<>();
    Map<GovActionId, Long> expiresAfter = new LinkedHashMap<>();
    forEachItem(r, () -> decodeGovActionState(r, tabled, votes, expiresAfter));

    // idx 1: committee = StrictMaybe [members, threshold]
    Map<Credential, Long> members = new LinkedHashMap<>();
    Ratio threshold = Ratio.ZERO;
    long committeePresent = r.readArrayHeader(); // StrictMaybe: 0 = none, 1 = SJust
    if (committeePresent == 1) {
      r.readArrayHeader(); // Committee = [members, threshold]
      StrictCborReader.forEachMapEntry(r, () -> members.put(readCredential(r), r.readUInt()));
      threshold = readUnitInterval(r);
    }

    // idx 2..5: constitution, curPParams, prevPParams, futurePParams — skipped to reach the pulser.
    for (int i = 2; i <= 5; i++) {
      r.skipValue();
    }
    // idx 6: dRepPulsingState = [PulsingSnapshot, RatifyState]; PulsingSnapshot = [psProposals,
    // psDRepDistr, psDRepState, psPoolDistr]. Read the three distributions; skip psProposals (we
    // already have the live proposals from idx 0) and the trailing RatifyState.
    r.readArrayHeader(); // dRepPulsingState (2 elements)
    r.readArrayHeader(); // PulsingSnapshot (4 elements)
    r.skipValue(); // psProposals
    Map<DRep, Long> dRepDistr = new LinkedHashMap<>();
    StrictCborReader.forEachMapEntry(r, () -> dRepDistr.put(decodeDRepKey(r), r.readUInt()));
    Map<Credential, Long> dRepExpiry = new LinkedHashMap<>();
    StrictCborReader.forEachMapEntry(
        r, () -> dRepExpiry.put(readCredential(r), decodeDRepStateExpiry(r)));
    Map<Credential, Long> poolStakes = new LinkedHashMap<>();
    StrictCborReader.forEachMapEntry(
        r,
        () ->
            poolStakes.put(
                Credential.keyHash(CborSegments.bytes(r.readByteString())), r.readUInt()));
    // (RatifyState — dRepPulsingState's 2nd element — is not read; its inputs we recompute.)

    return new SnapshotGovState(
        GovState.seeded(tabled, votes),
        members,
        threshold,
        expiresAfter,
        roots,
        new DRepStakeDistribution(dRepDistr),
        dRepExpiry,
        poolStakes,
        committeePresent == 1);
  }

  /**
   * The pulser's {@code psProposals}: the proposals and votes frozen at the boundary into the
   * snapshot's epoch. RATIFY at the next boundary consumes this set, not idx 0. Idx 0 is a superset
   * — it also holds proposals and votes added during the snapshot epoch, which upstream does not
   * enact until the boundary after that ({@code Epoch.hs} at {@code a8202cd7f3}, the comment above
   * {@code proposalsApplyEnactment}).
   */
  public static GovState decodePulsingProposals(byte[] rawConwayGovState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    r.readArrayHeader(); // ConwayGovState
    r.skipValue(); // idx 0: live proposals (the superset)
    r.skipValue(); // idx 1: committee
    for (int i = 2; i <= 5; i++) {
      r.skipValue(); // constitution, cur/prev/future pparams
    }
    r.readArrayHeader(); // DRComplete = [PulsingSnapshot, RatifyState]
    r.readArrayHeader(); // PulsingSnapshot = [psProposals, psDRepDistr, psDRepState, psPoolDistr]
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    Map<GovActionId, Map<Voter, Vote>> votes = new LinkedHashMap<>();
    Map<GovActionId, Long> ignoredExpiry = new LinkedHashMap<>();
    forEachItem(r, () -> decodeGovActionState(r, tabled, votes, ignoredExpiry));
    return GovState.seeded(tabled, votes);
  }

  /**
   * The snapshot pulser's forced answer. {@code EncCBOR DRepPulsingState} at cardano-ledger {@code
   * a8202cd7f3} writes {@code DRComplete} (snapshot, {@code RatifyState}), and {@code RatifyState}
   * is {@code [EnactState, rsEnacted, rsExpired, rsDelayed]} ({@code
   * Governance/Internal.hs:664-671}). {@code rsEnactState.ensCurPParams} is the protocol parameters
   * after those enactments; {@code rsEnacted} / {@code rsExpired} are the actions the boundary into
   * the next epoch removes. The one-shot applies this record. It does not re-tally.
   */
  public record DecodedRatifyState(
      byte[] curPParams,
      long treasury,
      GovRelation prevGovActionIds,
      List<GovActionId> enacted,
      List<GovActionId> expired,
      boolean delayed) {

    public DecodedRatifyState {
      curPParams = curPParams.clone();
      enacted = List.copyOf(enacted);
      expired = List.copyOf(expired);
    }

    @Override
    public byte[] curPParams() {
      return curPParams.clone();
    }
  }

  /**
   * As {@link #decodeRatifyState}, for the snapshot seed (ZD38): {@code null} only when the
   * snapshot states, in so many words, that it carries no RatifyState, i.e. a hand-built test
   * snapshot whose {@code ConwayGovState[6]} is CBOR null, or whose {@code DRComplete} holds CBOR
   * null (or an empty array) in the RatifyState position. Any other shape, a truncated array, a
   * wrong field type or a short roots list included, throws. Seeding without the verdict makes the
   * first post-snapshot boundary re-tally against live inputs and diverge from the chain (LED12-1),
   * so a malformed RatifyState must fail the seed rather than fall back to that silently.
   *
   * @throws RuntimeException when the RatifyState is present and not decodable
   */
  public static DecodedRatifyState decodeRatifyStateIfPresent(byte[] rawConwayGovState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    r.readArrayHeader(); // ConwayGovState
    for (int i = 0; i < 6; i++) {
      r.skipValue(); // proposals .. futurePParams
    }
    if (r.peekMajorType() == 7) {
      r.readNull(); // throws unless it is CBOR null
      return null;
    }
    r.readArrayHeader(); // DRComplete = [PulsingSnapshot, RatifyState]
    r.skipValue(); // PulsingSnapshot
    if (r.peekMajorType() == 7) {
      r.readNull();
      return null;
    }
    if (r.peekMajorType() == 4) {
      MemorySegment all = MemorySegment.ofArray(rawConwayGovState);
      if (new CborReader(all, r.position(), all.byteSize()).readArrayHeader() == 0) {
        return null;
      }
    }
    return decodeRatifyState(rawConwayGovState);
  }

  /**
   * @throws RuntimeException when the pulser is not a decodable {@code DRComplete} RatifyState
   */
  public static DecodedRatifyState decodeRatifyState(byte[] rawConwayGovState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    r.readArrayHeader(); // ConwayGovState
    for (int i = 0; i < 6; i++) {
      r.skipValue(); // proposals .. futurePParams
    }
    r.readArrayHeader(); // DRComplete = [PulsingSnapshot, RatifyState]
    r.skipValue(); // PulsingSnapshot
    if (r.readArrayHeader() < 4) {
      throw new IllegalArgumentException(
          "RatifyState shorter than [enact, enacted, expired, delayed]");
    }
    r.readArrayHeader(); // EnactState
    r.skipValue(); // ensCommittee
    r.skipValue(); // ensConstitution
    byte[] curPParams = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    r.skipValue(); // ensPrevPParams
    long treasury = r.readUInt();
    r.skipValue(); // ensWithdrawals
    List<Optional<GovActionId>> roots = decodeRoots(r);
    if (roots.size() < 4) {
      throw new IllegalArgumentException("ensPrevGovActionIds shorter than 4");
    }
    GovRelation relation = new GovRelation(roots.get(2), roots.get(3), roots.get(1), roots.get(0));
    Map<GovActionId, ProposalProcedure> enactedTabled = new LinkedHashMap<>();
    Map<GovActionId, Map<Voter, Vote>> enactedVotes = new LinkedHashMap<>();
    Map<GovActionId, Long> enactedExpiry = new LinkedHashMap<>();
    forEachItem(r, () -> decodeGovActionState(r, enactedTabled, enactedVotes, enactedExpiry));
    List<GovActionId> expired = new ArrayList<>();
    forEachItem(r, () -> expired.add(decodeGovActionId(r)));
    boolean delayed = r.readBool();
    return new DecodedRatifyState(
        curPParams, treasury, relation, List.copyOf(enactedTabled.keySet()), expired, delayed);
  }

  /**
   * The <b>verbatim</b> ordered {@code GovActionState} CBOR of each tabled proposal from the
   * snapshot's {@code ConwayGovState} proposals omap ({@code proposals = [roots, omap]}) — so the
   * N2C {@code GetProposals} (31) reply re-emits them <em>byte-identically</em> to a stock
   * cardano-node. cardano-ledger's {@code GetProposals} returns {@code proposalsActions =
   * OMap.toStrictSeq omap}, i.e. <em>all</em> tabled {@code GovActionState}s in proposal
   * (insertion) order; the snapshot's omap is exactly that sequence. Each element is captured raw
   * (a 7-field {@code [gasId, gasCommitteeVotes, gasDRepVotes, gasStakePoolVotes,
   * gasProposalProcedure, gasProposedIn, gasExpiresAfter]} array), so even the two fields bean does
   * not otherwise track ({@code gasProposedIn}/{@code gasExpiresAfter}) round-trip exactly.
   *
   * <p><b>Scope.</b> This captures the proposals present <em>at the snapshot point</em> verbatim. A
   * proposal tabled by a <em>followed</em> block after the snapshot is not captured here — it is
   * re-serialised byte-exactly from the meta the live {@code GovState} fold now records ({@code
   * gasProposedIn}/{@code gasExpiresAfter} + the verbatim procedure; see {@link
   * GovState.ProposalMeta}), appended after these in {@code proposalsActions} order — so the full
   * local-state-query reply is byte-exact.
   */
  public static Map<GovActionId, byte[]> loadProposalGovActionStatesRaw(byte[] rawConwayGovState) {
    return loadGovActionStatesRawAt(rawConwayGovState, false);
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): the snapshot pulser's {@code psProposals} items verbatim (the
   * boundary-frozen proposal set the {@code PulsingSnapshot} carries), keyed by gasId in pulser
   * order. Same capture as {@link #loadProposalGovActionStatesRaw}, but from {@code
   * dRepPulsingState[0][0]} instead of the live proposals omap.
   */
  public static Map<GovActionId, byte[]> loadPulsingSnapshotProposalsRaw(byte[] rawConwayGovState) {
    return loadGovActionStatesRawAt(rawConwayGovState, true);
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): the snapshot {@code RatifyState}'s {@code rsEnacted} proposal items
   * verbatim, in order — what the epoch state's {@code RatifyState} re-emits. The existing {@link
   * #decodeRatifyState} keeps only the enacted ids (all the seed needs); the splice needs the
   * items.
   */
  public static List<byte[]> decodeRatifyEnactedItems(byte[] rawConwayGovState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    r.readArrayHeader(); // ConwayGovState
    for (int i = 0; i < 6; i++) {
      r.skipValue(); // proposals .. futurePParams
    }
    r.readArrayHeader(); // DRComplete = [PulsingSnapshot, RatifyState]
    r.skipValue(); // PulsingSnapshot
    if (r.readArrayHeader() < 4) {
      throw new IllegalArgumentException(
          "RatifyState shorter than [enact, enacted, expired, delayed]");
    }
    // EnactState = [committee, constitution, curPParams, prevPParams, treasury, withdrawals,
    // prevGovActionIds]: 7 fields.
    if (r.readArrayHeader() != 7) {
      throw new IllegalArgumentException("EnactState is not a seven-element array");
    }
    for (int i = 0; i < 7; i++) {
      r.skipValue();
    }
    List<byte[]> out = new ArrayList<>();
    forEachItem(r, () -> out.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE)));
    return out;
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): the snapshot {@code RatifyState}'s {@code rsEnactState} fields the
   * epoch state's {@code RatifyState} re-emits verbatim (cardano-ledger {@code Governance/Internal.hs:664-672}
   * {@code RatifyState = [enactState, enacted, expired, delayed]}, {@code EnactState} the
   * 7-field {@code [committee, constitution, curPParams, prevPParams, treasury, withdrawals,
   * prevGovActionIds]}). The existing {@link DecodedRatifyState} keeps only the seed's fields
   * (curPParams, treasury, relation, enacted ids, expired, delayed); this captures the rest.
   *
   * @param committeeThresholdNum the committee quorum numerator (0 and denominator 1 when no
   *     committee is in force)
   */
  public record EnactStateFields(
      boolean committeePresent,
      Map<Credential, Long> committeeMembers,
      long committeeThresholdNum,
      long committeeThresholdDen,
      byte[] constitutionAnchor,
      byte[] guardrailsOrNull,
      byte[] prevPParams,
      Map<Credential, Long> withdrawals) {
    public EnactStateFields {
      committeeMembers = Map.copyOf(committeeMembers);
      constitutionAnchor = constitutionAnchor.clone();
      guardrailsOrNull = guardrailsOrNull == null ? null : guardrailsOrNull.clone();
      prevPParams = prevPParams.clone();
      withdrawals = Map.copyOf(withdrawals);
    }
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): decode the snapshot {@code RatifyState}'s {@code rsEnactState}
   * committee, constitution, previous pparams and withdrawals (see {@link EnactStateFields}).
   * Served verbatim while the tip is in the snapshot's epoch (no ENACT runs mid-epoch); past
   * that epoch the splice refuses.
   */
  public static EnactStateFields decodeRatifyEnactFields(byte[] rawConwayGovState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    r.readArrayHeader(); // ConwayGovState
    for (int i = 0; i < 6; i++) {
      r.skipValue(); // proposals .. futurePParams
    }
    r.readArrayHeader(); // DRComplete = [PulsingSnapshot, RatifyState]
    r.skipValue(); // PulsingSnapshot
    if (r.readArrayHeader() < 4) {
      throw new IllegalArgumentException(
          "RatifyState shorter than [enact, enacted, expired, delayed]");
    }
    // EnactState = [committee, constitution, curPParams, prevPParams, treasury, withdrawals,
    // prevGovActionIds].
    if (r.readArrayHeader() != 7) {
      throw new IllegalArgumentException("EnactState is not a seven-element array");
    }
    // idx 0: committee = StrictMaybe [members, threshold].
    boolean committeePresent;
    Map<Credential, Long> members = new LinkedHashMap<>();
    long thresholdNum = 0;
    long thresholdDen = 1;
    if (r.readArrayHeader() == 0) {
      committeePresent = false;
    } else {
      committeePresent = true;
      r.readArrayHeader(); // Committee = [members, threshold]
      StrictCborReader.forEachMapEntry(r, () -> members.put(readCredential(r), r.readUInt()));
      Ratio threshold = readUnitInterval(r);
      thresholdNum = threshold.numerator().longValueExact();
      thresholdDen = threshold.denominator().longValueExact();
    }
    // idx 1: constitution = [anchor, guardrails | null].
    if (r.readArrayHeader() != 2) {
      throw new IllegalArgumentException("EnactState constitution is not a two-element array");
    }
    byte[] anchor = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] guardrailsOrNull;
    if (r.peekMajorType() == 7) {
      r.readNull();
      guardrailsOrNull = null;
    } else {
      guardrailsOrNull = CborSegments.bytes(r.readByteString());
    }
    r.skipValue(); // idx 2: curPParams (DecodedRatifyState carries it)
    byte[] prevPParams = r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // idx 3
    r.skipValue(); // idx 4: treasury (DecodedRatifyState carries it)
    // idx 5: withdrawals = {credential => coin}.
    Map<Credential, Long> withdrawals = new LinkedHashMap<>();
    StrictCborReader.forEachMapEntry(r, () -> withdrawals.put(readCredential(r), r.readUInt()));
    r.skipValue(); // idx 6: prevGovActionIds (DecodedRatifyState carries the relation)
    return new EnactStateFields(
        committeePresent,
        members,
        thresholdNum,
        thresholdDen,
        anchor,
        guardrailsOrNull,
        prevPParams,
        withdrawals);
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): the snapshot's {@code FuturePParams} (ConwayGovState idx 5, upstream
   * {@code State/Governance.hs:150-155}): {@code [0]} no update, {@code [1, pparams]} a definite
   * update, {@code [2, maybePparams]} a potential one (the inner maybe is the default {@code
   * 80}/{@code 81} instance).
   *
   * @param pparamsOrNull the verbatim pparams blob for a definite update or a potential {@code
   *     Just}, null for no update or a potential {@code Nothing}
   */
  public record SnapshotFuturePParams(boolean noUpdate, boolean definite, byte[] pparamsOrNull) {
    public SnapshotFuturePParams {
      pparamsOrNull = pparamsOrNull == null ? null : pparamsOrNull.clone();
    }

    @Override
    public byte[] pparamsOrNull() {
      return pparamsOrNull == null ? null : pparamsOrNull.clone();
    }
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): decode the snapshot's {@code FuturePParams} (ConwayGovState idx 5).
   * The splice serves it verbatim while the tip is in the snapshot's epoch (nothing re-runs {@code
   * predictFuturePParams} mid-epoch); past that epoch the splice refuses.
   */
  public static SnapshotFuturePParams decodeFuturePParams(byte[] rawConwayGovState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    if (r.readArrayHeader() < 6) {
      throw new IllegalArgumentException("ConwayGovState has no futurePParams field");
    }
    for (int i = 0; i < 5; i++) {
      r.skipValue(); // proposals, committee, constitution, curPParams, prevPParams
    }
    long n = r.readArrayHeader();
    if (n != 1 && n != 2) {
      throw new IllegalArgumentException("FuturePParams is not [tag] or [tag, value]: " + n);
    }
    if (n == 1) {
      // NoUpdate is the bare tag array [0]; anything else in a 1-array is malformed.
      if (r.readUInt() != 0) {
        throw new IllegalArgumentException("FuturePParams 1-array without the NoUpdate tag");
      }
      return new SnapshotFuturePParams(true, false, null);
    }
    long tag = r.readUInt();
    if (tag == 1) {
      return new SnapshotFuturePParams(
          false, true, r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    if (tag == 2) {
      // The candidate rides the default StrictMaybe instance (absent = 80, present = 81 + blob).
      if (r.readArrayHeader() == 0) {
        return new SnapshotFuturePParams(false, false, null);
      }
      return new SnapshotFuturePParams(
          false, false, r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    throw new IllegalArgumentException("FuturePParams has an unknown tag: " + tag);
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): the snapshot pulser's {@code psDRepState} entries verbatim, keyed by
   * DRep credential in pulser order — the boundary-frozen DRep states the epoch state's {@code
   * PulsingSnapshot} re-emits. Each value is the raw 4-field {@code DRepState =
   * [drepExpiry, drepAnchor, drepDeposit, drepDelegs]} item (upstream {@code DRep.hs}), so the
   * splice re-emits them without re-encoding.
   */
  /**
   * DEBUG-EPOCHSTATE (tag 8): one boundary-frozen {@code DRepState} parsed into its fields (see
   * {@link #decodePulsingDRepStates} for the source).
   *
   * @param anchorOrNull the verbatim anchor item bytes, or null for {@code SNothing}
   */
  public record PulsingDRepState(
      long expiry, byte[] anchorOrNull, long deposit, java.util.List<Credential> delegators) {
    public PulsingDRepState {
      anchorOrNull = anchorOrNull == null ? null : anchorOrNull.clone();
      delegators = List.copyOf(delegators);
    }

    @Override
    public byte[] anchorOrNull() {
      return anchorOrNull == null ? null : anchorOrNull.clone();
    }
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): parse the {@link #decodePulsingDRepStates} entries into {@code
   * DRepState} fields. The delegator set rides script-first in the splice (the encoder sorts
   * again, so any order decodes equivalently).
   */
  public static Map<Credential, PulsingDRepState> decodePulsingDRepStateMap(
      byte[] rawConwayGovState) {
    Map<Credential, PulsingDRepState> out = new LinkedHashMap<>();
    decodePulsingDRepStates(rawConwayGovState)
        .forEach(
            (drep, raw) -> {
              CborReader r = new CborReader(MemorySegment.ofArray(raw));
              long n = r.readArrayHeader();
              if (n != 4) {
                throw new IllegalArgumentException("DRepState is not a four-element array: " + n);
              }
              long expiry = r.readUInt();
              // The anchor rides the default StrictMaybe instance (absent = 80, present = 81 +
              // the item).
              byte[] anchorOrNull;
              if (r.readArrayHeader() == 0) {
                anchorOrNull = null;
              } else {
                anchorOrNull = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
              }
              long deposit = r.readUInt();
              java.util.List<Credential> delegators = new java.util.ArrayList<>();
              // The delegator set rides the tag-258 set instance (like every CBOR Set on the
              // wire); the file-local forEachItem unwraps it.
              forEachItem(r, () -> delegators.add(readCredential(r)));
              out.put(drep, new PulsingDRepState(expiry, anchorOrNull, deposit, delegators));
            });
    return out;
  }

  public static Map<Credential, byte[]> decodePulsingDRepStates(byte[] rawConwayGovState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    r.readArrayHeader(); // ConwayGovState = 7-element array
    for (int i = 0; i <= 5; i++) {
      r.skipValue(); // proposals, committee, constitution, cur/prev/future pparams
    }
    r.readArrayHeader(); // dRepPulsingState = [PulsingSnapshot, RatifyState]
    r.readArrayHeader(); // PulsingSnapshot = [psProposals, psDRepDistr, psDRepState, psPoolDistr]
    r.skipValue(); // psProposals
    r.skipValue(); // psDRepDistr
    Map<Credential, byte[]> out = new LinkedHashMap<>();
    StrictCborReader.forEachMapEntry(
        r,
        () ->
            out.put(
                readCredential(r), r.readRawItem().toArray(ValueLayout.JAVA_BYTE)));
    return out;
  }

  private static Map<GovActionId, byte[]> loadGovActionStatesRawAt(
      byte[] rawConwayGovState, boolean pulser) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    r.readArrayHeader(); // ConwayGovState = 7-element array
    if (pulser) {
      for (int i = 0; i <= 5; i++) {
        r.skipValue(); // proposals, committee, constitution, cur/prev/future pparams
      }
      r.readArrayHeader(); // dRepPulsingState = [PulsingSnapshot, RatifyState]
      r.readArrayHeader(); // PulsingSnapshot = [psProposals, psDRepDistr, psDRepState, psPoolDistr]
    } else {
      r.readArrayHeader(); // proposals = [roots, omap]
      decodeRoots(r); // skip roots (consumes them; we only want the omap that follows)
    }
    // Insertion-ordered (LinkedHashMap) so the served Seq preserves proposalsActions order; keyed
    // by
    // gasId so a caller can drop a proposal the live fold has since enacted/expired.
    Map<GovActionId, byte[]> out = new LinkedHashMap<>();
    forEachItem(
        r,
        () -> {
          byte[] raw = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
          // gasId is the first element of the GovActionState array — decode just that for the key.
          CborReader gr = new CborReader(MemorySegment.ofArray(raw));
          gr.readArrayHeader(); // GovActionState 7-array
          out.put(decodeGovActionId(gr), raw);
        });
    return out;
  }

  /**
   * WS80: the {@code GovActionState} CBOR of each proposal in the snapshot's DRep pulser ({@code
   * dRepPulsingState = [PulsingSnapshot, RatifyState]}, {@code PulsingSnapshot = [psProposals,
   * …]}), keyed by gasId in pulser order — what a stock node's {@code GetProposals} serves at the
   * snapshot point (cardano-ledger {@code a8202cd7f3} {@code
   * libs/cardano-ledger-api/src/Cardano/Ledger/Api/State/Query.hs:417-432}). They are the proposals
   * and votes at the boundary into the snapshot's epoch; {@link #loadProposalGovActionStatesRaw}
   * has the live ones.
   */
  public static Map<GovActionId, byte[]> loadPulserGovActionStatesRaw(byte[] rawConwayGovState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    r.readArrayHeader(); // ConwayGovState = 7-element array
    for (int i = 0; i <= 5; i++) {
      r.skipValue(); // proposals, committee, constitution, cur/prev/future pparams
    }
    r.readArrayHeader(); // dRepPulsingState = [PulsingSnapshot, RatifyState]
    r.readArrayHeader(); // PulsingSnapshot = [psProposals, psDRepDistr, psDRepState, psPoolDistr]
    Map<GovActionId, byte[]> out = new LinkedHashMap<>();
    forEachItem(
        r,
        () -> {
          byte[] raw = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
          CborReader gr = new CborReader(MemorySegment.ofArray(raw));
          gr.readArrayHeader(); // GovActionState 7-array
          out.put(decodeGovActionId(gr), raw);
        });
    return out;
  }

  /**
   * {@code DRep} stake-distribution key: {@code [0,kh]} / {@code [1,sh]} (credentialed) / {@code
   * [2]} (always-abstain) / {@code [3]} (always-no-confidence) — upstream {@code EncCBOR DRep}
   * (cardano-ledger {@code DRep.hs}), the same wire as {@link DelegationCerts}'s certificate DReps.
   */
  private static DRep decodeDRepKey(CborReader r) {
    long n = r.readArrayHeader();
    int tag = new StrictCborReader(r).readSmallTag(3); // D-REFTYPE: decodeRecordSum over 0..3
    DRep drep =
        switch (tag) {
          case 0 ->
              new DRep.Credentialed(Credential.keyHash(CborSegments.bytes(r.readByteString())));
          case 1 ->
              new DRep.Credentialed(Credential.scriptHash(CborSegments.bytes(r.readByteString())));
          case 2 -> new DRep.Abstain();
          case 3 -> new DRep.NoConfidence();
          default -> throw new IllegalStateException("unknown drep tag " + tag);
        };
    int read = (tag == 0 || tag == 1) ? 2 : 1;
    for (long i = read; i < n; i++) {
      r.skipValue();
    }
    return drep;
  }

  /**
   * Read a {@code DRepState = [drepExpiry, drepAnchor, drepDeposit, drepDelegs]} (upstream {@code
   * DRep.hs}), returning its {@code drepExpiry} (field 0, the only field the tally needs) and
   * skipping the rest.
   */
  private static long decodeDRepStateExpiry(CborReader r) {
    long n = r.readArrayHeader();
    long expiry = r.readUInt(); // field 0: drepExpiry
    for (long i = 1; i < n; i++) {
      r.skipValue(); // drepAnchor, drepDeposit, drepDelegs
    }
    return expiry;
  }

  /** roots = a 4-element array of {@code StrictMaybe GovActionId} (the GovRelation chain). */
  private static List<Optional<GovActionId>> decodeRoots(CborReader r) {
    long n = r.readArrayHeader();
    if (n < 0) {
      throw new IllegalStateException("GovRelation roots must be a definite-length array");
    }
    List<Optional<GovActionId>> roots = new ArrayList<>((int) Math.min(n, 1024L));
    for (long i = 0; i < n; i++) {
      roots.add(decodeStrictMaybeGovActionId(r));
    }
    return roots;
  }

  private static Optional<GovActionId> decodeStrictMaybeGovActionId(CborReader r) {
    long present = r.readArrayHeader(); // [] = SNothing, [x] = SJust
    if (present == 0) {
      return Optional.empty();
    }
    return Optional.of(decodeGovActionId(r));
  }

  private static void decodeGovActionState(
      CborReader r,
      Map<GovActionId, ProposalProcedure> tabled,
      Map<GovActionId, Map<Voter, Vote>> votes,
      Map<GovActionId, Long> expiresAfter) {
    r.readArrayHeader(); // GovActionState = 7-element array
    GovActionId id = decodeGovActionId(r); // gasId
    Map<Voter, Vote> perVoter = new LinkedHashMap<>();
    decodeCredentialVotes(r, perVoter, true); // gasCommitteeVotes (hot credential)
    decodeCredentialVotes(r, perVoter, false); // gasDRepVotes (drep credential)
    decodePoolVotes(r, perVoter); // gasStakePoolVotes (bare key-hash)
    ProposalProcedure procedure = Governance.decodeProposalProcedure(r); // gasProposalProcedure
    r.readUInt(); // gasProposedIn
    long expiry = r.readUInt(); // gasExpiresAfter
    tabled.put(id, procedure);
    votes.put(id, perVoter);
    expiresAfter.put(id, expiry);
  }

  /**
   * {@code {credential => vote}} → voters, tagging the role committee-hot vs DRep, key vs script.
   */
  private static void decodeCredentialVotes(CborReader r, Map<Voter, Vote> out, boolean committee) {
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          Credential cred = readCredential(r);
          Vote vote = Vote.of(r.readUInt());
          Role role =
              committee
                  ? (cred.isScript() ? Role.CC_HOT_SCRIPT : Role.CC_HOT_KEY)
                  : (cred.isScript() ? Role.DREP_SCRIPT : Role.DREP_KEY);
          out.put(new Voter(role, cred.hash()), vote);
        });
  }

  /** {@code {pool_keyhash => vote}} → POOL_KEY voters (pool votes use a bare 28-byte key-hash). */
  private static void decodePoolVotes(CborReader r, Map<Voter, Vote> out) {
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          byte[] poolKeyHash = CborSegments.bytes(r.readByteString());
          Vote vote = Vote.of(r.readUInt());
          out.put(new Voter(Role.POOL_KEY, poolKeyHash), vote);
        });
  }

  /** {@code gov_action_id = [transaction_id, index]}. */
  private static GovActionId decodeGovActionId(CborReader r) {
    r.readArrayHeader();
    byte[] txId = CborSegments.bytes(r.readByteString());
    int index = new StrictCborReader(r).readWord32();
    return new GovActionId(txId, index);
  }

  /** {@code unit_interval = #6.30([numerator, denominator])}. */
  private static Ratio readUnitInterval(CborReader r) {
    return ConwayCbor.readRational(r); // optional tag 30, arity 2, no zero denominator
  }

  /**
   * Decode the constitutional-committee <b>hot-credential authorisations</b> from the {@code
   * CertState} {@code VState} ({@link SnapshotLoader#rawVState}): cold credential → its active hot
   * credential, or {@link Optional#empty()} if the member has resigned (so no hot credential
   * currently counts). {@code VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]} (verified
   * vs cardano-ledger {@code CertState.hs}/{@code VState.hs} master); {@code vsCommitteeState}
   * (index 1) is the {@code CommitteeState} newtype = {@code {coldCredential =>
   * CommitteeAuthorization}}, where {@code CommitteeAuthorization} is {@code [0, hotCredential]}
   * (authorised) or {@code [1, anchor/nil]} (resigned).
   *
   * <p>Cold members not present in the map have authorised no hot credential; together with the
   * resigned members they are absent/empty here, and {@link #buildInputs} treats both as
   * non-counting (matching upstream {@code committeeAcceptedRatio}: a member with no hot credential
   * or that has resigned is ignored).
   */
  public static Map<Credential, Optional<Credential>> decodeCommitteeAuthorizations(
      byte[] rawVState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawVState));
    r.readArrayHeader(); // VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]
    r.skipValue(); // vsDReps
    Map<Credential, Optional<Credential>> auths = new LinkedHashMap<>();
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          Credential cold = readCredential(r);
          r.readArrayHeader(); // CommitteeAuthorization = [tag, payload]
          long tag = r.readUInt();
          if (tag == 0) { // CommitteeHotCredential hotCredential
            auths.put(cold, Optional.of(readCredential(r)));
          } else { // CommitteeMemberResigned (anchor/nil) — no active hot credential
            r.skipValue();
            auths.put(cold, Optional.empty());
          }
        });
    return auths;
  }

  /**
   * DEBUG-EPOCHSTATE gate 2: each resigned committee cold credential's verbatim anchor item bytes
   * from the bootstrap snapshot's {@code VState} (upstream {@code CommitteeState} newtype =
   * {@code {coldCredential => CommitteeAuthorization}}, where {@code CommitteeAuthorization} is
   * {@code [0, hotCredential]} (authorised) or {@code [1, anchor/nil]} (resigned); cardano-ledger
   * a8202cd7f3, {@code Conway/Rules/GovCert.hs:273-277}). A resigned entry with a {@code null}
   * anchor ({@code SNothing}) contributes no entry — absent key, same as the fold. Authorised
   * entries contribute nothing.
   */
  public static Map<Credential, byte[]> decodeCommitteeResignationAnchors(byte[] rawVState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawVState));
    r.readArrayHeader(); // VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]
    r.skipValue(); // vsDReps
    Map<Credential, byte[]> out = new LinkedHashMap<>();
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          Credential cold = readCredential(r);
          r.readArrayHeader(); // CommitteeAuthorization = [tag, payload]
          long tag = r.readUInt();
          if (tag == 0) { // CommitteeHotCredential hotCredential
            r.skipValue();
          } else { // CommitteeMemberResigned anchor: StrictMaybe, 80 = none, 81 + item
            long anchorLen = r.readArrayHeader();
            if (anchorLen == 1) {
              out.put(cold, CborSegments.bytes(r.readRawItem()));
            } else {
              for (long i = 0; i < anchorLen; i++) {
                r.skipValue(); // tolerant: unexpected shape carries no anchor
              }
            }
          }
        });
    return out;
  }

  /**
   * L-RATFRZ: the DRep credentials registered in a snapshot's {@code VState} ({@code vsDReps}'s
   * keys) — the CURRENT registrations at the snapshot point, which the live vote-delegation fold
   * continues from. (The pulser's {@code psDRepState} is the same map frozen a boundary earlier.)
   */
  public static Map<Credential, Long> decodeDRepDeposits(byte[] rawVState) {
    // L-REFUND-DREPSEED: each registered DRep -> its recorded deposit, DRepState field 2 of the
    // snapshot's VState (DRepState = [drepExpiry, drepAnchor, drepDeposit, drepDelegs], upstream
    // DRep.hs EncCBOR DRepState; the deposit is a CompactForm Coin, a uint on the wire).
    CborReader r = new CborReader(MemorySegment.ofArray(rawVState));
    r.readArrayHeader(); // VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]
    Map<Credential, Long> out = new LinkedHashMap<>();
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          Credential drep = readCredential(r);
          long n = r.readArrayHeader(); // DRepState
          if (n < 3) {
            // NDC-C7: a pre-v9 checkpoint's DRepState has no deposit field (only drepExpiry and
            // drepAnchor). The DRep is still registered — seed DEPOSIT_UNKNOWN so
            // isDRepRegistered holds while drepDeposit stays empty (fall back, never reject).
            for (long i = 0; i < n; i++) {
              r.skipValue();
            }
            out.put(drep, CertState.DEPOSIT_UNKNOWN);
            return;
          }
          r.skipValue(); // drepExpiry
          r.skipValue(); // drepAnchor
          out.put(drep, r.readUInt()); // drepDeposit
          for (long i = 3; i < n; i++) {
            r.skipValue(); // drepDelegs
          }
        });
    return out;
  }

  /**
   * DEBUG-EPOCHSTATE gate 1: each registered DRep's verbatim anchor item bytes from the
   * bootstrap snapshot's {@code VState} (upstream {@code DRep.hs}: {@code DRepState =
   * [drepExpiry, drepAnchor, drepDeposit, drepDelegs]}). A {@code null} anchor ({@code
   * SNothing}) contributes no entry — absent key, same as the fold. A short DRepState (fewer
   * than 2 fields) carries no anchor information and contributes nothing.
   */
  public static Map<Credential, byte[]> decodeDRepAnchors(byte[] rawVState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawVState));
    r.readArrayHeader(); // VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]
    Map<Credential, byte[]> out = new LinkedHashMap<>();
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          Credential drep = readCredential(r);
          long n = r.readArrayHeader(); // DRepState
          if (n < 2) {
            for (long i = 0; i < n; i++) {
              r.skipValue();
            }
            return;
          }
          r.skipValue(); // drepExpiry
          // drepAnchor is a StrictMaybe under the default instance (EncCBOR.hs:313-314): SNothing
          // = 80 (empty list), SJust anchor = 81 + the [url, dataHash] item.
          long anchorLen = r.readArrayHeader();
          if (anchorLen == 1) {
            out.put(drep, CborSegments.bytes(r.readRawItem()));
          } else {
            for (long i = 0; i < anchorLen; i++) {
              r.skipValue(); // tolerant: unexpected shape carries no anchor
            }
          }
          for (long i = 2; i < n; i++) {
            r.skipValue(); // drepDeposit, drepDelegs
          }
        });
    return out;
  }

  /**
   * WS11: {@code drepDelegs} (DRepState field 3) — credentialed DRep → stake credentials. A short
   * DRepState (no delegator field) contributes an empty set, which callers must not read as "nobody
   * delegates".
   */
  public static Map<Credential, java.util.Set<Credential>> decodeDRepDelegators(byte[] rawVState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawVState));
    r.readArrayHeader();
    Map<Credential, java.util.Set<Credential>> out = new LinkedHashMap<>();
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          Credential drep = readCredential(r);
          long n = r.readArrayHeader();
          if (n < 4) {
            for (long i = 0; i < n; i++) {
              r.skipValue();
            }
            return;
          }
          r.skipValue(); // expiry
          r.skipValue(); // anchor
          r.skipValue(); // deposit
          java.util.Set<Credential> members = new java.util.LinkedHashSet<>();
          ConwayCbor.forEachSetItem(r, () -> members.add(readCredential(r)));
          for (long i = 4; i < n; i++) {
            r.skipValue();
          }
          out.put(drep, members);
        });
    return out;
  }

  /**
   * The live DRep expiries and the dormant-epoch counter of a snapshot's {@code VState}: field 0 of
   * every {@code DRepState} of {@code vsDReps} ({@code drepExpiry}) and {@code vsNumDormantEpochs}
   * (index 2). These are the CURRENT values at the snapshot point, which the governance fold
   * continues from; the pulser's {@code psDRepState} ({@link SnapshotGovState#dRepExpiry}) is the
   * same map frozen one boundary earlier and serves only the boundary after the snapshot.
   *
   * <p>RATIFY reads both through the DRep pulser (cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Governance.hs:504}, {@code Conway/Rules/Ratify.hs:267}); the fold rules are {@link
   * DRepActivity}'s.
   *
   * @throws RuntimeException when the {@code VState} does not have that shape
   */
  public static DRepActivity decodeDRepActivity(byte[] rawVState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawVState));
    long fields = r.readArrayHeader(); // VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]
    if (fields != 3) {
      throw new IllegalStateException("VState has " + fields + " fields, expected 3");
    }
    Map<Credential, Long> expiry = new LinkedHashMap<>();
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          Credential drep = readCredential(r);
          if (expiry.put(drep, decodeDRepStateExpiry(r)) != null) {
            throw new IllegalStateException("duplicate DRep in vsDReps");
          }
        });
    r.skipValue(); // vsCommitteeState
    return DRepActivity.of(expiry, r.readUInt());
  }

  public static java.util.Set<Credential> decodeRegisteredDReps(byte[] rawVState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawVState));
    r.readArrayHeader(); // VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]
    java.util.Set<Credential> out = new java.util.LinkedHashSet<>();
    StrictCborReader.forEachMapEntry(
        r,
        () -> {
          out.add(readCredential(r));
          r.skipValue(); // DRepState
        });
    return out;
  }

  /**
   * L-A4r-AHEAD: the raw {@code PParams} array that the boundary after the snapshot's epoch puts in
   * force, from {@code futurePParams} ({@code ConwayGovState} idx 5), or empty when that boundary
   * changes nothing and {@code curPParams} carries over.
   *
   * <p>Upstream decides this one epoch early. The pulser started at the boundary into the
   * snapshot's epoch E ratifies from state frozen there, and the boundary into E+1 sets {@code
   * cgsCurPParams} to {@code nextEpochPParams govState0} ({@code Conway/Rules/Epoch.hs}), which
   * reads this field.
   *
   * <p>{@code FuturePParams} encodes as a sum ({@code State/Governance.hs}): {@code [0]} no update,
   * {@code [1, pp]} a definite update, {@code [2, maybe pp]} a potential one, where {@code maybe}
   * is {@code []} or {@code [pp]}. Encoding forces the potential value, so it is the pulser's
   * result. It becomes definite at the first block in the last two stability windows of E ({@code
   * solidifyNextEpochPParams}); a potential update is taken as the result because a chain with no
   * block in those {@code 6k/f} slots violates chain growth.
   *
   * @throws IllegalArgumentException on an unknown sum tag or an indefinite-length container
   */
  /**
   * DEBUG-EPOCHSTATE gate 10 (R1): the previous-epoch protocol parameters, from {@code
   * ConwayGovState} idx 4 — the verbatim {@code PParams} array bytes (a bare array, not a sum like
   * {@code futurePParams}). Empty when the snapshot predates the field, carries fewer than 5
   * fields, or the field is null (a synthetic pre-Conway/minimal fixture): the caller then holds
   * no previous parameters, never a guess.
   */
  public static Optional<byte[]> decodePrevPParams(byte[] rawConwayGovState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    if (r.readArrayHeader() < 5) {
      return Optional.empty(); // no prevPParams field
    }
    for (int i = 0; i < 4; i++) {
      r.skipValue(); // proposals, committee, constitution, curPParams
    }
    if (r.peekMajorType() == 7) {
      r.readNull();
      return Optional.empty();
    }
    return Optional.of(CborSegments.bytes(r.readRawItem()));
  }

  public static Optional<byte[]> decodeNextEpochPParams(byte[] rawConwayGovState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    if (r.readArrayHeader() < 6) {
      throw new IllegalArgumentException("ConwayGovState has no futurePParams field");
    }
    for (int i = 0; i < 5; i++) {
      r.skipValue(); // proposals, committee, constitution, curPParams, prevPParams
    }
    long length = r.readArrayHeader();
    long tag = r.readUInt();
    if (tag == 0 && length == 1) {
      return Optional.empty(); // NoPParamsUpdate
    }
    if (tag == 1 && length == 2) {
      return Optional.of(r.readRawItem().toArray(ValueLayout.JAVA_BYTE)); // DefinitePParamsUpdate
    }
    if (tag == 2 && length == 2) {
      long present = r.readArrayHeader(); // PotentialPParamsUpdate (Maybe PParams)
      if (present == 0) {
        return Optional.empty();
      }
      if (present == 1) {
        return Optional.of(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
    }
    throw new IllegalArgumentException(
        "unexpected futurePParams encoding: tag " + tag + ", length " + length);
  }

  /**
   * The enacted constitution, from {@code ConwayGovState} idx 2: {@code Constitution = [anchor,
   * nullable scripthash]} (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:1040-1053}: the anchor
   * verbatim, then the {@code encodeNullStrictMaybe} hash — the hash's bytes, or null for none).
   *
   * @param anchor the constitution document anchor ({@code [anchor_url, anchor_data_hash]}) as its
   *     verbatim CBOR bytes, so a checkpoint can carry it without re-encoding it
   * @param guardrails the guardrails script hash; empty is the constitution having no guardrails
   *     script, not "unknown" — "unknown" is the sidecar carrying no constitution field at all (a
   *     payload that predates it), or a snapshot that cannot be read throwing below
   */
  public record Constitution(byte[] anchor, Optional<byte[]> guardrails) {
    public Constitution {
      anchor = anchor == null ? null : anchor.clone();
      guardrails =
          guardrails == null
              ? Optional.empty()
              : guardrails.map(hash -> hash == null ? null : hash.clone());
    }

    @Override
    public byte[] anchor() {
      return anchor == null ? null : anchor.clone();
    }

    @Override
    public Optional<byte[]> guardrails() {
      return guardrails.map(hash -> hash == null ? null : hash.clone());
    }
  }

  /**
   * Decode the enacted constitution in force, from {@code ConwayGovState} idx 2 (see {@link
   * Constitution}). The anchor is captured verbatim ({@link CborReader#readRawItem}), never
   * skipped: the pulser-freeze sidecar carries it beside the guardrails hash so a TRUST resume
   * restores the same constitution the chain enacted, without guessing it.
   *
   * @throws IllegalArgumentException on a gov state without a constitution or one that is not a
   *     two-element array
   */
  public static Constitution decodeConstitution(byte[] rawConwayGovState) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawConwayGovState));
    if (r.readArrayHeader() < 3) {
      throw new IllegalArgumentException("ConwayGovState has no constitution field");
    }
    r.skipValue(); // proposals
    r.skipValue(); // committee
    long length = r.readArrayHeader(); // Constitution
    if (length != 2) {
      throw new IllegalArgumentException("Constitution is not a two-element array: " + length);
    }
    byte[] anchor = r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // verbatim, never skipped
    Optional<byte[]> guardrails;
    if (r.peekMajorType() == 7) {
      r.readNull();
      guardrails = Optional.empty();
    } else {
      guardrails = Optional.of(CborSegments.bytes(r.readByteString()));
    }
    return new Constitution(anchor, guardrails);
  }

  /**
   * The guardrails script hash of the constitution in force, from {@code ConwayGovState} idx 2
   * (see {@link #decodeConstitution}). Empty is the constitution having no guardrails script, not
   * "unknown": a snapshot that cannot be read throws.
   *
   * @throws IllegalArgumentException on a gov state without a constitution or one that is not a
   *     two-element array
   */
  public static Optional<byte[]> decodeConstitutionGuardrails(byte[] rawConwayGovState) {
    return decodeConstitution(rawConwayGovState).guardrails();
  }

  /**
   * L-RATFRZ: each snapshot proposal's {@code gasProposedIn} — field 5 of the verbatim {@code
   * GovActionState} ({@link #loadProposalGovActionStatesRaw}).
   */
  public static Map<GovActionId, Long> decodeProposedIn(byte[] rawConwayGovState) {
    Map<GovActionId, Long> out = new LinkedHashMap<>();
    loadProposalGovActionStatesRaw(rawConwayGovState)
        .forEach(
            (id, raw) -> {
              CborReader g = new CborReader(MemorySegment.ofArray(raw));
              g.readArrayHeader(); // [gasId, cc votes, drep votes, spo votes, procedure, in, after]
              for (int i = 0; i < 5; i++) {
                g.skipValue();
              }
              out.put(id, g.readUInt());
            });
    return out;
  }

  /**
   * WS87: each snapshot-tabled proposal's full byte-exact {@link GovState.ProposalMeta} — {@code
   * gasProposedIn}/{@code gasExpiresAfter}/the verbatim {@code gasProposalProcedure} — the same
   * three fields {@link #decodeProposedIn} and {@link #loadProposalGovActionStatesRaw} individually
   * expose from the same verbatim {@code GovActionState}, combined so {@link
   * GovState#withProposalMeta} can attach them at boot. Closes the governance-checkpoint gap
   * (reports/WS82.md (d)): without this, a TRUST resume that does not re-read the snapshot's raw
   * bytes cannot serve a snapshot-tabled proposal's procedure in {@code GetProposals} at all.
   */
  public static Map<GovActionId, GovState.ProposalMeta> decodeProposalMeta(
      byte[] rawConwayGovState) {
    Map<GovActionId, GovState.ProposalMeta> out = new LinkedHashMap<>();
    loadProposalGovActionStatesRaw(rawConwayGovState)
        .forEach(
            (id, raw) -> {
              CborReader g = new CborReader(MemorySegment.ofArray(raw));
              g.readArrayHeader(); // [gasId, cc votes, drep votes, spo votes, procedure, in, after]
              for (int i = 0; i < 4; i++) {
                g.skipValue();
              }
              byte[] procedure = g.readRawItem().toArray(ValueLayout.JAVA_BYTE);
              long proposedIn = g.readUInt();
              long expiresAfter = g.readUInt();
              out.put(id, new GovState.ProposalMeta(proposedIn, expiresAfter, procedure));
            });
    return out;
  }

  /**
   * Assemble the per-epoch RATIFY inputs ({@link Inputs}) from the decoded snapshot seed + the
   * committee hot-credential authorisations + the epoch being entered — the bridge from the
   * snapshot decoders to {@link GovernanceEnactment#enactForEpoch}. Pure and unit/real-data
   * testable; the live {@link GovState} (seed folded with followed-block votes) is passed to {@code
   * enactForEpoch} separately.
   *
   * <ul>
   *   <li>DRep stake distribution + expiry come straight from the pulser snapshot; a credentialed
   *       DRep is expired iff {@code ratifyEpoch > drepExpiry} (upstream {@code dRepAcceptedRatio};
   *       an unknown credential is treated as expired/ignored, matching its {@code Nothing} case).
   *   <li>SPO stake is the per-pool active stake ({@code psPoolDistr}); the total active stake is
   *       its sum (upstream's {@code PoolDistr} total equals the sum of the per-pool stakes). Each
   *       pool's default vote comes from {@code poolDefaultVote} — upstream's {@code
   *       defaultStakePoolVote} ({@code Conway/Rules/Ratify.hs:216-224}): what the pool's
   *       reward-account DRep delegation falls back to when the pool does not vote. The 5-arg
   *       overload keeps {@code NO} for every pool — exact for a {@code HardForkInitiation} (where
   *       a non-voting pool always counts as No regardless of its delegation) and the conservative
   *       choice otherwise (it can only lower the SPO ratio, never wrongly accept an action).
   *   <li>The committee is active iff its term has not expired ({@code ratifyEpoch <= term}) and it
   *       holds a hot credential and has not resigned; the committee is "healthy" iff the count of
   *       such active members is at least {@code committeeMinSize} (upstream {@code
   *       votingCommitteeThresholdInternal}).
   *   <li>A proposal's expiry epoch comes from the seed; a proposal tabled after the snapshot (not
   *       in the seed map) is given a far-future expiry, so it merely carries forward rather than
   *       being wrongly expired.
   * </ul>
   */
  public static Inputs buildInputs(
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      long enteringEpoch,
      long committeeMinSize,
      long treasury) {
    return buildInputs(
        seed,
        committeeHotAuthorizations,
        pool -> VoteTally.DefaultVote.NO,
        enteringEpoch,
        committeeMinSize,
        treasury);
  }

  /**
   * As above, deriving each pool's default vote via {@code poolDefaultVote} (upstream {@code
   * defaultStakePoolVote}, {@code Conway/Rules/Ratify.hs:216-224}). A {@code null} vote for a pool
   * falls back to {@code NO}, so a resolver that knows only some pools is safe.
   */
  public static Inputs buildInputs(
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      Function<Credential, VoteTally.DefaultVote> poolDefaultVote,
      long enteringEpoch,
      long committeeMinSize,
      long treasury) {
    // BEAN-AR2-20260818-10: every comparison below is one of upstream's `reCurrentEpoch` rules, and
    // `reCurrentEpoch` is the epoch that just COMPLETED — one behind the boundary being entered.
    // The
    // RatifyEnv is supplied by a pulser created at the boundary INTO eNo with `dpCurrentEpoch =
    // epochNo` (Conway/Rules/Epoch.hs:372) and consumed one boundary later (DRepPulser.hs:404).
    // Both callers pass the entering epoch, so the correction belongs here — at the single point
    // all
    // three rules read — rather than at each call site, where one could be missed.
    // Entering epoch 0 has no completed epoch: nothing has expired yet, so the unsigned compare
    // must not see the wrapped -1 (2^64-1) as a ratify epoch that is past every expiry.
    final boolean noCompletedEpoch = enteringEpoch == 0;
    long ratifyEpoch = enteringEpoch - 1;
    Map<Credential, Long> dRepExpiry = seed.dRepExpiry();
    // ZD131 sibling: a DRep expiry is an EpochNo (Word64) too, compared as one
    // (`reCurrentEpoch > drepExpiry`, Conway/Rules/Ratify.hs:264-267). A DRep with no recorded
    // expiry is not registered and is left out of the ratio, as before.
    Predicate<Credential> dRepExpired =
        cred -> {
          Long expiry = dRepExpiry.get(cred);
          return expiry == null || (!noCompletedEpoch && Long.compareUnsigned(ratifyEpoch, expiry) > 0);
        };

    List<SpoStake> spoStakes = new ArrayList<>(seed.poolStakes().size());
    long totalActiveStake = 0;
    for (Map.Entry<Credential, Long> e : seed.poolStakes().entrySet()) {
      VoteTally.DefaultVote defaultVote =
          poolDefaultVote == null ? null : poolDefaultVote.apply(e.getKey());
      spoStakes.add(
          new SpoStake(
              e.getKey(),
              e.getValue(),
              defaultVote == null ? VoteTally.DefaultVote.NO : defaultVote));
      totalActiveStake = Math.addExact(totalActiveStake, e.getValue()); // AD90: no silent wrap
    }

    List<CommitteeMember> members = new ArrayList<>(seed.committeeMembers().size());
    long activeCount = 0;
    for (Map.Entry<Credential, Long> e : seed.committeeMembers().entrySet()) {
      long term = e.getValue();
      Optional<Credential> hot =
          committeeHotAuthorizations.getOrDefault(e.getKey(), Optional.empty());
      // ZD131: a member term is an EpochNo (Word64) and upstream compares it as such:
      // `currentEpoch <= validUntil` (cardano-ledger 9df9f98c, Conway/Governance/Internal.hs:481,
      // and `currentEpoch > expiry` in Conway/Rules/Ratify.hs:151). A term >= 2^63 is a negative
      // long here, so the compare must be unsigned or the member is wrongly expired.
      boolean active =
          (noCompletedEpoch || Long.compareUnsigned(ratifyEpoch, term) <= 0) && hot.isPresent();
      if (active) {
        activeCount++;
      }
      members.add(new CommitteeMember(hot, active));
    }
    boolean elected = seed.committeeElected();
    boolean healthy = elected && Long.compareUnsigned(activeCount, committeeMinSize) >= 0;
    GovernanceEnactment.CommitteeState committee =
        new GovernanceEnactment.CommitteeState(
            members, seed.committeeThreshold(), elected, healthy);

    Map<GovActionId, Long> expiresAfter = seed.expiresAfter();
    ToLongFunction<GovActionId> expiry =
        id -> expiresAfter.getOrDefault(id, ratifyEpoch + 1_000_000L);

    return new Inputs(
        seed.dRepDistribution(),
        dRepExpired,
        spoStakes,
        totalActiveStake,
        committee,
        expiry,
        treasury);
  }

  /**
   * {@code utxosDonation} of a whole ledger-state snapshot: the treasury donations of the
   * transactions since the last epoch boundary, which EPOCH moves into the treasury at the next one
   * (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs:354}, {@code :359}). It is the
   * last field of {@code UTxOState = [utxo, deposited, fees, govState, instantStake, donation]}
   * ({@code Shelley/LedgerState/Types.hs:253-266}), two fields after the {@code ConwayGovState}
   * this class reads; the walk to the {@code UTxOState} is {@link SnapshotLoader#loadUtxosFees}'s.
   *
   * @param stateBytes the snapshot's {@code state} file, as {@link SnapshotLoader} takes it
   * @throws RuntimeException when the snapshot does not have that shape or the amount does not fit
   *     a signed 64-bit value
   */
  public static long loadUtxosDonation(byte[] stateBytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(stateBytes));
    r.readArrayHeader(); // [snapshotVersion, payload]
    long snapshotVersion = r.readUInt(); // snapshot encoding version (1/2 wrapped, 3 bare)
    r.readArrayHeader(); // [ledgerState, headerState(, third in v3)]
    long arms = r.readArrayHeader(); // the HardForkState telescope; the current era is its last arm
    for (long i = 0; i < arms - 1; i++) {
      r.skipValue();
    }
    r.readArrayHeader(); // current era = [bound, versionedState]
    r.skipValue(); // bound
    if (snapshotVersion < 3) {
      r.readArrayHeader(); // versionedState = [version, shelleyLedgerState]
      r.readUInt();
    }
    enterAndSkip(r, 1); // shelleyLedgerState: skip the ledger tip -> NewEpochState
    enterAndSkip(r, snapshotVersion >= 3 ? 4 : 3); // NES -> EpochState (v3: slot, nesEL, Bprev, Bcur)
    enterAndSkip(r, 1); // EpochState: the account state -> LedgerState
    enterAndSkip(r, 1); // LedgerState: CertState -> UTxOState
    long fields = r.readArrayHeader();
    if (fields != 6) {
      throw new IllegalStateException("UTxOState has " + fields + " fields, expected 6");
    }
    for (int i = 0; i < 5; i++) {
      r.skipValue(); // utxo, deposited, fees, govState, instantStake
    }
    long donation = r.readUInt();
    if (donation < 0) {
      throw new IllegalStateException(
          "utxosDonation " + Long.toUnsignedString(donation) + " exceeds the signed 64-bit range");
    }
    return donation;
  }

  /** Enter the array at the reader and skip its first {@code n} elements. */
  private static void enterAndSkip(CborReader r, int n) {
    r.readArrayHeader();
    for (int i = 0; i < n; i++) {
      r.skipValue();
    }
  }

  // ---- small CBOR helpers (mirroring Governance's conventions) --------------------------------

  private static void forEachItem(CborReader r, Runnable item) {
    if (r.peekMajorType() == 6) {
      ConwayCbor.requireSetTag258(r); // a present set tag must be 258 (T107/ZD132)
    }
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        item.run();
      }
    } else {
      for (long i = 0; i < n; i++) {
        item.run();
      }
    }
  }
}
