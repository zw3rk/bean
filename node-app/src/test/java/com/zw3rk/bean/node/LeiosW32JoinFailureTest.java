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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosW32;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@code BEAN-ADR-20260817-10} — a Leios w32 {@code leios_key} join failure must not revert to the
 * legacy committee.
 *
 * <p>{@code leiosW32Distribution} used to swallow a join failure into {@code List.of()}. {@code
 * LeiosProducerService.buildCommitteeState} reads an empty w32 list as "no w32 data available" and
 * selects the <b>legacy</b> committee — ascending-weight seat order and pool-id-derived keys —
 * while the network is on descending-σ order with registered keys. Because a vote names its seat by
 * index alone, that re-seats every pool and re-keys every seat, and bean keeps <em>emitting</em>
 * votes under semantics the network no longer implements. The refresher re-runs the join at every
 * epoch boundary, so it could also happen mid-run.
 *
 * <p>The fix stops overloading the empty list: a join <em>failure</em> is now distinct from an
 * empty join, and under the gate it makes the producer non-voting instead of legacy-voting. These
 * tests pin that decision.
 */
final class LeiosW32JoinFailureTest {

  private static LeiosBlsStake seat(int poolByte) {
    byte[] poolId = new byte[28];
    java.util.Arrays.fill(poolId, (byte) poolByte);
    return LeiosBlsStake.keyless(poolId, 1, 2);
  }

  /** A join FAILURE, as {@code leiosW32Distribution} now reports one. */
  private static final Optional<List<LeiosBlsStake>> JOIN_FAILED = Optional.empty();

  // ---- (-) under the gate, a failed join must not become "no w32 data"
  // ------------------------

  /**
   * (-) The finding. With the gate enforced and the join failed, the producer input must be empty —
   * "do not vote" — never an empty list, which {@code LeiosProducerService} would read as "no w32
   * data" and answer with the legacy committee.
   */
  @Test
  @DisplayName(
      "(-) an enforced gate + a failed join yields NO producer input, not a legacy fallback")
  void anEnforcedGateWithAFailedJoinRefusesToVote() {
    Optional<List<LeiosBlsStake>> input = FullNodeMain.leiosW32ProducerInput(JOIN_FAILED, true);

    assertTrue(input.isEmpty(), "the producer must not be built/refreshed at all");
    assertFalse(
        input.isPresent() && input.get().isEmpty(),
        "an EMPTY LIST is exactly the fail-open: LeiosProducerService reads it as 'no w32 data'"
            + " and selects the legacy committee");
  }

  // ---- (+) everything else is unchanged
  // --------------------------------------------------------

  /**
   * (+) With the gate OFF the value is ignored by {@code LeiosProducerService} entirely, so a
   * failed join still passes through as an empty list and behaviour is exactly as before. The fix
   * must not take Leios production down on a network that is not on w32.
   */
  @Test
  @DisplayName("(+) with the gate off, a failed join still passes through as an empty list")
  void withTheGateOffAFailedJoinIsHarmless() {
    Optional<List<LeiosBlsStake>> input = FullNodeMain.leiosW32ProducerInput(JOIN_FAILED, false);

    assertTrue(input.isPresent(), "Leios production must not be disabled when w32 is not enforced");
    assertEquals(List.of(), input.get(), "and the ignored value is the empty list, as before");
  }

  /**
   * (+) A join that SUCCEEDED is passed through untouched under either gate setting — including a
   * genuinely empty result, which means an empty distribution rather than a failure and is {@code
   * LeiosProducerService}'s own case to handle.
   */
  @Test
  @DisplayName("(+) a successful join is passed through unchanged, empty or not")
  void aSuccessfulJoinIsPassedThroughUnchanged() {
    List<LeiosBlsStake> joined = List.of(seat(0xA1), seat(0xA2));

    for (boolean enforced : new boolean[] {true, false}) {
      assertSame(
          joined,
          FullNodeMain.leiosW32ProducerInput(Optional.of(joined), enforced).orElseThrow(),
          "a successful join must reach the producer untouched (enforced=" + enforced + ")");
      assertEquals(
          List.of(),
          FullNodeMain.leiosW32ProducerInput(Optional.of(List.of()), enforced).orElseThrow(),
          "an empty join is an empty DISTRIBUTION, not a failure (enforced=" + enforced + ")");
    }
  }

  /**
   * (+) The gate this keys off is the shared owner gate, default off — so nothing here changes a
   * node's behaviour until the owner enables w32.
   */
  @Test
  @DisplayName("(+) the gate is the shared w32 owner gate and is default off")
  void theGateIsTheSharedOwnerGateAndDefaultOff() {
    assertEquals("cardano.bean.leios.w32.enforce", LeiosW32.ENFORCE_PROPERTY);
    assertFalse(
        Boolean.getBoolean(LeiosW32.ENFORCE_PROPERTY),
        "no test may leave the w32 gate enabled for the JVM");
  }
}
