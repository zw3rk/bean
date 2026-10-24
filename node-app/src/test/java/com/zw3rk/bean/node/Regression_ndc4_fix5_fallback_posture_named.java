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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * NDC fix5 (R9, names): two scenarios of existing tests whose method names predate fix4's FALLBACK
 * posture ({@code theLiveFallbackIsCountedAndLoggedAtWarning}, {@code
 * withoutAConsistentPointTheLiveViewIsUsed}) say "live" for what is now the {@code FALLBACK}
 * posture. The old methods are left as they are (existing tests are not edited); these restate
 * their two scenarios under their correct names.
 */
final class Regression_ndc4_fix5_fallback_posture_named {

  private static final Credential OLD_COLD = Credential.keyHash(filled(28, 0xC0));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  /** (-) A parent point the committee view did not retain: FALLBACK, counted, logged at WARNING. */
  @Test
  void anUnretainedParentPointYieldsTheFallbackPostureCountedAndLoggedAtWarning() {
    ConstitutionalCommitteeState live =
        ConstitutionalCommitteeState.of(Map.of(), Map.of(OLD_COLD, 1L));
    CommitteeStateSource source = CommitteeStateSource.of(() -> live, p -> Optional.empty());
    CertStateSource inner = (credentials, pools) -> CertState.EMPTY;

    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    PrintStream savedErr = System.err;
    CertState state;
    try {
      System.setErr(new PrintStream(errBuf, true));
      state = source.decorateAtParent(inner, () -> point(15)).snapshot(List.of(), List.of());
    } finally {
      System.setErr(savedErr);
    }

    assertEquals(ConstitutionalCommitteeState.FALLBACK, state.committee());
    assertTrue(state.committee().withheldFromForge());
    assertEquals(1, source.fallbackCount());
    assertEquals(0, source.pendingCount(), "a miss is not a pending view");
    assertTrue(
        errBuf.toString().contains("committee view not retained"),
        "the miss is logged at WARNING:\n" + errBuf);
  }

  /** (-) No consistent parent pair (the applied point moves under the read): FALLBACK. */
  @Test
  void aMovingAppliedPointYieldsTheFallbackPostureNotTheLiveView() {
    ConstitutionalCommitteeState live =
        ConstitutionalCommitteeState.of(Map.of(), Map.of(OLD_COLD, 1L));
    CommitteeStateSource source =
        CommitteeStateSource.of(() -> live, p -> Optional.of(ConstitutionalCommitteeState.EMPTY));
    AtomicLong reads = new AtomicLong();

    CertState moving =
        source
            .decorateAtParent(
                (credentials, pools) -> CertState.EMPTY, () -> point(reads.incrementAndGet()))
            .snapshot(List.of(), List.of());

    assertEquals(ConstitutionalCommitteeState.FALLBACK, moving.committee());
    assertEquals(1, source.fallbackCount());
  }
}
