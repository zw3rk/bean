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
import com.zw3rk.bean.ledger.conway.Nonce;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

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
