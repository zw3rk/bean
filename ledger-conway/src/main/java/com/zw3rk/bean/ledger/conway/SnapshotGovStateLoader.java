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
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
 */
public final class SnapshotGovStateLoader {

  private SnapshotGovStateLoader() {}

  /**
   * The decoded seed: the tabled proposals + votes, the committee, the expiry epochs, the roots.
   */
  public record SnapshotGovState(
      GovState govState,
      Map<Credential, Long> committeeMembers,
      Ratio committeeThreshold,
      Map<GovActionId, Long> expiresAfter,
      List<Optional<GovActionId>> roots) {}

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
      forEachMapEntry(r, () -> members.put(decodeCredential(r), r.readUInt()));
      threshold = readUnitInterval(r);
    }
    // idx 2..6 (constitution, curPParams, prevPParams, futurePParams, dRepPulsingState) — not read.

    return new SnapshotGovState(
        GovState.seeded(tabled, votes), members, threshold, expiresAfter, roots);
  }

  /** roots = a 4-element array of {@code StrictMaybe GovActionId} (the GovRelation chain). */
  private static List<Optional<GovActionId>> decodeRoots(CborReader r) {
    long n = r.readArrayHeader();
    List<Optional<GovActionId>> roots = new ArrayList<>((int) n);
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
    forEachMapEntry(
        r,
        () -> {
          Credential cred = decodeCredential(r);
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
    forEachMapEntry(
        r,
        () -> {
          byte[] poolKeyHash = bytes(r.readByteString());
          Vote vote = Vote.of(r.readUInt());
          out.put(new Voter(Role.POOL_KEY, poolKeyHash), vote);
        });
  }

  /** {@code credential = [type, hash]} (0 = key, 1 = script). */
  private static Credential decodeCredential(CborReader r) {
    r.readArrayHeader();
    long type = r.readUInt();
    return new Credential(type == 1, bytes(r.readByteString()));
  }

  /** {@code gov_action_id = [transaction_id, index]}. */
  private static GovActionId decodeGovActionId(CborReader r) {
    r.readArrayHeader();
    byte[] txId = bytes(r.readByteString());
    int index = (int) r.readUInt();
    return new GovActionId(txId, index);
  }

  /** {@code unit_interval = #6.30([numerator, denominator])}. */
  private static Ratio readUnitInterval(CborReader r) {
    r.readTag(); // 30
    r.readArrayHeader();
    return Ratio.of(r.readUInt(), r.readUInt());
  }

  // ---- small CBOR helpers (mirroring Governance's conventions) --------------------------------

  private static void forEachItem(CborReader r, Runnable item) {
    if (r.peekMajorType() == 6) {
      r.readTag(); // optional set tag (258)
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

  private static void forEachMapEntry(CborReader r, Runnable entry) {
    long n = r.readMapHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entry.run();
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.run();
      }
    }
  }

  private static byte[] bytes(MemorySegment seg) {
    return seg.toArray(ValueLayout.JAVA_BYTE);
  }
}
