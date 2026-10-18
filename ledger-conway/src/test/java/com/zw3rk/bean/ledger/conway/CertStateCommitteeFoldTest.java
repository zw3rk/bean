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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** NDC-4 (committee): {@link CertState} carries the committee seam as its 8th component. */
final class CertStateCommitteeFoldTest {

  private static Credential key(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.keyHash(hash);
  }

  private static CertState known() {
    return CertState.EMPTY.withCommittee(
        ConstitutionalCommitteeState.of(Map.of(), Map.of(key(1), 10L)));
  }

  @Test
  void theSevenAndFiveArgumentConstructorsDefaultToUnknown() {
    assertSame(ConstitutionalCommitteeState.UNKNOWN, CertState.EMPTY.committee());
    CertState seven =
        new CertState(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
    assertSame(ConstitutionalCommitteeState.UNKNOWN, seven.committee());
    CertState five = new CertState(Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
    assertSame(ConstitutionalCommitteeState.UNKNOWN, five.committee());
  }

  @Test
  void tag14And15FoldIntoTheCommittee() {
    CertState s = known();
    CertState a = s.applyCert(new Cert.AuthHotCommittee(key(1), key(9)), 0L, 0L, 0L);
    assertEquals(Set.of(key(9)), a.committee().authorizedHot());
    CertState r = a.applyCert(new Cert.ResignColdCommittee(key(1)), 0L, 0L, 0L);
    assertTrue(r.committee().isResigned(key(1)));
    assertTrue(s.committee().authorizedHot().isEmpty(), "the original value is unchanged");
  }

  @Test
  void applyCertificatesFoldsCommitteeCertsInOrder() {
    CertState s =
        known()
            .applyCertificates(
                new Certificates(
                    0,
                    0,
                    false,
                    0L,
                    0L,
                    List.of(
                        new Cert.ResignColdCommittee(key(1)),
                        new Cert.AuthHotCommittee(key(1), key(2)))),
                0L,
                0L,
                0L);
    assertEquals(Set.of(key(2)), s.committee().authorizedHot(), "the later cert wins");
    assertFalse(s.committee().isResigned(key(1)));
  }

  @Test
  void foldingIntoAnUnwiredCommitteeIsTheIdentity() {
    CertState s = CertState.EMPTY;
    assertSame(s, s.applyCert(new Cert.AuthHotCommittee(key(1), key(2)), 0L, 0L, 0L));
    assertSame(s, s.applyCert(new Cert.ResignColdCommittee(key(1)), 0L, 0L, 0L));
  }

  @Test
  void otherFoldsPassTheCommitteeThrough() {
    ConstitutionalCommitteeState c =
        ConstitutionalCommitteeState.of(Map.of(key(1), Optional.of(key(2))), Map.of(key(1), 3L));
    CertState s = CertState.EMPTY.withCommittee(c);
    assertSame(c, s.registerStakeKey(key(5), 1L).committee());
    assertSame(c, s.unregisterStakeKey(key(5)).committee());
    assertSame(c, s.registerDRep(key(6), 1L).committee());
    assertSame(c, s.registerPool("aa".repeat(28), 1L).committee());
    assertSame(c, s.retirePool("aa".repeat(28)).committee());
    assertSame(
        c, s.applyCert(new Cert.RegStaking(key(7), OptionalLong.of(2L)), 2L, 0L, 0L).committee());
  }

  @Test
  void theCommitteeIsNeverPersistedByEncode() {
    CertState withCommittee =
        known().applyCert(new Cert.AuthHotCommittee(key(1), key(9)), 0L, 0L, 0L);
    CertState bare = CertState.EMPTY;
    assertArrayEquals(
        bare.encode(), withCommittee.encode(), "the encoding ignores the committee component");
    assertSame(
        ConstitutionalCommitteeState.UNKNOWN, CertState.decode(withCommittee.encode()).committee());
  }

  /**
   * Integration of NDC-4 K (committee seam) with NDC-4 D (batch / accumulator fold): tags 14/15 must
   * reach the committee through the batch fold and through a mempool pass's accumulator, exactly as
   * through the per-certificate fold. The accumulator's maps are live; its committee is an
   * immutable value, so {@code state()} must hand out a view carrying the replaced one.
   */
  @Test
  void theBatchFoldAndTheAccumulatorFoldCommitteeCertsLikeTheSingleFold() {
    Certificates auth =
        new Certificates(
            0, 0, false, 0L, 0L, List.of(new Cert.AuthHotCommittee(key(1), key(9))));
    Certificates resign =
        new Certificates(0, 0, false, 0L, 0L, List.of(new Cert.ResignColdCommittee(key(1))));
    CertState single =
        known().applyCertificates(auth, 0L, 0L, 0L).applyCertificates(resign, 0L, 0L, 0L);

    CertState batch = known().applyAllCertificates(List.of(auth, resign), 0L, 0L, 0L);
    assertEquals(single.committee(), batch.committee());

    CertState.Accumulator acc = new CertState.Accumulator(known());
    assertTrue(acc.state().committee().authorizedHot().isEmpty());
    acc.apply(auth, 0L, 0L, 0L);
    assertEquals(Set.of(key(9)), acc.state().committee().authorizedHot());
    acc.apply(resign, 0L, 0L, 0L);
    assertTrue(acc.state().committee().isResigned(key(1)));
    assertEquals(single.committee(), acc.state().committee());
  }
}
