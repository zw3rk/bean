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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/** ZD185: the caster's {@code voted} dedup set grew one entry per RB for the process lifetime. */
final class Regression_zd185_vote_caster_dedup_is_bounded {

  private static final BigInteger SK = BlsVote.secretKeyFromSeed("bean-leios-voter".getBytes());

  private static byte[] rb(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    b[1] = (byte) (n >> 8);
    return b;
  }

  /** (-) the dedup window never exceeds its bound. */
  @Test
  void theDedupSetIsBounded() {
    LeiosVoteCaster caster = new LeiosVoteCaster(SK, 1, 4);
    for (int i = 0; i < 12; i++) {
      assertTrue(caster.castFor(rb(i)).isPresent());
    }
    assertEquals(4, caster.votedCount());
  }

  /** (+) within the window a second cast for the same RB is still refused. */
  @Test
  void aRecentRbIsStillDeduplicated() {
    LeiosVoteCaster caster = new LeiosVoteCaster(SK, 1, 4);
    for (int i = 0; i < 12; i++) {
      caster.castFor(rb(i));
    }
    assertTrue(caster.castFor(rb(11)).isEmpty(), "the newest RB is still in the window");
  }
}
