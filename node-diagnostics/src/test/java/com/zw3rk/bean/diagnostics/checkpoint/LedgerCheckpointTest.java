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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.protocols.Point;
import org.junit.jupiter.api.Test;

/**
 * Unit coverage for the {@link LedgerCheckpoint} record itself — the defensive-copy and
 * null-rejection contract CLAUDE.md requires of every {@code byte[]}-carrying record, independent
 * of {@link LedgerCheckpointStore}'s on-disk round trip (covered separately in {@code
 * LedgerCheckpointStoreTest}).
 */
final class LedgerCheckpointTest {

  private static Point samplePoint() {
    return Point.at(42L, new byte[] {1, 2, 3, 4});
  }

  @Test
  void constructorDefensivelyCopiesSigmaAndGovernance() {
    byte[] sigma = {1, 2, 3};
    byte[] governance = {4, 5, 6};

    LedgerCheckpoint cp = new LedgerCheckpoint(samplePoint(), sigma, governance);
    // Mutate the caller's original arrays after construction.
    sigma[0] = 99;
    governance[0] = 99;

    assertArrayEquals(new byte[] {1, 2, 3}, cp.sigma(), "sigma must not alias the caller's array");
    assertArrayEquals(
        new byte[] {4, 5, 6}, cp.governance(), "governance must not alias the caller's array");
  }

  @Test
  void fieldsRoundTripThroughTheAccessors() {
    Point p = samplePoint();
    byte[] sigma = {7, 8, 9};
    byte[] governance = {10, 11, 12};

    LedgerCheckpoint cp = new LedgerCheckpoint(p, sigma, governance);

    assertEquals(p, cp.settledPoint());
    assertArrayEquals(sigma, cp.sigma());
    assertArrayEquals(governance, cp.governance());
  }

  @Test
  void rejectsANullSettledPoint() {
    assertThrows(
        NullPointerException.class, () -> new LedgerCheckpoint(null, new byte[0], new byte[0]));
  }

  @Test
  void rejectsANullSigma() {
    assertThrows(
        NullPointerException.class, () -> new LedgerCheckpoint(samplePoint(), null, new byte[0]));
  }

  @Test
  void rejectsANullGovernance() {
    assertThrows(
        NullPointerException.class, () -> new LedgerCheckpoint(samplePoint(), new byte[0], null));
  }
}
