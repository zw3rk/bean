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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import org.junit.jupiter.api.Test;

final class N2nResponderSessionTest {

  @Test
  void transactionAndPointOwnTheirBytes() {
    byte[] hash = new byte[32];
    hash[0] = 1;
    hash[1] = 2;
    hash[2] = 3;
    byte[] cbor = {4, 5, 6};
    N2nResponderSession.Point point = N2nResponderSession.Point.at(7, hash);
    N2nResponderSession.Event.Transaction event =
        new N2nResponderSession.Event.Transaction(cbor, Instant.EPOCH);

    hash[0] = 9;
    cbor[0] = 9;
    point.hash()[1] = 9;
    event.rawCbor()[1] = 9;

    byte[] expectedHash = new byte[32];
    expectedHash[0] = 1;
    expectedHash[1] = 2;
    expectedHash[2] = 3;
    assertArrayEquals(expectedHash, point.hash());
    assertArrayEquals(new byte[] {4, 5, 6}, event.rawCbor());
  }

  @Test
  void immutableSnapshotRejectsImpossibleConnectionCounts() {
    assertThrows(
        IllegalArgumentException.class, () -> new N2nResponderSession.Snapshot(2, 1, 1, 0, true));
    assertThrows(
        IllegalArgumentException.class, () -> new N2nResponderSession.Snapshot(0, 2, 3, 0, true));
    assertEquals(
        new N2nResponderSession.Snapshot(1, 2, 2, 4, true),
        new N2nResponderSession.Snapshot(1, 2, 2, 4, true));
  }

  @Test
  void originIsTheOnlyNegativeSlotPoint() {
    assertEquals(N2nResponderSession.Point.origin(), N2nResponderSession.Point.origin());
    assertThrows(
        IllegalArgumentException.class, () -> new N2nResponderSession.Point(-1, new byte[] {1}));
    assertThrows(
        IllegalArgumentException.class, () -> new N2nResponderSession.Point(-2, new byte[0]));
    assertThrows(
        IllegalArgumentException.class, () -> new N2nResponderSession.Point(0, new byte[0]));
    assertThrows(
        IllegalArgumentException.class, () -> new N2nResponderSession.Point(0, new byte[31]));
  }
}
