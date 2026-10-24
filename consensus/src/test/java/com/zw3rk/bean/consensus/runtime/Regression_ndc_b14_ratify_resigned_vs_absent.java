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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteTally;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-B14 — ratification must treat a resigned committee member (the {@code Optional.empty()}
 * marker in {@code committeeHotKeys}) and an absent/never-authorized member ({@code null}, no
 * entry) identically: both abstain (upstream {@code Conway/Rules/Ratify.hs:151-156} excludes a
 * member with no hot credential from the committee tally rather than counting it as a No).
 *
 * <p>The test drives the real {@link GovernanceTracker} fold for both shapes, then runs both
 * resulting authorization maps through the real ratify join ({@link
 * GovernanceEnactment#committeeVotes} + {@link VoteTally#committeeAcceptedRatio}) over the same
 * roster: the accepted ratios must be identical, and equal to the ratio with that member explicitly
 * abstaining.
 */
final class Regression_ndc_b14_ratify_resigned_vs_absent {

  private static final byte[] ACTIVE_COLD = filled(28, 0xA0);
  private static final byte[] ACTIVE_HOT = filled(28, 0xA1);
  private static final byte[] SUBJECT_COLD = filled(28, 0xC0);
  private static final byte[] SUBJECT_HOT = filled(28, 0xC1);

  private static byte[] filled(int n, int value) {
    byte[] bytes = new byte[n];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static Credential key(byte[] hash) {
    return Credential.keyHash(hash);
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  private static byte[] authorize(byte[] cold, byte[] hot) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(14);
    credential(w, cold);
    credential(w, hot);
    return w.toByteArray();
  }

  private static byte[] resign(byte[] cold) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(15);
    credential(w, cold);
    return w.writeNull().toByteArray();
  }

  /** A tracker whose subject member authorized and then resigned: the marker shape. */
  private static Map<Credential, Optional<Credential>> resignedAuthorizations() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(ACTIVE_COLD, ACTIVE_HOT));
    t.commitCheckpoint(point(10));
    t.applyTxBody(authorize(SUBJECT_COLD, SUBJECT_HOT));
    t.commitCheckpoint(point(15));
    t.applyTxBody(resign(SUBJECT_COLD));
    t.commitCheckpoint(point(20));
    Map<Credential, Optional<Credential>> authorizations = t.committeeHotAuthorizations();
    assertEquals(Optional.of(key(ACTIVE_HOT)), authorizations.get(key(ACTIVE_COLD)));
    return authorizations;
  }

  /** A tracker whose subject member never authorized: the absent shape. */
  private static Map<Credential, Optional<Credential>> absentAuthorizations() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(ACTIVE_COLD, ACTIVE_HOT));
    t.commitCheckpoint(point(10));
    Map<Credential, Optional<Credential>> authorizations = t.committeeHotAuthorizations();
    assertEquals(Optional.of(key(ACTIVE_HOT)), authorizations.get(key(ACTIVE_COLD)));
    return authorizations;
  }

  /**
   * Build the ratify committee over the fixed roster {@code [ACTIVE_COLD, SUBJECT_COLD]} from an
   * authorization map, mirroring the snapshot loader ({@code
   * SnapshotGovStateLoader.decodeCommitteeAuthorizations}: a missing entry reads as {@code
   * Optional.empty()}, exactly like the resigned marker).
   */
  private static GovernanceEnactment.CommitteeState committeeOf(
      Map<Credential, Optional<Credential>> authorizations) {
    List<GovernanceEnactment.CommitteeMember> members = new ArrayList<>();
    for (Credential cold : List.of(key(ACTIVE_COLD), key(SUBJECT_COLD))) {
      Optional<Credential> hot = authorizations.getOrDefault(cold, Optional.empty());
      members.add(new GovernanceEnactment.CommitteeMember(hot, hot.isPresent()));
    }
    return new GovernanceEnactment.CommitteeState(List.copyOf(members), Ratio.of(1, 2), true, true);
  }

  private static Ratio acceptedRatio(Map<Credential, Optional<Credential>> authorizations) {
    GovernanceEnactment.CommitteeState committee = committeeOf(authorizations);
    Map<Credential, Vote> votes = Map.of(key(ACTIVE_HOT), Vote.YES);
    return VoteTally.committeeAcceptedRatio(GovernanceEnactment.committeeVotes(committee, votes));
  }

  /** (+) The tracker really produces the two distinct shapes this pins. */
  @Test
  void trackerDistinguishesTheResignedMarkerFromAbsence() {
    Map<Credential, Optional<Credential>> resigned = resignedAuthorizations();
    Map<Credential, Optional<Credential>> absent = absentAuthorizations();

    assertEquals(
        Optional.empty(), resigned.get(key(SUBJECT_COLD)), "resigned is a present empty marker");
    assertFalse(absent.containsKey(key(SUBJECT_COLD)), "never-authorized is absent (null)");
  }

  /** The resigned marker and the absent entry join to the same hot credential: none. */
  @Test
  void resignedAndAbsentJoinToNoHotCredential() {
    Map<Credential, Optional<Credential>> resigned = resignedAuthorizations();
    Map<Credential, Optional<Credential>> absent = absentAuthorizations();

    assertEquals(
        resigned.getOrDefault(key(SUBJECT_COLD), Optional.empty()),
        absent.getOrDefault(key(SUBJECT_COLD), Optional.empty()),
        "both shapes must read as no hot credential at ratification");
    assertEquals(Optional.empty(), absent.getOrDefault(key(SUBJECT_COLD), Optional.empty()));
  }

  /** Resigned and absent count identically in the committee tally: both abstain. */
  @Test
  void resignedAndAbsentCountIdenticallyAsAbstain() {
    Ratio fromResigned = acceptedRatio(resignedAuthorizations());
    Ratio fromAbsent = acceptedRatio(absentAuthorizations());

    assertEquals(fromAbsent, fromResigned, "resigned must tally exactly like absent");
    assertEquals(
        Ratio.of(1, 1),
        fromResigned,
        "the active YES alone decides: the subject member abstains in both shapes");
  }

  /** (-) Neither shape counts as a No: both match an explicit abstain baseline. */
  @Test
  void neitherShapeCountsAsANo() {
    GovernanceEnactment.CommitteeState baseline =
        new GovernanceEnactment.CommitteeState(
            List.of(
                new GovernanceEnactment.CommitteeMember(Optional.of(key(ACTIVE_HOT)), true),
                new GovernanceEnactment.CommitteeMember(Optional.of(key(SUBJECT_HOT)), true)),
            Ratio.of(1, 2),
            true,
            true);
    Ratio abstainBaseline =
        VoteTally.committeeAcceptedRatio(
            GovernanceEnactment.committeeVotes(
                baseline, Map.of(key(ACTIVE_HOT), Vote.YES, key(SUBJECT_HOT), Vote.ABSTAIN)));

    assertEquals(
        abstainBaseline,
        acceptedRatio(resignedAuthorizations()),
        "a resigned member must tally like an explicit abstain, not a No");
    assertEquals(
        abstainBaseline,
        acceptedRatio(absentAuthorizations()),
        "an absent member must tally like an explicit abstain, not a No");
  }
}
