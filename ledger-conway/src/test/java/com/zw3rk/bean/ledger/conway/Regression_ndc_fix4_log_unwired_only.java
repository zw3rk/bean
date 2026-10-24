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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * NDC-FIX4-LOG: {@code committeeForAdmission} logs {@code UNKNOWN_COMMITTEE_WARNED} only for a
 * genuinely {@link ConstitutionalCommitteeState.Posture#UNWIRED} committee. {@link
 * ConstitutionalCommitteeState#BOUNDARY_PENDING} and {@link ConstitutionalCommitteeState#FALLBACK}
 * are likewise unjudged (null view) but must not trip the "not wired" warning — they are transient
 * epoch-boundary states, not a missing wiring.
 */
final class Regression_ndc_fix4_log_unwired_only {

  private static AtomicBoolean warnedFlag() throws Exception {
    Field f = LedgerValidator.class.getDeclaredField("UNKNOWN_COMMITTEE_WARNED");
    f.setAccessible(true);
    return (AtomicBoolean) f.get(null);
  }

  private static ConstitutionalCommitteeState admit(LedgerValidator validator, Transaction tx)
      throws Exception {
    Method m =
        LedgerValidator.class.getDeclaredMethod(
            "committeeForAdmission", Transaction.class, String.class);
    m.setAccessible(true);
    return (ConstitutionalCommitteeState) m.invoke(validator, tx, "test");
  }

  private static LedgerValidator validatorWith(ConstitutionalCommitteeState committee) {
    LedgerValidator v = new LedgerValidator(Map.of(), new ProtocolParams(0, 0));
    v.setCertState(CertState.EMPTY.withCommittee(committee));
    return v;
  }

  private static Transaction tx() {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) 0x70);
    return new Transaction(
        id, List.of(), List.of(), 0, 0, 0, Certificates.NONE, Transaction.Collateral.NONE);
  }

  @Test
  void unwiredCommitteeWarnsOnce() throws Exception {
    warnedFlag().set(false);
    ConstitutionalCommitteeState view =
        admit(validatorWith(ConstitutionalCommitteeState.UNKNOWN), tx());
    assertNull(view, "an unwired committee is not judged");
    assertTrue(warnedFlag().get(), "the first unwired admission warns");
    admit(validatorWith(ConstitutionalCommitteeState.UNKNOWN), tx());
    assertTrue(warnedFlag().get(), "still warned (once per process)");
  }

  @Test
  void boundaryPendingCommitteeDoesNotWarn() throws Exception {
    warnedFlag().set(false);
    ConstitutionalCommitteeState view =
        admit(validatorWith(ConstitutionalCommitteeState.BOUNDARY_PENDING), tx());
    assertNull(view, "a boundary-pending committee is not judged either");
    assertFalse(warnedFlag().get(), "but it must not trip the 'not wired' warning");
  }

  @Test
  void fallbackCommitteeDoesNotWarn() throws Exception {
    warnedFlag().set(false);
    ConstitutionalCommitteeState view =
        admit(validatorWith(ConstitutionalCommitteeState.FALLBACK), tx());
    assertNull(view, "a fallback committee is not judged either");
    assertFalse(warnedFlag().get(), "but it must not trip the 'not wired' warning");
  }

  @Test
  void knownCommitteeIsJudgedAndSilent() throws Exception {
    warnedFlag().set(false);
    ConstitutionalCommitteeState committee = ConstitutionalCommitteeState.EMPTY;
    ConstitutionalCommitteeState view = admit(validatorWith(committee), tx());
    assertSame(committee, view, "a known committee is judged");
    assertFalse(warnedFlag().get(), "and never warns");
  }
}
