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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.sodium.Bls12381;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/** Shared deterministic fixtures for the Wave P1 Peras tests. */
final class PerasP1TestSupport {

  private PerasP1TestSupport() {}

  /** Ten pools, stakes 1000..100 in steps of 100 (distinct, so seat order is input order). */
  static final long[] STAKES = {1000, 900, 800, 700, 600, 500, 400, 300, 200, 100};

  static byte[] poolId(int index) {
    byte[] poolId = new byte[28];
    Arrays.fill(poolId, (byte) (index + 1));
    return poolId;
  }

  static BigInteger secretKey(int index) {
    return BlsVote.secretKeyFromSeed(
        ("peras-p1-test-key-" + index).getBytes(StandardCharsets.US_ASCII));
  }

  static byte[] publicKey(int index) {
    return BlsVote.publicKey(secretKey(index));
  }

  static Nonce epochNonce() {
    byte[] nonce = new byte[32];
    Arrays.fill(nonce, (byte) 0x5A);
    return new Nonce(nonce);
  }

  static List<PerasWfa.Entry> entries() {
    List<PerasWfa.Entry> entries = new ArrayList<>();
    for (int i = 0; i < STAKES.length; i++) {
      entries.add(
          new PerasWfa.Entry(
              poolId(i), BigInteger.valueOf(STAKES[i]), publicKey(i)));
    }
    return entries;
  }

  /** Committee over {@link #STAKES} with target 5: seats 0-2 persistent, seats 3+ candidates. */
  static PerasCommittee committee(NonPersistentWeightMode mode) {
    return PerasCommittee.of(10, epochNonce(), entries(), 5, mode);
  }

  static PerasCommittee committee() {
    return committee(NonPersistentWeightMode.SPEC_MODEL);
  }

  // ---- genuine finite off-subgroup / torsion points (M-2; DemoVoteKeyringDifferentialTest) -----

  private static final BigInteger FIELD_P =
      new BigInteger(
          "1a0111ea397fe69a4b1ba7b6434bacd764774b84f38512bf6730d2a0f6b0f6241eabfffeb153ffffb9fe"
              + "ffffffffaaab",
          16);

  /** A compressed G1 encoding that is on the curve but NOT in the prime-order subgroup. */
  static byte[] offSubgroupG1(Random rnd) {
    for (int tries = 0; tries < 100_000; tries++) {
      byte[] b = new byte[48];
      rnd.nextBytes(b);
      b[0] = (byte) (0x80 | (b[0] & 0x3f & ~0x40));
      byte[] x = b.clone();
      x[0] &= 0x1f;
      if (new BigInteger(1, x).compareTo(FIELD_P) >= 0) {
        continue;
      }
      try {
        Bls12381.g1Uncompress(b);
      } catch (RuntimeException failure) {
        if (String.valueOf(failure.getMessage()).contains("not in subgroup G1")) {
          return b;
        }
      }
    }
    throw new IllegalStateException("no off-subgroup G1 point found");
  }

  /** A compressed G2 encoding that is on the curve but NOT in the prime-order subgroup. */
  static byte[] offSubgroupG2(Random rnd) {
    for (int tries = 0; tries < 100_000; tries++) {
      byte[] b = new byte[96];
      rnd.nextBytes(b);
      b[0] = (byte) (0x80 | (b[0] & 0x3f & ~0x40));
      b[48] &= 0x1f;
      byte[] c1 = Arrays.copyOfRange(b, 0, 48);
      c1[0] &= 0x1f;
      byte[] c0 = Arrays.copyOfRange(b, 48, 96);
      if (new BigInteger(1, c1).compareTo(FIELD_P) >= 0
          || new BigInteger(1, c0).compareTo(FIELD_P) >= 0) {
        continue;
      }
      try {
        Bls12381.g2Uncompress(b);
      } catch (RuntimeException failure) {
        if (String.valueOf(failure.getMessage()).contains("not in subgroup G2")) {
          return b;
        }
      }
    }
    throw new IllegalStateException("no off-subgroup G2 point found");
  }

  /** Cofactor torsion {@code T1 = [r](offG1)} (finite, on-curve, off-subgroup). */
  static byte[] torsionG1(byte[] offG1) {
    BigInteger r = BlsVote.GROUP_ORDER;
    return Bls12381.g1Add(Bls12381.g1ScalarMul(offG1, r.subtract(BigInteger.ONE)), offG1);
  }

  /** Cofactor torsion {@code T2 = [r](offG2)} (finite, on-curve, off-subgroup). */
  static byte[] torsionG2(byte[] offG2) {
    BigInteger r = BlsVote.GROUP_ORDER;
    return Bls12381.g2Add(Bls12381.g2ScalarMul(offG2, r.subtract(BigInteger.ONE)), offG2);
  }

  static PerasBoostedBlock boostedBlock() {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0xBB);
    return PerasBoostedBlock.ofPoint(100, hash);
  }

  /**
   * The first round (searching upward from 1) in which both non-persistent seats 3 and 4 win a
   * sortition seat, with their forged votes for {@code boosted}. Deterministic: the VRF inputs
   * are fixed by the fixture keys, nonce and round.
   */
  record ForgedPair(PerasRoundNo roundNo, PerasVote seat3, PerasVote seat4) {}

  static ForgedPair forgeBothNonPersistent(PerasCommittee committee, PerasBoostedBlock boosted) {
    for (long round = 1; round < 10_000; round++) {
      PerasRoundNo roundNo = new PerasRoundNo(round);
      var vote3 =
          PerasVoteVerifier.forgeVoteIfEligible(committee, 3, secretKey(3), roundNo, boosted);
      var vote4 =
          PerasVoteVerifier.forgeVoteIfEligible(committee, 4, secretKey(4), roundNo, boosted);
      if (vote3.isPresent() && vote4.isPresent()) {
        return new ForgedPair(roundNo, vote3.get(), vote4.get());
      }
    }
    throw new AssertionError("no round found where seats 3 and 4 both win sortition");
  }
}
