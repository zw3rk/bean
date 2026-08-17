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
package com.zw3rk.bean.consensus.leios.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.leios.LeiosCommittee.SeatOrder;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ouroboros-leios#1010: the committee seat order inverts, and bean must be able to follow — but not
 * before the network does.
 *
 * <p>Upstream deletes {@code mkCommitteeEveryoneVotes} ({@code sortOn voterWeight}, ascending) and
 * replaces it with {@code selectCommitteeByStake}:
 *
 * <pre>{@code
 * selectCommitteeByStake target = go 0 . sortOn (Down . snd)
 * }</pre>
 *
 * — stake <b>descending</b>, taking the shortest prefix whose cumulative stake reaches σ_c. The
 * resulting list order <em>is</em> the seat order, so every {@code voter_id} changes.
 *
 * <p><b>Why the default must stay ASCENDING.</b> {@code voter_id} names a pool positionally, so a
 * direction disagreement makes bean's votes resolve to the wrong key at every peer and vice versa —
 * nothing verifies in either direction. #1010's PRs were still OPEN and unmerged on 2026-08-08, so
 * the live testnet runs the ascending rule; flipping unconditionally would break voting today.
 * The flag exists so the flip is a deploy-time decision taken in lockstep with the testnet
 * rollout.
 */
final class Regression_1010_committee_seat_order {

  private static byte[] poolId(byte fill) {
    byte[] p = new byte[28];
    java.util.Arrays.fill(p, fill);
    return p;
  }

  /** Four pools with distinct stake, deliberately supplied in neither sorted order. */
  private static List<PoolStake> distribution() {
    return List.of(
        new PoolStake(poolId((byte) 0x0C), 30L, 30, 100), // "C"
        new PoolStake(poolId((byte) 0x0A), 10L, 10, 100), // "A" — smallest
        new PoolStake(poolId((byte) 0x0D), 40L, 40, 100), // "D" — largest
        new PoolStake(poolId((byte) 0x0B), 20L, 20, 100)); // "B"
  }

  private static String seatOrderOf(LeiosCommittee c) {
    return c.members().stream()
        .map(m -> String.valueOf(m.poolId()[0]))
        .collect(Collectors.joining(","));
  }

  @Test
  @DisplayName("(+) default is ASCENDING — unchanged from what the live testnet runs today")
  void defaultSeatOrderIsAscendingAndUnchanged() {
    assertEquals(
        SeatOrder.ASCENDING,
        LeiosCommittee.configuredSeatOrder(),
        "the compiled default must remain the pre-#1010 rule until the testnet flips");

    LeiosCommittee c = LeiosCommittee.select(distribution(), 1, 1);
    assertEquals("10,11,12,13", seatOrderOf(c), "seats run smallest-stake first (ids A,B,C,D)");
    for (int i = 0; i < c.members().size(); i++) {
      assertEquals(i, c.members().get(i).voterId(), "voter_id is the position in that order");
    }
  }

  @Test
  @DisplayName("(−) DESCENDING reverses the seats — every voter_id changes, as #1010 requires")
  void descendingSeatOrderMatchesUpstream1010() {
    LeiosCommittee asc = LeiosCommittee.select(distribution(), 1, 1, SeatOrder.ASCENDING);
    LeiosCommittee desc = LeiosCommittee.select(distribution(), 1, 1, SeatOrder.DESCENDING);

    assertEquals(
        "13,12,11,10", seatOrderOf(desc), "seats run largest-stake first (ids D,C,B,A)");
    assertEquals(asc.size(), desc.size(), "σ_c = 1 seats everyone either way");
    assertNotEquals(
        seatOrderOf(asc),
        seatOrderOf(desc),
        "the two rules are NOT interchangeable — this is exactly why the flip must be coordinated");

    // The concrete hazard, stated as an assertion: the same pool holds a different voter_id.
    byte[] smallest = poolId((byte) 0x0A);
    int ascId = idOf(asc, smallest);
    int descId = idOf(desc, smallest);
    assertEquals(0, ascId, "smallest pool is seat 0 under the old rule");
    assertEquals(3, descId, "and the LAST seat under #1010 — a vote signed for one is invalid at the other");
  }

  @Test
  @DisplayName("the pool-id tie-break stays ASCENDING in both directions (upstream's stable sort)")
  void tiesKeepPoolIdAscendingInBothDirections() {
    List<PoolStake> tied =
        List.of(
            new PoolStake(poolId((byte) 0x0B), 10L, 10, 100),
            new PoolStake(poolId((byte) 0x0A), 10L, 10, 100));
    assertEquals(
        "10,11",
        seatOrderOf(LeiosCommittee.select(tied, 1, 1, SeatOrder.ASCENDING)),
        "equal stake ⇒ pool id ascending");
    assertEquals(
        "10,11",
        seatOrderOf(LeiosCommittee.select(tied, 1, 1, SeatOrder.DESCENDING)),
        "…and still ascending under #1010: upstream sortOn is stable over Map.elems (key order)");
  }

  @Test
  @DisplayName("an unrecognised -D value falls back to ASCENDING rather than guessing")
  void unrecognisedPropertyIsSafe() {
    assertEquals(SeatOrder.ASCENDING, SeatOrder.parse(null));
    assertEquals(SeatOrder.ASCENDING, SeatOrder.parse(""));
    assertEquals(SeatOrder.ASCENDING, SeatOrder.parse("  "));
    assertEquals(SeatOrder.ASCENDING, SeatOrder.parse("sideways"));
    assertEquals(SeatOrder.DESCENDING, SeatOrder.parse("descending"));
    assertEquals(SeatOrder.DESCENDING, SeatOrder.parse("  DESC  "));
  }

  private static int idOf(LeiosCommittee c, byte[] pool) {
    return c.members().stream()
        .filter(m -> java.util.Arrays.equals(m.poolId(), pool))
        .findFirst()
        .orElseThrow()
        .voterId();
  }
}
