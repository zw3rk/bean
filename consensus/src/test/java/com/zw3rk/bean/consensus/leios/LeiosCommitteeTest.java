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

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link LeiosCommittee} — Fait-Accompli stake-truncation selection + the quorum check.
 * Pure, freeze-independent; covers the happy path, deterministic ordering, and adversarial inputs.
 */
final class LeiosCommitteeTest {

  /** A 4-byte big-endian pool id, so {@code compareUnsigned} ordering is well-defined. */
  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static PoolStake pool(int id, long stake) {
    return new PoolStake(pid(id), stake);
  }

  @Test
  void truncatesToCoverageTarget() {
    // Stakes 100,80,60,40,20 (total 300); σ_c = 0.6 → threshold 180. Cumulative 100, then 180 ≥
    // 180.
    LeiosCommittee c =
        LeiosCommittee.select(
            List.of(pool(1, 100), pool(2, 80), pool(3, 60), pool(4, 40), pool(5, 20)), 60, 100);
    assertEquals(2, c.size());
    assertEquals(300, c.totalActiveStake());
    assertEquals(180, c.committeeStake());
    assertEquals(0, c.voterId(pid(1)).orElseThrow());
    assertEquals(1, c.voterId(pid(2)).orElseThrow());
    assertTrue(c.voterId(pid(3)).isEmpty());
  }

  @Test
  void fullCoverageTakesEveryStakedPool() {
    LeiosCommittee c = LeiosCommittee.select(List.of(pool(1, 10), pool(2, 5), pool(3, 1)), 1, 1);
    assertEquals(3, c.size());
    assertEquals(16, c.committeeStake());
  }

  @Test
  void ordersByStakeDescendingTieBrokenByPoolId() {
    // Equal stakes: pool id ascending breaks the tie, so pid(1) gets voter_id 0, pid(2) gets 1.
    LeiosCommittee c = LeiosCommittee.select(List.of(pool(2, 50), pool(1, 50)), 1, 1);
    assertEquals(0, c.voterId(pid(1)).orElseThrow());
    assertEquals(1, c.voterId(pid(2)).orElseThrow());
    assertEquals(50, c.member(0).orElseThrow().stake());
  }

  @Test
  void zeroStakePoolsNeverEnterCommittee() {
    LeiosCommittee c = LeiosCommittee.select(List.of(pool(1, 100), pool(2, 0)), 1, 1);
    assertEquals(1, c.size());
    assertTrue(c.voterId(pid(2)).isEmpty());
  }

  @Test
  void quorumMetAndNotMet() {
    // total 300; committee = top 4 (σ_c 0.9 → threshold 270; cumulative 100,180,240,280).
    LeiosCommittee c =
        LeiosCommittee.select(
            List.of(pool(1, 100), pool(2, 80), pool(3, 60), pool(4, 40), pool(5, 20)), 90, 100);
    assertEquals(4, c.size());
    assertTrue(c.allMembers(List.of(0, 1, 2)));
    // signers {0,1,2} = 240 ≥ 0.75·300 = 225 → quorum; {0,1} = 180 < 225 → no quorum.
    assertEquals(240, c.signedStake(List.of(0, 1, 2)));
    assertTrue(c.reachesQuorum(List.of(0, 1, 2), 3, 4));
    assertFalse(c.reachesQuorum(List.of(0, 1), 3, 4));
  }

  @Test
  void signedStakeRejectsNonMember() {
    LeiosCommittee c = LeiosCommittee.select(List.of(pool(1, 100), pool(2, 80)), 1, 1);
    assertFalse(c.allMembers(List.of(0, 5)));
    assertThrows(IllegalArgumentException.class, () -> c.signedStake(List.of(0, 5)));
  }

  @Test
  void duplicatePoolIdRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosCommittee.select(List.of(pool(1, 100), pool(1, 50)), 1, 1));
  }

  @Test
  void invalidCoverageRejected() {
    List<PoolStake> dist = List.of(pool(1, 100));
    assertThrows(IllegalArgumentException.class, () -> LeiosCommittee.select(dist, 0, 100));
    assertThrows(IllegalArgumentException.class, () -> LeiosCommittee.select(dist, 101, 100));
    assertThrows(IllegalArgumentException.class, () -> LeiosCommittee.select(dist, 1, 0));
  }

  @Test
  void emptyDistributionYieldsEmptyCommittee() {
    LeiosCommittee c = LeiosCommittee.select(List.of(), 3, 4);
    assertEquals(0, c.size());
    assertEquals(0, c.totalActiveStake());
    assertTrue(c.member(0).isEmpty());
  }
}
