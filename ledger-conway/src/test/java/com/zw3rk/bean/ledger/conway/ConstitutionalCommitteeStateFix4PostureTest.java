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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * NDC-B18 fix4: the postures of {@link ConstitutionalCommitteeState}. Only KNOWN is judged;
 * BOUNDARY_PENDING and FALLBACK are judged by nothing and additionally withheld at the forge;
 * UNKNOWN (not wired) is judged by nothing and withholds nothing (NDC-B1).
 */
final class ConstitutionalCommitteeStateFix4PostureTest {

  private static final Credential COLD = Credential.keyHash(new byte[28]);
  private static final Credential HOT =
      Credential.keyHash(
          new byte[] {
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1
          });

  @Test
  void theFourConstantsAreDistinct() {
    List<ConstitutionalCommitteeState> all =
        List.of(
            ConstitutionalCommitteeState.UNKNOWN,
            ConstitutionalCommitteeState.EMPTY,
            ConstitutionalCommitteeState.BOUNDARY_PENDING,
            ConstitutionalCommitteeState.FALLBACK);
    for (int i = 0; i < all.size(); i++) {
      for (int j = 0; j < all.size(); j++) {
        if (i != j) {
          assertNotEquals(all.get(i), all.get(j), i + " vs " + j);
        }
      }
    }
  }

  @Test
  void onlyPendingAndFallbackAreWithheldFromTheForge() {
    assertFalse(ConstitutionalCommitteeState.UNKNOWN.withheldFromForge());
    assertFalse(ConstitutionalCommitteeState.EMPTY.withheldFromForge());
    assertFalse(ConstitutionalCommitteeState.of(Map.of(), Map.of(COLD, 1L)).withheldFromForge());
    assertTrue(ConstitutionalCommitteeState.BOUNDARY_PENDING.withheldFromForge());
    assertTrue(ConstitutionalCommitteeState.FALLBACK.withheldFromForge());
  }

  @Test
  void onlyKnownIsJudged() {
    assertTrue(ConstitutionalCommitteeState.EMPTY.known());
    assertTrue(ConstitutionalCommitteeState.of(Map.of(), Map.of(COLD, 1L)).known());
    assertFalse(ConstitutionalCommitteeState.UNKNOWN.known());
    assertFalse(ConstitutionalCommitteeState.BOUNDARY_PENDING.known());
    assertFalse(ConstitutionalCommitteeState.FALLBACK.known());
  }

  @Test
  void aPendingOrFallbackViewIsNotFoldedInto() {
    List<Cert> certs =
        List.of(new Cert.AuthHotCommittee(COLD, HOT), new Cert.ResignColdCommittee(COLD));
    for (ConstitutionalCommitteeState s :
        List.of(
            ConstitutionalCommitteeState.BOUNDARY_PENDING,
            ConstitutionalCommitteeState.FALLBACK,
            ConstitutionalCommitteeState.UNKNOWN)) {
      assertSame(s, s.authorize(COLD, HOT));
      assertSame(s, s.resign(COLD));
      assertSame(s, s.applyCerts(certs));
    }
  }

  @Test
  void theThreeArgumentShapeMapsTheFlagToAPosture() {
    assertEquals(
        ConstitutionalCommitteeState.Posture.KNOWN,
        new ConstitutionalCommitteeState(Map.of(), Map.of(), true).posture());
    assertEquals(
        ConstitutionalCommitteeState.Posture.UNWIRED,
        new ConstitutionalCommitteeState(Map.of(), Map.of(), false).posture());
    assertEquals(
        ConstitutionalCommitteeState.UNKNOWN,
        new ConstitutionalCommitteeState(Map.of(), Map.of(), false));
    assertEquals(
        ConstitutionalCommitteeState.EMPTY,
        new ConstitutionalCommitteeState(Map.of(), Map.of(), true));
  }

  @Test
  void aKnownStateStaysKnownWhenFolded() {
    ConstitutionalCommitteeState known =
        ConstitutionalCommitteeState.of(Map.of(), Map.of(COLD, 1L));
    ConstitutionalCommitteeState authorised = known.authorize(COLD, HOT);
    assertEquals(ConstitutionalCommitteeState.Posture.KNOWN, authorised.posture());
    assertEquals(Map.of(COLD, Optional.of(HOT)), authorised.authorizations());
    assertEquals(Set.of(HOT), authorised.authorizedElectedHot());
  }
}
