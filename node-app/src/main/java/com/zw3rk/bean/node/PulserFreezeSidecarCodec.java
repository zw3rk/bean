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
package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.VoteTally.DefaultVote;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Payload of the pulser-freeze sidecar. The gov bytes are the existing gov checkpoint codec. This
 * class does not change that codec's format. Predicates are stored as the values they return for
 * the proposals and DReps in this freeze, so a resume tallies the same set.
 */
final class PulserFreezeSidecarCodec {

  private static final int ARITY = 12;

  /** WS48: the same fields, then the committee the freeze seats ({@link CommitteeMembership}). */
  private static final int ARITY_WITH_COMMITTEE = 13;

  /**
   * TRUST-constitution: the same fields, the committee the freeze seats (or CBOR null when it names
   * none), then the enacted constitution. The constitution is {@code [anchorBytes, guardrails]}:
   * {@code anchorBytes} are the verbatim CBOR bytes of upstream's {@code Anchor = [url, dataHash]}
   * and {@code guardrails} is the {@code StrictMaybe ScriptHash} (the hash bytes, or CBOR null for
   * none; cardano-ledger {@code a8202cd7f3} {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:1036-1053}). A null
   * constitution field, and any 12/13-arity payload, is a constitution that is not known — never
   * guessed, and never a boot failure.
   */
  private static final int ARITY_WITH_CONSTITUTION = 14;

  /**
   * The enacted constitution a freeze carries. {@code anchor} is the verbatim CBOR bytes of
   * upstream's {@code Anchor}; {@code guardrailsHash} is the guardrails script hash, or empty when
   * the constitution names none. A null reference (not an empty record) is \"unknown\".
   */
  record EnactedConstitution(byte[] anchor, Optional<byte[]> guardrailsHash) {
    EnactedConstitution {
      anchor = anchor.clone();
      guardrailsHash = guardrailsHash.map(byte[]::clone);
    }

    /** WARNING: returns the internal arrays (not copies); callers must not mutate them. */
    @Override
    public byte[] anchor() {
      return anchor;
    }

    /** WARNING: the contained array is the internal one when present; do not mutate it. */
    @Override
    public Optional<byte[]> guardrailsHash() {
      return guardrailsHash;
    }
  }

  /**
   * {@code committee} is null when the payload does not name its committee (a freeze encoded
   * without one).
   *
   * <p>{@code constitution} is null when the payload does not name its constitution (any 12/13-arity
   * payload, or a 14-arity one with a null constitution field).
   */
  record Decoded(
      long epoch,
      GovState gov,
      Inputs inputs,
      byte[] pparams,
      GovRelation relation,
      CommitteeMembership committee,
      EnactedConstitution constitution) {

    /**
     * WS48: the committee this freeze seats, when the payload determines it: the one it names, or,
     * for a freeze with no seats, none. The seats are one per member ({@code
     * GovernanceBoot.recurringRatifyInputs}), so no seat means no member. A freeze with seats that
     * names no committee cannot be traced back to cold credentials and terms: empty.
     */
    Optional<CommitteeMembership> knownCommittee() {
      if (committee != null) {
        return Optional.of(committee);
      }
      CommitteeState seats = inputs.committee();
      if (seats != null && seats.members().isEmpty()) {
        return Optional.of(new CommitteeMembership(Map.of(), seats.quorum(), seats.elected()));
      }
      return Optional.empty();
    }

    /**
     * TRUST-constitution: the enacted constitution the payload names, or empty when it names none
     * (any 12/13-arity payload, or a 14-arity one with a null constitution field). Empty is
     * \"unknown\", never \"no constitution\": the caller falls back to the snapshot fold.
     */
    Optional<EnactedConstitution> knownConstitution() {
      return Optional.ofNullable(constitution);
    }
  }

  private PulserFreezeSidecarCodec() {}

  static boolean decodable(byte[] payload) {
    return decode(payload) != null;
  }

  /** A payload that does not name its committee (see {@link Decoded#knownCommittee}). */
  static byte[] encode(
      long epoch, GovState gov, Inputs inputs, byte[] pparams, GovRelation relation) {
    return encode(epoch, gov, inputs, pparams, relation, null);
  }

  /**
   * WS48: with the committee the freeze seats, so a TRUST resume can put it back. {@code null}
   * writes the 12-element payload without it.
   */
  static byte[] encode(
      long epoch,
      GovState gov,
      Inputs inputs,
      byte[] pparams,
      GovRelation relation,
      CommitteeMembership committee) {
    return encode(epoch, gov, inputs, pparams, relation, committee, null);
  }

