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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.follow.N2nFollowEngine;
import org.junit.jupiter.api.Test;

/**
 * Regression (#101 A6): the catch-up BlockFetch batch must have an explicit in-flight BYTE bound,
 * not only the 32-block count. In the unified preview+preprod+leios JVM (shared {@code -Xmx48m}
 * heap), a burst of large blocks would otherwise let one net's catch-up materialise up to {@code 32
 * × maxBlockSize} of bodies at once — and three nets catching up together multiply that. The
 * 32-block count alone only bounds bytes when every block is small; {@link
 * N2nFollowEngine#FETCH_BATCH_MAX_BYTES} caps the burst regardless of per-block size.
 *
 * <p>Pure decision test on {@link N2nFollowEngine#flushHotBatchNow(int, long, int)} (rule 0): a
 * stream of 1 MiB bodies must flush every ≤ 4 MiB (i.e. at 4 blocks) rather than accumulating to 32.
 */
final class Regression_101_catchup_byte_bound {

  private static final long MIB = 1024L * 1024;

  @Test
  void aLargeBlockBacklogFlushesAtTheByteBudgetNotThe32BlockCount() {
    // 4 × 1 MiB = 4 MiB reaches FETCH_BATCH_MAX_BYTES → flush, though only 4 of 32 blocks buffered.
    assertTrue(
        N2nFollowEngine.flushHotBatchNow(4, 4 * MIB, 100),
        "the declared body bytes reached the 4 MiB budget → flush before the 32-block count");
    // 3 MiB is under the budget (and under 32 blocks) mid-bulk-catch-up → keep batching.
    assertFalse(
        N2nFollowEngine.flushHotBatchNow(3, 3 * MIB, 100),
        "3 MiB is under the 4 MiB byte budget → keep batching");
  }

  @Test
  void aSingleBlockAtOrAboveTheBudgetFlushesAlone() {
    assertTrue(
        N2nFollowEngine.flushHotBatchNow(1, N2nFollowEngine.FETCH_BATCH_MAX_BYTES, 100),
        "a single block whose declared body reaches the budget flushes immediately, alone");
  }

  @Test
  void theByteBudgetDoesNotRegressTheCountOrTipTriggers() {
    // A full 32-block batch of tiny bodies still flushes on the count trigger.
    assertTrue(N2nFollowEngine.flushHotBatchNow(N2nFollowEngine.FETCH_BATCH_BLOCKS, 0L, 100));
    // The single block at the tip (target==1) still flushes immediately (#146), byte budget or not.
    assertTrue(N2nFollowEngine.flushHotBatchNow(1, 0L, 1));
    // A small partial batch mid-bulk-catch-up still keeps batching (no early flush).
    assertFalse(N2nFollowEngine.flushHotBatchNow(5, 5L * 1024, 100));
  }
}
