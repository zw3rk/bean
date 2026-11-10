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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * An {@code EpochNo} is a {@code Word64} upstream, so a committee term at or above 2^63 (negative
 * as a Java {@code long}) is a long term, not an expired one: the signed {@code epoch <= term}
 * made such a member never count toward the committee's minimum size.
 */
final class Regression_govstate1385_committee_term_is_unsigned {

  /** (+) A term of 2^63 (and Long.MAX_VALUE + 1 .. 2^64-1) is still running. */
  @Test
  void aTermAtOrAbove2To63StillRuns() {
    assertTrue(LedgerAccountingGovernanceState.termRunning(5L, Long.MIN_VALUE)); // 2^63
    assertTrue(LedgerAccountingGovernanceState.termRunning(5L, -1L)); // 2^64 - 1
    assertTrue(LedgerAccountingGovernanceState.termRunning(Long.MAX_VALUE, Long.MIN_VALUE));
  }

  /** (-) A term below the epoch has expired; the boundary epoch is inclusive. */
  @Test
  void anExpiredTermDoesNotRunAndTheLastEpochIsInclusive() {
    assertFalse(LedgerAccountingGovernanceState.termRunning(6L, 5L));
    assertTrue(LedgerAccountingGovernanceState.termRunning(5L, 5L));
    assertTrue(LedgerAccountingGovernanceState.termRunning(0L, 5L));
  }
}