  /**
   * TRUST-constitution: with the committee the freeze seats and the constitution it enacts, so a
   * TRUST resume can put both back. {@code null} constitution writes the 12/13-element payload
   * without it (unknown, as before); a non-null one writes the 14-element payload, with a CBOR
   * null committee field when {@code committee} is null.
   */
  static byte[] encode(
      long epoch,
      GovState gov,
      Inputs inputs,
      byte[] pparams,
      GovRelation relation,
      CommitteeMembership committee,
      EnactedConstitution constitution) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(
                constitution == null
                    ? (committee == null ? ARITY : ARITY_WITH_COMMITTEE)
                    : ARITY_WITH_CONSTITUTION);
    w.writeUInt(epoch);
    w.writeBytes(GovStateCheckpointCodec.encode(gov, VoteDelegationState.EMPTY));
    w.writeBytes(pparams == null ? new byte[0] : pparams);
    writeRelation(w, relation == null ? GovRelation.ROOT : relation);
    writeDReps(w, inputs.dRepDistribution(), inputs.dRepExpired());
    writeSpos(w, inputs.spoStakes());
    w.writeUInt(inputs.totalActiveStake());
    writeCommittee(w, inputs.committee());
    w.writeInt(inputs.treasury());
    writeExpired(w, inputs.dRepDistribution(), inputs.dRepExpired());
    writeYes(w, gov, inputs);
    writeExpiry(w, gov, inputs);
    if (constitution == null) {
      if (committee != null) {
        writeMembership(w, committee);
      }
    } else {
      if (committee != null) {
        writeMembership(w, committee);
      } else {
        w.writeNull();
      }
      writeConstitution(w, constitution);
    }
    return w.toByteArray();
  }

  static Decoded decode(byte[] payload) {
    if (payload == null || payload.length == 0) {
      return null;
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(payload));
      long arity = r.readArrayHeader();
      if (arity != ARITY && arity != ARITY_WITH_COMMITTEE && arity != ARITY_WITH_CONSTITUTION) {
        return null;
      }
      long epoch = r.readUInt();
      GovState gov = GovStateCheckpointCodec.decode(CborSegments.bytes(r.readByteString())).gov();
      byte[] pparams = CborSegments.bytes(r.readByteString());
      GovRelation relation = readRelation(r);
      Map<DRep, Long> drep = readDReps(r);
      List<SpoStake> spos = readSpos(r);
      long total = r.readUInt();
      CommitteeState committee = readCommittee(r);
      long treasury = r.readInt();
      Set<Credential> expired = readExpired(r);
      Map<GovActionId, Boolean> yes = readYes(r);
      Map<GovActionId, Long> expiry = readExpiry(r);
      CommitteeMembership membership = null;
      EnactedConstitution constitution = null;
      if (arity == ARITY_WITH_COMMITTEE) {
        membership = readMembership(r);
      } else if (arity == ARITY_WITH_CONSTITUTION) {
        // The committee field is nullable at arity 14 (a freeze that names no committee but does
        // name its constitution); the constitution field is nullable too (explicitly unknown).
        if (r.peekMajorType() == 7) {
          r.readNull();
        } else {
          membership = readMembership(r);
        }
        constitution = readConstitutionOrNull(r);
      }
      // NOD30-1: a sidecar with trailing bytes is corrupt, not decodable: without this check
      // the extra bytes are silently ignored and the freeze resumes from a truncated image.
      if (r.hasRemaining()) {
        return null;
      }
      Inputs inputs =
          new Inputs(
              new DRepStakeDistribution(drep),
              expired::contains,
              spos,
              total,
              committee,
              id -> expiry.getOrDefault(id, Long.MAX_VALUE),
              treasury,
              (dRep, action) -> Boolean.TRUE.equals(yes.get(action)));
      return new Decoded(epoch, gov, inputs, pparams, relation, membership, constitution);
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  private static void writeRelation(CborWriter w, GovRelation relation) {
    w.writeArrayHeader(4);
    writeId(w, relation.committee());
    writeId(w, relation.constitution());
    writeId(w, relation.hardFork());
    writeId(w, relation.pparams());
  }

  private static GovRelation readRelation(CborReader r) {
    if (r.readArrayHeader() != 4) {
      throw new IllegalStateException("relation");
    }
    return new GovRelation(readId(r), readId(r), readId(r), readId(r));
  }

  private static void writeId(CborWriter w, Optional<GovActionId> id) {
    if (id.isEmpty()) {
      w.writeArrayHeader(0);
      return;
    }
    GovActionId g = id.get();
    w.writeArrayHeader(2).writeBytes(g.txId()).writeUInt(g.index());
  }

  private static Optional<GovActionId> readId(CborReader r) {
    long n = r.readArrayHeader();
    if (n == 0) {
      return Optional.empty();
    }
    if (n != 2) {
      throw new IllegalStateException("gov id");
    }
    return Optional.of(readGovActionId(r));
  }

  /**
   * NOD30-1: one validated {@code GovActionId} read shared by {@link #readId}, {@link #readYes} and
   * {@link #readExpiry}. The transaction id is 32 bytes and the index is a {@code Word16} ({@code
   * 0..65535}); narrowing an unchecked 64-bit uint would alias {@code 2^32 + k} to {@code k} (or
   * wrap values {@code >= 2^31} negative) and accept a non-32-byte hash.
   */
  private static GovActionId readGovActionId(CborReader r) {
    byte[] txId = CborSegments.bytes(r.readByteString());
    if (txId.length != 32) {
      throw new IllegalStateException("gov action txId must be 32 bytes, got " + txId.length);
    }
    long rawIx = r.readUInt();
    if (rawIx < 0 || rawIx > 0xFFFFL) {
      throw new IllegalStateException(
          "gov action index out of Word16 range: " + Long.toUnsignedString(rawIx));
    }
    return new GovActionId(txId, (int) rawIx);
  }

  private static void writeDReps(
      CborWriter w, DRepStakeDistribution distr, java.util.function.Predicate<Credential> expired) {
    Map<DRep, Long> per = distr == null ? Map.of() : distr.perDRep();
    w.writeArrayHeader(per.size());
    for (Map.Entry<DRep, Long> e : per.entrySet()) {
      DRep drep = e.getKey();
      if (drep instanceof DRep.Credentialed c) {
        w.writeArrayHeader(4).writeUInt(0);
        writeCred(w, c.credential());
        w.writeUInt(e.getValue());
      } else if (drep instanceof DRep.Abstain) {
        w.writeArrayHeader(2).writeUInt(1).writeUInt(e.getValue());
      } else if (drep instanceof DRep.NoConfidence) {
        w.writeArrayHeader(2).writeUInt(2).writeUInt(e.getValue());
      } else {
        throw new IllegalStateException("drep");
      }
    }
    // expired is written separately; the parameter keeps the call site honest about the image.
    if (expired == null) {
      throw new IllegalStateException("expired");
    }
  }

  private static long requireDefiniteArray(CborReader r, String field) {
    long n = r.readArrayHeader();
    if (n < 0) {
      throw new IllegalStateException(field);
    }
    return n;
  }

  private static Map<DRep, Long> readDReps(CborReader r) {
    long n = requireDefiniteArray(r, "dreps");
    Map<DRep, Long> out = new LinkedHashMap<>();
    for (long i = 0; i < n; i++) {
      long fields = r.readArrayHeader();
      long tag = r.readUInt();
      if (tag == 0) {
        if (fields != 4) {
          throw new IllegalStateException("drep cred");
        }
        Credential c = readCred(r);
        out.put(new DRep.Credentialed(c), r.readUInt());
      } else if (tag == 1) {
        if (fields != 2) {
          throw new IllegalStateException("drep abstain");
        }
        out.put(new DRep.Abstain(), r.readUInt());
      } else if (tag == 2) {
        if (fields != 2) {
          throw new IllegalStateException("drep no-confidence");
        }
        out.put(new DRep.NoConfidence(), r.readUInt());
      } else {
        throw new IllegalStateException("drep tag");
      }
    }
    return out;
  }

  private static void writeExpired(
      CborWriter w, DRepStakeDistribution distr, java.util.function.Predicate<Credential> expired) {
    List<Credential> hit = new ArrayList<>();
    if (distr != null && expired != null) {
      for (DRep drep : distr.perDRep().keySet()) {
        if (drep instanceof DRep.Credentialed c && expired.test(c.credential())) {
          hit.add(c.credential());
        }
      }
    }
    w.writeArrayHeader(hit.size());
    for (Credential c : hit) {
      writeCred(w, c);
    }
  }

  private static Set<Credential> readExpired(CborReader r) {
    long n = requireDefiniteArray(r, "expired");
    Set<Credential> out = new HashSet<>();
    for (long i = 0; i < n; i++) {
      out.add(readCred(r));
    }
    return out;
  }

  private static void writeSpos(CborWriter w, List<SpoStake> stakes) {
    List<SpoStake> list = stakes == null ? List.of() : stakes;
    w.writeArrayHeader(list.size());
    for (SpoStake s : list) {
      w.writeArrayHeader(4);
      writeCred(w, s.poolId());
      w.writeUInt(s.stake()).writeUInt(s.defaultVote().ordinal());
    }
  }

  private static List<SpoStake> readSpos(CborReader r) {
    long n = requireDefiniteArray(r, "spos");
    List<SpoStake> out = new ArrayList<>();
    DefaultVote[] votes = DefaultVote.values();
    for (long i = 0; i < n; i++) {
      if (r.readArrayHeader() != 4) {
        throw new IllegalStateException("spo");
      }
      Credential pool = readCred(r);
      long stake = r.readUInt();
      long ordinal = r.readUInt();
      if (ordinal < 0 || ordinal >= votes.length) {
        throw new IllegalStateException("default vote");
      }
      out.add(new SpoStake(pool, stake, votes[(int) ordinal]));
    }
    return out;
  }

  /**
   * The seats are written as the list has them. A seat does not name its cold credential, so the
   * list's order is the only order there is: {@code GovernanceBoot.committeeStateFrom} builds it in
   * {@link CommitteeMembership#ORDER}, which keeps these bytes the same on every JVM.
   */
  private static void writeCommittee(CborWriter w, CommitteeState committee) {
    CommitteeState c =
        committee == null ? new CommitteeState(List.of(), Ratio.ZERO, false, false) : committee;
    w.writeArrayHeader(5);
    w.writeArrayHeader(c.members().size());
    for (CommitteeMember m : c.members()) {
      if (m.hotCredential().isPresent()) {
        Credential hot = m.hotCredential().get();
        w.writeArrayHeader(4)
            .writeBool(true)
            .writeBool(hot.isScript())
            .writeBytes(hot.hash())
            .writeBool(m.active());
      } else {
        w.writeArrayHeader(2).writeBool(false).writeBool(m.active());
      }
    }
    w.writeInteger(c.quorum().numerator()).writeInteger(c.quorum().denominator());
    w.writeBool(c.elected()).writeBool(c.healthy());
  }

  private static CommitteeState readCommittee(CborReader r) {
    if (r.readArrayHeader() != 5) {
      throw new IllegalStateException("committee");
    }
    long n = requireDefiniteArray(r, "committee members");
    List<CommitteeMember> members = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      long fields = r.readArrayHeader();
      boolean hot = r.readBool();
      if (hot) {
        if (fields != 4) {
          throw new IllegalStateException("member");
        }
        boolean script = r.readBool();
        byte[] hash = CborSegments.bytes(r.readByteString());
        Credential cred = script ? Credential.scriptHash(hash) : Credential.keyHash(hash);
        members.add(new CommitteeMember(Optional.of(cred), r.readBool()));
      } else {
        if (fields != 2) {
          throw new IllegalStateException("member");
        }
        members.add(new CommitteeMember(Optional.empty(), r.readBool()));
      }
    }
    Ratio quorum = new Ratio(r.readBigInteger(), r.readBigInteger());
    return new CommitteeState(members, quorum, r.readBool(), r.readBool());
  }

  private static void writeYes(CborWriter w, GovState gov, Inputs inputs) {
    List<GovActionId> ids = new ArrayList<>(gov.tabledProposals().keySet());
    w.writeArrayHeader(ids.size());
    for (GovActionId id : ids) {
      boolean counts = false;
      try {
        counts = inputs.dRepYesProof().provablyActive(null, id);
      } catch (RuntimeException ignored) {
        counts = false;
      }
      w.writeArrayHeader(3).writeBytes(id.txId()).writeUInt(id.index()).writeBool(counts);
    }
  }

  private static Map<GovActionId, Boolean> readYes(CborReader r) {
    long n = requireDefiniteArray(r, "yes");
    Map<GovActionId, Boolean> out = new LinkedHashMap<>();
    for (long i = 0; i < n; i++) {
      if (r.readArrayHeader() != 3) {
        throw new IllegalStateException("yes");
      }
      out.put(readGovActionId(r), r.readBool());
    }
    return out;
  }

  private static void writeExpiry(CborWriter w, GovState gov, Inputs inputs) {
    List<GovActionId> ids = new ArrayList<>(gov.tabledProposals().keySet());
    w.writeArrayHeader(ids.size());
    for (GovActionId id : ids) {
      long exp;
      try {
        exp = inputs.expiresAfter().applyAsLong(id);
      } catch (RuntimeException ignored) {
        exp = Long.MAX_VALUE;
      }
      w.writeArrayHeader(3).writeBytes(id.txId()).writeUInt(id.index()).writeInt(exp);
    }
  }

  private static Map<GovActionId, Long> readExpiry(CborReader r) {
    long n = requireDefiniteArray(r, "expiry");
    Map<GovActionId, Long> out = new LinkedHashMap<>();
    for (long i = 0; i < n; i++) {
      if (r.readArrayHeader() != 3) {
        throw new IllegalStateException("expiry");
      }
      out.put(readGovActionId(r), r.readInt());
    }
    return out;
  }

  /** Script flag first, then unsigned-lexicographic hash: the gov checkpoint codec's order. */
  private static final java.util.Comparator<Credential> CRED_ORDER = CommitteeMembership.ORDER;

  /** {@code [[[isScript, hash, term], ...], quorumNum, quorumDen, present]}, members sorted. */
  private static void writeMembership(CborWriter w, CommitteeMembership committee) {
    List<Map.Entry<Credential, Long>> members = new ArrayList<>(committee.members().entrySet());
    members.sort(Map.Entry.comparingByKey(CRED_ORDER));
    w.writeArrayHeader(4);
    w.writeArrayHeader(members.size());
    for (Map.Entry<Credential, Long> m : members) {
      w.writeArrayHeader(3);
      writeCred(w, m.getKey());
      w.writeUInt(m.getValue());
    }
    w.writeInteger(committee.quorum().numerator()).writeInteger(committee.quorum().denominator());
    w.writeBool(committee.present());
  }

  private static CommitteeMembership readMembership(CborReader r) {
    if (r.readArrayHeader() != 4) {
      throw new IllegalStateException("committee membership");
    }
    long n = requireDefiniteArray(r, "committee membership members");
    Map<Credential, Long> members = new LinkedHashMap<>();
    for (long i = 0; i < n; i++) {
      if (r.readArrayHeader() != 3) {
        throw new IllegalStateException("committee member");
      }
      Credential cold = readCred(r);
      if (members.put(cold, r.readUInt()) != null) {
        throw new IllegalStateException("duplicate committee member");
      }
    }
    Ratio quorum = new Ratio(r.readBigInteger(), r.readBigInteger());
    return new CommitteeMembership(members, quorum, r.readBool());
  }

  /**
   * TRUST-constitution: {@code [anchorBytes, guardrails]}. Both are verbatim: the anchor is not
   * parsed (it is upstream's {@code Anchor} encoding, kept byte-exact) and the guardrails are the
   * {@code StrictMaybe ScriptHash} bytes or CBOR null. Verbatim keeps a future anchor shape
   * decodable here; the node judges the bytes it carries, never their absence.
   */
  private static void writeConstitution(CborWriter w, EnactedConstitution constitution) {
    w.writeArrayHeader(2).writeBytes(constitution.anchor().clone());
    if (constitution.guardrailsHash().isPresent()) {
      w.writeBytes(constitution.guardrailsHash().get().clone());
    } else {
      w.writeNull();
    }
  }

  /**
   * TRUST-constitution: a null field is an explicitly unknown constitution (like a 12/13-arity
   * payload naming none). Anything else must be the {@code [anchorBytes, guardrails]} pair, or the
   * payload is corrupt and refused. A present guardrails hash must be exactly 28 bytes (upstream's
   * {@code ScriptHash}); anything else would mismatch every proposal, so it is refused as corrupt.
   */
  private static EnactedConstitution readConstitutionOrNull(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return null;
    }
    if (r.readArrayHeader() != 2) {
      throw new IllegalStateException("constitution");
    }
    byte[] anchor = CborSegments.bytes(r.readByteString());
    Optional<byte[]> guardrails;
    if (r.peekMajorType() == 7) {
      r.readNull();
      guardrails = Optional.empty();
    } else {
      byte[] hash = CborSegments.bytes(r.readByteString());
      if (hash.length != 28) {
        throw new IllegalStateException(
            "guardrails hash must be 28 bytes, got " + hash.length);
      }
      guardrails = Optional.of(hash);
    }
    return new EnactedConstitution(anchor, guardrails);
  }

  private static void writeCred(CborWriter w, Credential c) {
    w.writeBool(c.isScript()).writeBytes(c.hash());
  }

  private static Credential readCred(CborReader r) {
    boolean script = r.readBool();
    byte[] hash = CborSegments.bytes(r.readByteString());
    return script ? Credential.scriptHash(hash) : Credential.keyHash(hash);
  }
}
