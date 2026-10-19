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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * NDC fix5 (R9): a {@link ConstitutionalCommitteeState} with a null posture is refused where it is
 * made. A null equals no constant: it is neither known nor withheld, i.e. silently an unwired view
 * (the forge would sign a committee transaction under it).
 */
final class ConstitutionalCommitteeStateFix5NullPostureTest {

  /** (-) The canonical constructor refuses a null posture. */
  @Test
  void aNullPostureIsRefused() {
    NullPointerException refused =
        assertThrows(
            NullPointerException.class,
            () ->
                new ConstitutionalCommitteeState(
                    Map.of(), Map.of(), (ConstitutionalCommitteeState.Posture) null));
    assertEquals("posture", refused.getMessage());
  }

  /** (+) The boolean constructor, the factories and the four constants are unaffected. */
  @Test
  void theOtherConstructionsAreUnaffected() {
    assertTrue(new ConstitutionalCommitteeState(Map.of(), Map.of(), true).known());
    assertFalse(new ConstitutionalCommitteeState(Map.of(), Map.of(), false).known());
    assertTrue(ConstitutionalCommitteeState.of(Map.of(), Map.of()).known());
    assertEquals(
        ConstitutionalCommitteeState.Posture.UNWIRED,
        ConstitutionalCommitteeState.UNKNOWN.posture());
    assertEquals(
        ConstitutionalCommitteeState.Posture.KNOWN, ConstitutionalCommitteeState.EMPTY.posture());
    assertTrue(ConstitutionalCommitteeState.BOUNDARY_PENDING.withheldFromForge());
    assertTrue(ConstitutionalCommitteeState.FALLBACK.withheldFromForge());
  }
}
