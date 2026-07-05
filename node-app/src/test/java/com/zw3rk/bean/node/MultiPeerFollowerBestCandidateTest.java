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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.SelectView;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #133: the pure {@code maxBlockNo} helper behind {@link MultiPeerFollower#bestCandidateBlockNo()}.
 * The follow path feeds it a {@code candidateTips()} snapshot and caches the result in a volatile
 * the forge gate reads O(1) — this pins the value it caches (the highest validated candidate block,
 * or {@code MIN_VALUE} when no peer candidate is known ⇒ the forge gate fails open).
 */
final class MultiPeerFollowerBestCandidateTest {

  private static SelectView tipAt(long blockNo) {
    return new SelectView(blockNo, blockNo, new byte[0], 0, new byte[0]);
  }

  @Test
  void emptySnapshotIsMinValue() {
    // No peer candidate known ⇒ MIN_VALUE (ForgeSyncGate.onBestValidatedChain then fails open,
    // exactly as an empty candidateTips() scan did before the volatile cache).
    assertEquals(Long.MIN_VALUE, MultiPeerFollower.maxBlockNo(Map.of()), "empty ⇒ MIN_VALUE");
  }

  @Test
  void picksTheHighestCandidateBlockNumber() {
    Map<String, SelectView> tips = Map.of("a", tipAt(100), "b", tipAt(142), "c", tipAt(137));
    assertEquals(142L, MultiPeerFollower.maxBlockNo(tips), "the highest validated candidate wins");
  }

  @Test
  void singleCandidateIsItsOwnMax() {
    assertEquals(7L, MultiPeerFollower.maxBlockNo(Map.of("only", tipAt(7))), "one peer ⇒ its tip");
  }
}
