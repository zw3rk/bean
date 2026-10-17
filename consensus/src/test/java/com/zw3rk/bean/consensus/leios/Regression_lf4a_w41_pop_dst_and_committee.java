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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LF4a (w41 batch 1): rc-2026w41 keeps w36's proof-of-possession tag and committee cutoff, so W41
 * maps to {@link BlsVote.PopDst#POP_SUITE} and to the top-N-by-count committee.
 *
 * <p>The rules: the PoP tag is {@code popDST}, {@code "BLS_POP_" <> curveSchemeName proxy <>
 * "_XMD:SHA-256_SSWU_RO_POP_"} at cardano-base {@code c1e1ed8d} ({@code
 * cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:267-269}, curve names {@code
 * :254-258}), the same two strings w36's cardano-base {@code fbfb3f05} spells out at {@code
 * :255-259}. The committee is {@code seatedLeiosCandidates} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/LeiosCommittee.hs:89-97}), and that file is
 * byte-identical at cardano-ledger {@code 505fa722} (rc-2026w41) and {@code d93c6546} (w40a).
 */
final class Regression_lf4a_w41_pop_dst_and_committee {

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static List<Integer> seatedPoolIds(LeiosSeatCommittee committee) {
    List<Integer> ids = new ArrayList<>();
    for (LeiosSeatCommittee.Seat s : committee.seats()) {
      byte[] p = s.poolId();
      ids.add(((p[0] & 0xFF) << 24) | ((p[1] & 0xFF) << 16) | ((p[2] & 0xFF) << 8) | (p[3] & 0xFF));
    }
    return ids;
  }

  /** Ten pools of descending stake, offered scrambled; Σσ = 1. */
  private static List<LeiosBlsStake> tenPools() {
    List<LeiosBlsStake> d = new ArrayList<>();
    for (int i : new int[] {7, 2, 9, 4, 1, 6, 3, 10, 5, 8}) {
      d.add(LeiosBlsStake.keyless(pid(i), 11 - i, 11 - i, 55));
    }
    return d;
  }

  private static LeiosParams paramsWithCommitteeSize(long committeeSize) {
    return new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, committeeSize, 10);
  }

  /** (+) W41 proves possession under the dedicated PoP tag, as W36 does. */
  @Test
  void w41UsesThePossessionProofTag() {
    assertEquals(BlsVote.PopDst.POP_SUITE, LeiosPopDst.forPrototype(LeiosPrototype.W42, null));
    assertEquals(
        LeiosPopDst.forPrototype(LeiosPrototype.W36, null),
        LeiosPopDst.forPrototype(LeiosPrototype.W42, null));
  }

  /** (−) The w35 tag stays w35's alone. */
  @Test
  void w35KeepsTheSigningTag() {
    assertNotEquals(
        LeiosPopDst.forPrototype(LeiosPrototype.NONE, null),
        LeiosPopDst.forPrototype(LeiosPrototype.W42, null));
  }

  /** (+) W41 seats the top N by count, exactly as W36. */
  @Test
  void w41SeatsTheTopNByCount() {
    LeiosParams three = paramsWithCommitteeSize(3);
    assertEquals(
        List.of(1, 2, 3),
        seatedPoolIds(LeiosSeatCommittee.select(tenPools(), three, LeiosPrototype.W42)));
    assertEquals(
        seatedPoolIds(LeiosSeatCommittee.select(tenPools(), three, LeiosPrototype.W36)),
        seatedPoolIds(LeiosSeatCommittee.select(tenPools(), three, LeiosPrototype.W42)));
  }

  /** (−) The w35 coverage rule is not W41's: on this distribution the two disagree. */
  @Test
  void w41IsNotTheCoverageRule() {
    LeiosParams three = paramsWithCommitteeSize(3);
    assertNotEquals(
        seatedPoolIds(LeiosSeatCommittee.select(tenPools(), three, LeiosPrototype.NONE)),
        seatedPoolIds(LeiosSeatCommittee.select(tenPools(), three, LeiosPrototype.W42)));
  }
}
