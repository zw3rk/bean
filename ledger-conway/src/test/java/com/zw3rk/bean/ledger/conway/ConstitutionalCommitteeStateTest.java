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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (committee): the committee seam value. Upstream: {@code CommitteeState} ({@code
 * csCommitteeCreds}), {@code authorizedHotCommitteeCredentials}, {@code
 * authorizedElectedHotCommitteeCredentials} (cardano-ledger {@code a8202cd7f3}, {@code
 * Conway/Governance.hs}).
 */
final class ConstitutionalCommitteeStateTest {

  private static Credential key(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.keyHash(hash);
  }

  private static Credential script(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.scriptHash(hash);
  }

  @Test
  void emptyIsKnownAndHasNoMembers() {
    assertTrue(ConstitutionalCommitteeState.EMPTY.known());
    assertFalse(ConstitutionalCommitteeState.EMPTY.isMember(key(1)));
    assertTrue(ConstitutionalCommitteeState.EMPTY.authorizedHot().isEmpty());
  }

  @Test
  void unknownIsNotKnownAndFoldsAreTheIdentity() {
    ConstitutionalCommitteeState u = ConstitutionalCommitteeState.UNKNOWN;
    assertFalse(u.known());
    assertSame(u, u.authorize(key(1), key(2)), "an unwired committee has nothing to fold into");
    assertSame(u, u.resign(key(1)));
    assertSame(u, u.applyCerts(List.of(new Cert.AuthHotCommittee(key(1), key(2)))));
  }

  @Test
  void authorizeRecordsTheHotCredentialAndResignMarksItResigned() {
    ConstitutionalCommitteeState s =
        ConstitutionalCommitteeState.of(Map.of(), Map.of(key(1), 100L));
    ConstitutionalCommitteeState a = s.authorize(key(1), key(9));
    assertEquals(Set.of(key(9)), a.authorizedHot());
    assertFalse(a.isResigned(key(1)));
    ConstitutionalCommitteeState r = a.resign(key(1));
    assertTrue(r.isResigned(key(1)), "tag 15 leaves the CommitteeMemberResigned marker");
    assertTrue(r.authorizedHot().isEmpty(), "a resigned member authorises no hot credential");
    assertFalse(s.isResigned(key(1)), "folds are immutable");
    assertTrue(s.authorizedHot().isEmpty());
  }

  @Test
  void neverAuthorisedIsNotResigned() {
    ConstitutionalCommitteeState s = ConstitutionalCommitteeState.of(Map.of(), Map.of(key(1), 5L));
    assertFalse(s.isResigned(key(1)), "absent means never authorised, not resigned");
    assertTrue(s.isMember(key(1)));
  }

  @Test
  void aResignedMemberMayBeReauthorisedByTheFoldItself() {
    // GOVCERT refuses it (CommitteeHasPreviouslyResigned); the fold is only ever fed accepted
    // certificates, so it overwrites exactly like upstream's Map.insert.
    ConstitutionalCommitteeState s =
        ConstitutionalCommitteeState.of(Map.of(key(1), Optional.empty()), Map.of(key(1), 5L));
    assertEquals(Set.of(key(3)), s.authorize(key(1), key(3)).authorizedHot());
  }

  @Test
  void electedHotIsTheHotOfAuthorisedColdThatAreEnactedMembers() {
    ConstitutionalCommitteeState s =
        ConstitutionalCommitteeState.of(
            Map.of(
                key(1), Optional.of(key(11)), // elected
                key(2), Optional.of(key(12)), // potential future member, not elected
                key(3), Optional.empty()), // resigned elected member
            Map.of(key(1), 10L, key(3), 10L));
    assertEquals(Set.of(key(11), key(12)), s.authorizedHot(), "authorised = all non-resigned");
    assertEquals(Set.of(key(11)), s.authorizedElectedHot(), "elected = cold in the committee");
  }

  @Test
  void keyAndScriptCredentialsWithTheSameHashAreDistinct() {
    ConstitutionalCommitteeState s =
        ConstitutionalCommitteeState.of(Map.of(), Map.of(key(1), 5L)).authorize(key(1), key(7));
    assertTrue(s.authorizedHot().contains(key(7)));
    assertFalse(s.authorizedHot().contains(script(7)));
    assertFalse(s.isMember(script(1)));
  }

  @Test
  void applyCertsFoldsInOrderAndIgnoresOtherCertificates() {
    ConstitutionalCommitteeState s =
        ConstitutionalCommitteeState.of(Map.of(), Map.of(key(1), 5L))
            .applyCerts(
                List.of(
                    new Cert.AuthHotCommittee(key(1), key(2)),
                    new Cert.ResignColdCommittee(key(1)),
                    new Cert.RegDRep(key(5), 1L, Optional.empty())));
    assertTrue(s.isResigned(key(1)), "the resignation after the authorisation wins");
  }
}
