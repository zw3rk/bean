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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * cardano-node 12.0.0 / cardano-ledger #6381: {@code queryLeiosCommittee} reports each seat's real
 * pool id — a seat is {@code [weight, StrictMaybe key, poolId]} (three fields) from {@code V12_0},
 * where upstream before #6381 filled a fake all-zero pool id. Below {@code V12_0} bean keeps its
 * legacy two-field seat, so a W51A (11.3 Musashi) answer is byte-unchanged. Decode accepts both
 * arities in every generation.
 */
final class Regression_node12_leios_committee_seat_pool_id {

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static W42StakingQueries.Committee committee(byte[] poolId) {
    return new W42StakingQueries.Committee(
        List.of(new W42StakingQueries.Seat(Ratio.of(1, 4), null, poolId)),
        Optional.of(List.of(new W42StakingQueries.Seat(Ratio.of(1, 2), filled(192, 0x07), poolId))));
  }

  @Test
  @DisplayName("(+) V12_0: seats encode three fields and round-trip the real pool id")
  void v12SeatCarriesPoolId() {
    LeiosPrototype.arm(LeiosPrototype.V12_0);
    byte[] poolId = filled(28, 0xAB);

    byte[] cbor = W42StakingQueries.encodeCommittee(committee(poolId));
    W42StakingQueries.Committee decoded = W42StakingQueries.decodeCommittee(cbor);

    assertArrayEquals(poolId, decoded.current().get(0).poolId());
    assertArrayEquals(poolId, decoded.future().orElseThrow().get(0).poolId());
    assertEquals(Ratio.of(1, 4), decoded.current().get(0).weight());
    assertNull(
        decoded.current().get(0).verificationKey(), "a keyless seat stays keyless at V12_0 too");
    assertArrayEquals(filled(192, 0x07), decoded.future().orElseThrow().get(0).verificationKey());
    // Deterministic re-encode: the decoded committee (pool ids carried) encodes identically.
    assertArrayEquals(cbor, W42StakingQueries.encodeCommittee(decoded));
  }

  @Test
  @DisplayName("(-) W51A: the legacy two-field seat is byte-unchanged and carries no pool id")
  void w51aSeatStaysTwoField() {
    LeiosPrototype.arm(LeiosPrototype.W51A);
    byte[] poolId = filled(28, 0xAB);

    byte[] cbor = W42StakingQueries.encodeCommittee(committee(poolId));
    W42StakingQueries.Committee decoded = W42StakingQueries.decodeCommittee(cbor);

    assertNull(decoded.current().get(0).poolId(), "W51A seats carry no pool id");
    // [ [ [1/4, []] ], [ [ [1/2, [key192]] ] ] ] with 2-field seats: 82 81 82 d8 1e 82 01 04 80 81 ...
    assertEquals(0x82, cbor[0] & 0xFF);
    assertTrue(cbor.length < 240, "two-field seats are shorter than three-field seats");
    assertArrayEquals(cbor, W42StakingQueries.encodeCommittee(decoded));
  }
}
