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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * ZD155: {@code rollbackTo} past the retained checkpoint window used to restore the seed while
 * still advancing {@code currentPoint} (state/point desync). It now throws and changes nothing; a
 * rollback of exactly {@code maxHistory} blocks (k) remains restorable.
 */
final class Regression_zd155_certstate_rollback_past_history {

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint pt(int slot) {
    return new LedgerPoint(slot, fill(32, slot));
  }

  private static Credential cred(int b) {
    return new Credential(false, fill(28, b));
  }

  /** Window 3; blocks at slots 1..6, block n registers stake key n. */
  private static CertStateTracker filled() {
    CertStateTracker t =
        new CertStateTracker(
            CertState.EMPTY, () -> new ProtocolParams(0, 0, 2_000_000, 500_000_000), 3);
    for (int n = 1; n <= 6; n++) {
      t.foldCerts(
          new Certificates(
              0, 0, false, 0, 0, List.of(new Cert.RegStaking(cred(n), OptionalLong.empty()))));
      t.commitCheckpoint(pt(n));
    }
    return t;
  }

  @Test
  void aRollbackOfExactlyTheWindowDepthRestoresThatState() {
    CertStateTracker t = filled();
    t.rollbackTo(pt(3)); // 3 blocks back from tip 6
    assertEquals(pt(3), t.appliedPoint().orElseThrow());
    assertTrue(t.state().isStakeRegistered(cred(3)));
    assertTrue(!t.state().isStakeRegistered(cred(4)));
  }

  @Test
  void aRollbackPastTheRetainedWindowFailsLoudAndChangesNothing() {
    CertStateTracker t = filled();
    CertState before = t.state();
    assertThrows(IllegalStateException.class, () -> t.rollbackTo(pt(1)));
    assertEquals(pt(6), t.appliedPoint().orElseThrow(), "point must not advance on a refusal");
    assertEquals(before, t.state(), "state must not be replaced by the seed");
  }
}
