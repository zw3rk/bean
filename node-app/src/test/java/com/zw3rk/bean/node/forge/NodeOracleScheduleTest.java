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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Complete short Praos schedule from jormanager's Cardano reference package oracle corpus. Source:
 * AndrewWestberg/jormanager commit 85448bce84f44c7b1e097301fe6d3840316a589f,
 * src/test/resources/leaderlog/node-schedules.json (Apache-2.0); case 14. The fixture's all-zero
 * seed is expanded at runtime, so no private-key bytes are stored. Bean exposes a Praos-style VRF
 * schedule API. The same upstream corpus has a TPraos case with matching inputs but a different
 * result; Bean has no protocol-mode or overlay-slot input, so that case is not applicable.
 */
final class NodeOracleScheduleTest {

  private static byte[] nonce(String hex) {
    byte[] bytes = new byte[hex.length() / 2];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
    }
    return bytes;
  }

  private static long[] leaderSlots(LeadershipSchedule schedule, long from, long to) {
    return java.util.stream.LongStream.range(from, to)
        .filter(schedule::anyLeadsAt)
        .toArray();
  }

  private static LeadershipSchedule schedule(long first, long count, String eta) {
    byte[] syntheticSeed = new byte[Vrf.SEED_SIZE];
    byte[] sk = Vrf.keypairFromSeed(syntheticSeed).secretKey();
    return LeadershipSchedule.compute(
        1,
        first,
        first + count,
        nonce(eta),
        Ratio.of(1, 20),
        List.of(new LeadershipSchedule.PoolLeadershipInputs(sk, Ratio.of(1, 3))),
        1);
  }

  @Test
  void completePraosScheduleMatchesNodeOracle() {
    long from = 10_000_000;
    LeadershipSchedule schedule = schedule(from, 120, "00".repeat(32));
    assertArrayEquals(new long[] {10_000_054}, leaderSlots(schedule, from, from + 120));
    assertEquals(1, schedule.leaderSlotCount());
  }
}
