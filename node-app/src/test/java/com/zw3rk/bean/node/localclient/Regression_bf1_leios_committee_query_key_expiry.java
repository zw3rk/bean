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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVotingKeys;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.node.genesis.GenesisStakeDistribution;
import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * BF-1 (LEIOS-W51 N8), the N2C observable: {@code GetLeiosCommittee} {@code [current, future]}
 * epoch by epoch, as the N8 committee-query recorded it from cardano-node 11.3.0.164 — the genesis
 * key ({@code bksRegisteredIn = 0}, {@code maxKeyAge = 3}) keyed in {@code current} for epochs 0-2,
 * the {@code future} (epoch 3) committee keyless from epoch 2, and {@code current} keyless ({@code
 * seatVKey: null}) from epoch 3. bean answered keyed in all of them.
 */
final class Regression_bf1_leios_committee_query_key_expiry {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAX_KEY_AGE = LeiosVotingKeys.maxKeyAgeEpochs(2, 30, 60);
  private static final String POOL = "6f1b079433f84acb8e4cc5faebae582d2e3fd7eeb13ee7111be91c9b";
  private static final String CRED = "229c1ef7ee70091be326d0ffc140d054a028864bd4a860aafd3a1b25";
  private static final BigInteger SK = BlsVote.secretKeyFromIetfKeygen(new byte[32]);

  @BeforeEach
  void armW49() {
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W49);
  }

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  @Test
  void n8CommitteeQueryTurnsKeylessOnTheUpstreamSchedule() {
    LedgerState ledger = new LedgerState();
    ledger.setLeiosPrototype(LeiosPrototype.W49);
    GenesisStakeDistribution.seedInto(ledger, ShelleyGenesisInjection.parse(genesis()));
    byte[] registered = BlsVote.canonicalPublicKeyW49(BlsVote.publicKeyW49(SK));
    // epoch -> {current keyed?, future keyed?}; upstream: honoured while epoch < 0 + 3.
    boolean[][] expected = {
      {true, true}, // 0: current 0, future 1
      {true, true}, // 1: current 1, future 2
      {true, false}, // 2: current 2, future 3 (keyless)
      {false, false}, // 3: current 3 keyless, future 4
      {false, false}, // 4
    };
    for (int epoch = 0; epoch < expected.length; epoch++) {
      if (epoch > 0) {
        ledger.tickEpoch();
      }
      W42StakingQueries.Committee committee =
          W42LedgerQueries.committee(ledger, e -> params(), MAX_KEY_AGE);
      assertNotNull(committee, "epoch " + epoch);
      assertSeat(committee.current(), expected[epoch][0], registered, epoch + " current");
      assertSeat(
          committee.future().orElseThrow(), expected[epoch][1], registered, epoch + " future");
    }
  }

  private static void assertSeat(
      List<W42StakingQueries.Seat> seats, boolean keyed, byte[] registered, String what) {
    assertEquals(1, seats.size(), what + ": the pool stays seated");
    if (keyed) {
      assertArrayEquals(registered, seats.get(0).verificationKey(), what + ": keyed");
    } else {
      assertNull(seats.get(0).verificationKey(), what + ": keyless (seatVKey null)");
    }
  }

  private static LeiosParams params() {
    return LeiosParams.fromDijkstraGenesis(
        1_000, 4_000, 7_000, 3, 3, 4, 40_000, 260_000, 524_288, 1_000);
  }

  private static String genesis() {
    String key =
        "{\"blsPubKey\": \""
            + HEX.formatHex(BlsVote.publicKeyW49(SK))
            + "\", \"blsPossessionProof\": \""
            + HEX.formatHex(BlsVote.possessionProofW49(SK, BlsVote.PopDst.POP_SUITE))
            + "\"}";
    return "{\"initialFunds\": {}, \"staking\": {\"pools\": {}, \"stake\": {}},"
        + " \"extraConfig\": {\"initialFunds\": {\"data\": {\""
        + "001c82bd289a68eadfcb0e6cb181aa84ea8eff7ab9155a2c4193f3906c"
        + CRED
        + "\": 900000000}}, \"stakeCredentials\": {\"data\": {\""
        + CRED
        + "\": \""
        + POOL
        + "\"}}, \"stakePools\": {\"data\": {\""
        + POOL
        + "\": {\"accountAddress\": {\"credential\": {\"keyHash\": \""
        + "3fee4e5565080db996687d2f57c4b44e8ffe0870c4cbb2251fe26e15"
        + "\"}, \"network\": \"Testnet\"}, \"blsKey\": "
        + key
        + ", \"cost\": 0, \"margin\": 0, \"metadata\": null, \"owners\": [], \"pledge\": 0,"
        + " \"poolId\": \""
        + POOL
        + "\", \"relays\": [], \"vrf\": \""
        + "df8f61e2b7e0793ccbc58463a1849fe89470a2c52a406345c4da4bac5585407a"
        + "\"}}}}}";
  }
}
