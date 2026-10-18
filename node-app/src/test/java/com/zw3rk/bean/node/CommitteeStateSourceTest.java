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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** NDC-4 (committee): the node's composition of the committee seam into certificate snapshots. */
final class CommitteeStateSourceTest {

  private static Credential key(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.keyHash(hash);
  }

  @Test
  void anUnwiredSourceIsTheIdentityEverywhere() {
    CommitteeStateSource unwired = CommitteeStateSource.UNWIRED;
    assertFalse(unwired.wired());
    assertSame(ConstitutionalCommitteeState.UNKNOWN, unwired.current());
    assertNull(unwired.supplier());
    assertSame(CertState.EMPTY, unwired.decorate(CertState.EMPTY));
    assertNull(unwired.decorate((CertState) null));
    CertStateSource inner = (credentials, pools) -> CertState.EMPTY;
    assertSame(inner, unwired.decorate(inner));
    assertSame(
        CommitteeStateSource.UNWIRED,
        CommitteeStateSource.of((java.util.function.Supplier<ConstitutionalCommitteeState>) null));
  }

  @Test
  void aWiredSourceComposesTheCommitteeIntoEverySnapshot() {
    AtomicReference<ConstitutionalCommitteeState> live =
        new AtomicReference<>(ConstitutionalCommitteeState.of(Map.of(), Map.of(key(1), 5L)));
    CommitteeStateSource source = CommitteeStateSource.of(live::get);
    CertStateSource decorated = source.decorate((credentials, pools) -> CertState.EMPTY);

    CertState first = decorated.snapshot(List.of(), List.of());
    assertTrue(first.committee().isMember(key(1)));
    assertTrue(first.committee().known());

    // Read per snapshot: the trackers' later state reaches the next snapshot, not this one.
    live.set(
        ConstitutionalCommitteeState.of(Map.of(key(1), Optional.of(key(9))), Map.of(key(1), 5L)));
    CertState second = decorated.snapshot(List.of(), List.of());
    assertEquals(java.util.Set.of(key(9)), second.committee().authorizedHot());
    assertTrue(first.committee().authorizedHot().isEmpty(), "an earlier snapshot is unchanged");
  }

  @Test
  void aSourceThatReturnsNoSnapshotStaysNull() {
    CommitteeStateSource source = CommitteeStateSource.of(() -> ConstitutionalCommitteeState.EMPTY);
    assertNull(source.decorate((credentials, pools) -> null).snapshot(List.of(), List.of()));
  }
}
