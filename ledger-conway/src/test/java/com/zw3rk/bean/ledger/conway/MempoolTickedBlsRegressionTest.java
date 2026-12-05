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
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The forge's ticked boundary must judge BLS-key uniqueness against the ticked state, like VRF.
 * Before the fix {@code atTickedBoundary} kept the unticked {@code poolBlsKeyHashSource}: when an
 * epoch transition retired a pool (or a re-registration moved its BLS key), a forge packing a
 * registration that reuses the released key was refused against the stale pre-boundary owner.
 */
final class MempoolTickedBlsRegressionTest {

  private static final String RELEASED_HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final String OTHER_HASH =
      "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
  private static final String RETIRED_POOL = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
  private static final String NEW_POOL = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
  private static final String HOLDER_POOL = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccc";

  @Test
  void tickedBoundarySeesReleasedBlsKeyInsteadOfTheUntickedOwner() {
    // The unticked source still names the pre-boundary owner of the released key.
    Mempool.ForgeValidationState parent =
        parentState((blsHex, exclude) -> Optional.of(RETIRED_POOL));
    // The boundary retired that pool: the ticked state answers that nobody else holds the key.
    TickedLedgerView view =
        tickedView(Map.of(new TickedLedgerView.BlsQuery(RELEASED_HASH, NEW_POOL), Optional.empty()));
    Mempool.ForgeValidationState ticked = parent.atTickedBoundary(view);
    assertEquals(
        Optional.empty(),
        ticked.poolBlsKeyHashSource().owner(RELEASED_HASH, NEW_POOL),
        "the boundary released the key: the forge must not refuse against the unticked owner");
  }

  @Test
  void tickedBoundaryKeepsTheTickedBlsOwner() {
    Mempool.ForgeValidationState parent =
        parentState((blsHex, exclude) -> Optional.of(RETIRED_POOL));
    TickedLedgerView view =
        tickedView(
            Map.of(new TickedLedgerView.BlsQuery(OTHER_HASH, NEW_POOL), Optional.of(HOLDER_POOL)));
    Mempool.ForgeValidationState ticked = parent.atTickedBoundary(view);
    assertEquals(
        Optional.of(HOLDER_POOL),
        ticked.poolBlsKeyHashSource().owner(OTHER_HASH, NEW_POOL));
  }

  @Test
  void nullBlsSourceStaysInertAcrossTheBoundary() {
    Mempool.ForgeValidationState parent = parentState(null);
    TickedLedgerView view = tickedView(Map.of());
    assertNull(parent.atTickedBoundary(view).poolBlsKeyHashSource());
  }

  private static Mempool.ForgeValidationState parentState(
      LedgerValidator.PoolBlsKeyHashSource bls) {
    return new Mempool.ForgeValidationState(
        Map.of(),
        new ProtocolParams(0, 0),
        null,
        false,
        null,
        false,
        0,
        null,
        null,
        12,
        null,
        bls,
        null,
        null,
        5L,
        null,
        4L,
        -1L,
        null,
        null,
        0);
  }

  private static TickedLedgerView tickedView(
      Map<TickedLedgerView.BlsQuery, Optional<String>> blsOwners) {
    return new TickedLedgerView(
        4L,
        5L,
        new RewardAccountView.Accounts(Set.of(), Map.of(), 0, Set.of()),
        CertState.EMPTY,
        Map.of(),
        blsOwners,
        OptionalLong.empty(),
        false,
        Set.of(),
        false);
  }
}
