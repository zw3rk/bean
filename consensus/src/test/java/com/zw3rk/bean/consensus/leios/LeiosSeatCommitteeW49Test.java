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
 * distributed under the Apache License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * W49 seat keying (cardano-ledger {@code cf400247}, {@code State/Leios.hs:honouredKey} with the
 * #6290 sizes): a seated pool's seat carries the COMPRESSED form of its registered 192-byte key,
 * and no proof of possession is verified at seating — the registration rule already rejected bad
 * proofs and the state keeps none ({@code State/StakePool.hs:BlsKeyState}). Anything unusable seats
 * keyless (same no-shift discipline as a bad PoP below W49), and the cutoff is the same top-N count
 * as W42.
 */
final class LeiosSeatCommitteeW49Test {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BigInteger secret(int pool) {
    return BlsVote.secretKeyFromSeed(("bean-w49-seat-" + pool).getBytes());
  }

  private static byte[] poolId(int pool) {
    return filled(28, pool);
  }

  /** A W49 entry: 192-byte uncompressed key with a proof nobody will verify. */
  private static LeiosBlsStake entry(int pool, byte[] key192, byte[] proof96) {
    // Distinct σ per pool (descending with the pool number) so the cutoff order is total.
    return new LeiosBlsStake(poolId(pool), 1_000_000L * pool, 100 - pool, 100, key192, proof96);
  }

  private static LeiosParams paramsWithCommitteeSize(long committeeSize) {
    return new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, committeeSize, 10);
  }

  @BeforeEach
  void armW49() {
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W49);
  }

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  /** (+) A registered key seats KEYED with its 96-byte compressed form, proof ignored. */
  @Test
  void w49SeatsAValidKeyCompressedWithoutVerifyingTheProof() {
    BigInteger sk = secret(1);
    byte[] key192 = BlsVote.publicKeyW49(sk);
    assertEquals(BlsVote.PUBLIC_KEY_SIZE_W49, key192.length);
    // Garbage proof: under W49 seating must not look at it at all.
    LeiosBlsStake registered = entry(1, key192, filled(96, 0x5E));

    LeiosSeatCommittee.Seat seat =
        LeiosSeatCommittee.selectTopByCount(List.of(registered), 1, LeiosPrototype.W49)
            .seats()
            .get(0);

    assertTrue(seat.keyed(), "the seat must be KEYED, not keyless");
    assertArrayEquals(
        BlsVote.publicKey(sk), seat.verificationKey(), "the seat carries the compressed key");
    assertEquals(BlsVote.PUBLIC_KEY_SIZE, seat.verificationKey().length);
  }

  /** (+) The same selection through the (params, prototype) entry point agrees. */
  @Test
  void w49SelectViaParamsPrototypeAgrees() {
    List<LeiosBlsStake> dist = new ArrayList<>();
    for (int pool = 1; pool <= 4; pool++) {
      dist.add(entry(pool, BlsVote.publicKeyW49(secret(pool)), filled(96, pool)));
    }
    List<LeiosSeatCommittee.Seat> byCount =
        LeiosSeatCommittee.selectTopByCount(dist, 3, LeiosPrototype.W49).seats();
    List<LeiosSeatCommittee.Seat> byParams =
        LeiosSeatCommittee.select(dist, paramsWithCommitteeSize(3), LeiosPrototype.W49).seats();
    assertEquals(byCount.size(), byParams.size());
    for (int i = 0; i < byCount.size(); i++) {
      assertArrayEquals(byCount.get(i).poolId(), byParams.get(i).poolId());
      assertArrayEquals(byCount.get(i).verificationKey(), byParams.get(i).verificationKey());
    }
  }

  /** (−) An undecodable 192-byte key seats keyless — it shifts no seat above it. */
  @Test
  void w49MalformedKeySeatsKeyless() {
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.selectTopByCount(
            List.of(entry(1, filled(192, 0xBB), filled(96, 0xCC))), 1, LeiosPrototype.W49);
    assertEquals(1, committee.size(), "the seat is kept, only the key is dropped");
    assertFalse(committee.seats().get(0).keyed());
  }

  /** (−) A keyless registration stays keyless under W49 too. */
  @Test
  void w49KeylessEntryStaysKeyless() {
    LeiosBlsStake keyless = LeiosBlsStake.keyless(poolId(1), 1_000_000L, 99, 100);
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.selectTopByCount(List.of(keyless), 1, LeiosPrototype.W49);
    assertFalse(committee.seats().get(0).keyed());
  }

  /** (−) Under an armed W49 the entry sizes are 192/96 — the W42 sizes no longer decode. */
  @Test
  void w49EntrySizesAre192And96() {
    BigInteger sk = secret(2);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            entry(
                2,
                BlsVote.publicKey(sk),
                BlsVote.possessionProof(sk, LeiosPopDst.forPrototype(LeiosPrototype.W49))));
  }

  /**
   * (+) Catch-note: the two-argument select keeps the W42 keying — a valid proof seats KEYED with
   * the registered 96-byte key, and a garbage proof seats keyless. If the W42 default ever
   * delegated to the W49 rule, the garbage proof would seat keyed and this would fail.
   */
  @Test
  void w42TwoArgSelectStillVerifiesProofs() {
    LeiosPrototype.resetForTesting();
    try {
      BigInteger sk = secret(7);
      byte[] key96 = BlsVote.publicKey(sk);
      LeiosBlsStake valid =
          new LeiosBlsStake(
              poolId(7),
              1_000_000L,
              99,
              100,
              key96,
              BlsVote.possessionProof(sk, LeiosPopDst.forPrototype(LeiosPrototype.W42)));
      LeiosBlsStake garbage =
          new LeiosBlsStake(poolId(8), 1_000_000L, 98, 100, key96, filled(48, 0x5E));
      LeiosSeatCommittee committee =
          LeiosSeatCommittee.selectTopByCount(List.of(valid, garbage), 2);
      assertTrue(committee.seats().get(0).keyed(), "a verifying proof seats keyed");
      assertArrayEquals(key96, committee.seats().get(0).verificationKey());
      assertFalse(committee.seats().get(1).keyed(), "a garbage proof seats keyless");
    } finally {
      LeiosPrototype.arm(LeiosPrototype.W49);
    }
  }

  /**
   * (+) The W49 cutoff seats the same pools in the same order as W42: only the keying changed, not
   * the membership.
   */
  @Test
  void w49CutoffMatchesW42Membership() {
    LeiosPrototype.resetForTesting();
    List<LeiosBlsStake> w42 = new ArrayList<>();
    for (int pool = 1; pool <= 5; pool++) {
      BigInteger sk = secret(pool);
      w42.add(
          new LeiosBlsStake(
              poolId(pool),
              1_000_000L * pool,
              100 - pool,
              100,
              BlsVote.publicKey(sk),
              BlsVote.possessionProof(sk, LeiosPopDst.forPrototype(LeiosPrototype.W42))));
    }
    List<byte[]> w42Seated =
        LeiosSeatCommittee.selectTopByCount(w42, 3).seats().stream()
            .map(LeiosSeatCommittee.Seat::poolId)
            .toList();
    LeiosPrototype.arm(LeiosPrototype.W49);
    List<LeiosBlsStake> w49 = new ArrayList<>();
    for (int pool = 1; pool <= 5; pool++) {
      w49.add(entry(pool, BlsVote.publicKeyW49(secret(pool)), filled(96, pool)));
    }
    List<LeiosSeatCommittee.Seat> w49Seats =
        LeiosSeatCommittee.selectTopByCount(w49, 3, LeiosPrototype.W49).seats();
    assertEquals(w42Seated.size(), w49Seats.size());
    for (int i = 0; i < w42Seated.size(); i++) {
      assertArrayEquals(w42Seated.get(i), w49Seats.get(i).poolId(), "same pool at index " + i);
      assertTrue(w49Seats.get(i).keyed());
      assertEquals(BlsVote.PUBLIC_KEY_SIZE, w49Seats.get(i).verificationKey().length);
    }
  }
}
