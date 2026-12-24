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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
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

  /**
   * End-to-end under {@code V12_0}: {@link W42LedgerQueries#committee} over a real {@link
   * LedgerState} seats the delegated pools in {@code PoolDistr} order with their real pool ids,
   * and the zero-delegator pool — registered and frozen into the set snapshot, but with no
   * delegator — is absent (under {@code W51A} it would take the third seat at weight 0).
   */
  @Test
  @DisplayName("(+) V12_0 end-to-end: committee() seats real PoolDistr pools, zero-delegator absent")
  void committeeEndToEndUnderV12_0() {
    LeiosPrototype.arm(LeiosPrototype.V12_0);
    byte[] poolA = filled(28, 0xA1);
    byte[] poolB = filled(28, 0xA2);
    byte[] poolZ = filled(28, 0xA3);
    String hexA = java.util.HexFormat.of().formatHex(poolA);
    String hexB = java.util.HexFormat.of().formatHex(poolB);
    String hexZ = java.util.HexFormat.of().formatHex(poolZ);
    Credential delegatorA = Credential.keyHash(filled(28, 0xB1));
    Credential delegatorB = Credential.keyHash(filled(28, 0xB2));

    java.util.function.Supplier<PoolParameters> keyedParams =
        () -> {
          byte[] key192 = BlsVote.publicKeyW49(BlsVote.secretKeyFromSeed(new byte[] {0x77}));
          return new PoolParameters(
                  1_000L, 340L, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x55)), List.of())
              .withLeiosKey(
                  Optional.of(PoolParameters.encodeBlsKeyW49(key192, filled(96, 0x5E))));
        };
    StakeSnapshot set =
        new StakeSnapshot(
            Map.of(delegatorA, 100L, delegatorB, 50L),
            Map.of(delegatorA, poolA, delegatorB, poolB),
            Map.of(hexA, filled(32, 0x22), hexB, filled(32, 0x23), hexZ, filled(32, 0x24)),
            Map.of(hexA, keyedParams.get(), hexB, keyedParams.get(), hexZ, keyedParams.get()));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    LedgerState ledger = new LedgerState();
    ledger.setLeiosPrototype(LeiosPrototype.V12_0);
    ledger.seedSnapshots(empty, set, empty, 5L);

    LeiosParams params = new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, 3, 1);
    W42StakingQueries.Committee committee =
        W42LedgerQueries.committee(ledger, epoch -> params, 374L);
    assertNotNull(committee, "the committee query answers under V12_0");

    List<W42StakingQueries.Seat> seats = committee.current();
    assertEquals(2, seats.size(), "only the delegated pools are candidates (#6381)");
    assertArrayEquals(poolA, seats.get(0).poolId(), "heaviest pool first, real pool id");
    assertArrayEquals(poolB, seats.get(1).poolId());
    assertEquals(Ratio.of(2, 3), seats.get(0).weight());
    assertEquals(Ratio.of(1, 3), seats.get(1).weight());
    assertEquals(
        192, seats.get(0).verificationKey().length, "W49-style registered key, canonicalised");

    // The seats carry exactly the PoolDistr pools (seat order is stake order, asserted
    // above; PoolDistr order is the snapshot map's), and the wire form carries the ids at V12_0.
    var distr = ledger.leiosCommitteeDistributionForEpoch(5L).orElseThrow();
    assertEquals(2, distr.pools().size());
    assertEquals(
        java.util.Set.of(hexA, hexB),
        distr.pools().stream()
            .map(p -> java.util.HexFormat.of().formatHex(p.poolId()))
            .collect(java.util.stream.Collectors.toSet()),
        "the candidate PoolDistr is exactly the two delegated pools");
    var decoded =
        W42StakingQueries.decodeCommittee(
            W42StakingQueries.encodeCommittee(committee, LeiosPrototype.V12_0));
    assertArrayEquals(poolA, decoded.current().get(0).poolId());
    assertArrayEquals(poolB, decoded.current().get(1).poolId());
  }
}
