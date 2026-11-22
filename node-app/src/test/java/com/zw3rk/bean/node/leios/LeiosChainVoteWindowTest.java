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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.demo.LeiosVotable;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * {@link LeiosChainVoteWindow}: upstream's {@code withinVoteWindow} over bean's selected chain
 * (rc-2026w47, ouroboros-consensus #2534) — votable exactly when among the newest {@link
 * LeiosVotable#LEIOS_VOTE_WINDOW} blocks, re-read when the tip moves, nothing on an empty chain.
 */
final class LeiosChainVoteWindowTest {

  private static byte[] h(int i) {
    byte[] b = new byte[32];
    b[0] = 0x42;
    b[31] = (byte) i;
    b[30] = (byte) (i >>> 8);
    return b;
  }

  /** A chain of heights 0..tip (hash = h(height + offset)), newest first on demand. */
  private static final class Chain {
    int tip = -1;
    int offset;
    final AtomicInteger reads = new AtomicInteger();

    Optional<byte[]> tipHash() {
      return tip < 0 ? Optional.empty() : Optional.of(h(tip + offset));
    }

    List<byte[]> newest(int n) {
      reads.incrementAndGet();
      List<byte[]> out = new ArrayList<>();
      for (int b = tip; b >= 0 && out.size() < n; b--) {
        out.add(h(b + offset));
      }
      return out;
    }
  }

  @Test
  void votableExactlyForTheNewestEightBlocks() {
    Chain chain = new Chain();
    chain.tip = 20;
    LeiosChainVoteWindow window = new LeiosChainVoteWindow(chain::tipHash, chain::newest);
    for (int b = 0; b <= 22; b++) {
      boolean expected = b <= 20 && b > 20 - LeiosVotable.LEIOS_VOTE_WINDOW;
      assertEquals(expected, window.votable(h(b)), "height " + b);
    }
    assertFalse(window.votable(null));
  }

  @Test
  void theWindowIsReadOncePerTipAndFollowsANewTip() {
    Chain chain = new Chain();
    chain.tip = 10;
    LeiosChainVoteWindow window = new LeiosChainVoteWindow(chain::tipHash, chain::newest);
    assertTrue(window.votable(h(3)));
    assertTrue(window.votable(h(10)));
    assertEquals(1, chain.reads.get(), "one chain read for an unchanged tip");

    chain.tip = 11; // an append pushes height 3 out
    assertFalse(window.votable(h(3)));
    assertTrue(window.votable(h(11)));
    assertEquals(2, chain.reads.get());

    chain.offset = 1000; // a fork switch: every hash differs, the window follows it
    assertFalse(window.votable(h(11)));
    assertTrue(window.votable(h(11 + 1000)));
  }

  @Test
  void anEmptyChainHasNothingVotable() {
    Chain chain = new Chain();
    LeiosChainVoteWindow window = new LeiosChainVoteWindow(chain::tipHash, chain::newest);
    assertFalse(window.votable(h(0)));
    chain.tip = 0;
    assertTrue(window.votable(h(0)), "a one-block chain: its only block is votable");
  }
}
