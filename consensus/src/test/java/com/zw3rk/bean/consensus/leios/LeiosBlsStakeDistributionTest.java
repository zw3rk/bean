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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The committee input's one invariant: {@code Σ(entries.stake()) ≤ totalActiveStake}.
 *
 * <p>A shortfall is the PRODUCTION case — {@code StakeSnapshots.distributionOf} totals every pool
 * before dropping the ones with no VRF key at the freeze — and is why the total has to travel
 * separately at all. An excess cannot be a ledger state, and a denominator below its own numerators
 * would certify every quorum, so it is refused at construction.
 */
final class LeiosBlsStakeDistributionTest {

  private static byte[] poolId(int n) {
    byte[] id = new byte[28];
    id[27] = (byte) n;
    return id;
  }

  /** One keyless entry — the key plays no part in this type's invariant. */
  private static LeiosBlsStake entry(int n, long stake) {
    return LeiosBlsStake.keyless(poolId(n), stake, stake, Math.max(stake, 1));
  }

  /** (+) THE PRODUCTION SHAPE: the ledger filtered pools out, so Σ(listed) is strictly smaller. */
  @Test
  @DisplayName("(+) listed stake below the total is the ordinary case, not an error")
  void aShortfallIsTheProductionCase() {
    LeiosBlsStakeDistribution d =
        new LeiosBlsStakeDistribution(List.of(entry(1, 99), entry(2, 300)), 401);
    assertEquals(401, d.totalActiveStake(), "the ledger's total, carried verbatim");
    assertEquals(2, d.size());
    assertFalse(d.isEmpty());
  }

  /** (+) The degenerate case where nothing was filtered out. */
  @Test
  @DisplayName("(+) listed stake equal to the total is allowed")
  void anExactTotalIsAllowed() {
    assertEquals(
        400,
        new LeiosBlsStakeDistribution(List.of(entry(1, 100), entry(2, 300)), 400)
            .totalActiveStake());
  }

  /**
   * (-) An excess means the entries and the total came from different ledger states. Carried
   * forward it would put the quorum denominator BELOW its own numerators, which certifies anything.
   */
  @Test
  @DisplayName("(-) listed stake above the total is a malformed distribution")
  void anExcessIsRejected() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> new LeiosBlsStakeDistribution(List.of(entry(1, 100), entry(2, 300)), 399));
    assertTrue(e.getMessage().contains("400"), e.getMessage());
    assertTrue(e.getMessage().contains("399"), e.getMessage());
  }

  /** (-) A negative total is not a stake quantity. */
  @Test
  @DisplayName("(-) a negative total is rejected")
  void aNegativeTotalIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosBlsStakeDistribution(List.of(entry(1, 0)), -1));
  }

  /**
   * (+) Zero-stake pools are seated (WP12: {@code calculatePoolDistr'} keeps a snapshot pool with
   * delegators even at stake 0), so a non-empty distribution totalling zero is well-formed.
   */
  @Test
  @DisplayName("(+) zero-stake entries against a zero total are well-formed")
  void zeroStakeEntriesAreWellFormed() {
    LeiosBlsStakeDistribution d =
        new LeiosBlsStakeDistribution(List.of(entry(1, 0), entry(2, 0)), 0);
    assertEquals(0, d.totalActiveStake());
    assertEquals(2, d.size(), "the seats exist even though the stake does not");
    assertFalse(d.isEmpty(), "empty means NO ENTRIES — a failed join — never 'no stake'");
  }

  /** (-) Stake that overflows a long is refused loudly rather than wrapping into a small total. */
  @Test
  @DisplayName("(-) an overflowing sum throws instead of wrapping")
  void anOverflowingSumThrows() {
    assertThrows(
        ArithmeticException.class,
        () ->
            new LeiosBlsStakeDistribution(
                List.of(entry(1, Long.MAX_VALUE), entry(2, Long.MAX_VALUE)), Long.MAX_VALUE));
  }

  /** (+) The entry list is copied at construction; the caller cannot mutate it afterwards. */
  @Test
  @DisplayName("(+) the entries are defensively copied")
  void theEntriesAreDefensivelyCopied() {
    List<LeiosBlsStake> mutable = new ArrayList<>(List.of(entry(1, 100)));
    LeiosBlsStakeDistribution d = new LeiosBlsStakeDistribution(mutable, 400);
    mutable.add(entry(2, 300));
    assertEquals(1, d.size(), "the distribution kept its own copy");
  }

  /**
   * (+) The test-only factory sums, and is named so that summing is never what a caller reaches for
   * by accident — summing the listed pools is the exact defect this type exists to prevent.
   */
  @Test
  @DisplayName("(+) withSummedTotalForTesting totals the entries it was given")
  void theTestFactorySums() {
    assertEquals(
        400,
        LeiosBlsStakeDistribution.withSummedTotalForTesting(List.of(entry(1, 100), entry(2, 300)))
            .totalActiveStake());
    assertTrue(
        LeiosBlsStakeDistribution.withSummedTotalForTesting(List.of()).isEmpty(),
        "and an empty list stays empty, with a zero total");
  }
}
