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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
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

  // ── AD21: the (view, hash) pair is one read ─────────────────────────────────────────────────

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BlockHeader header(long blockNo, byte[] prev, int tag) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        blockNo,
        prev,
        filled(28, 0x11),
        filled(64, 0x33),
        1L,
        filled(32, 0x44),
        0L,
        9L,
        0L,
        new byte[] {(byte) blockNo, (byte) tag});
  }

  /** AD21 (+): the pair describes the fragment's current tip header, before and after an extend. */
  @Test
  void ad21ThePairedTipIsOneHeader() {
    byte[] anchor = filled(32, 0x00);
    CandidateFragment frag = new CandidateFragment(anchor, h -> true, 100);
    BlockHeader first = header(1, anchor, 1);
    frag.extend(first);
    ForgeSyncGate.BestCandidateTip a = MultiPeerFollower.pairedTip(frag);
    assertEquals(1L, a.view().blockNo());
    assertArrayEquals(frag.tipHash().orElseThrow(), a.tipHash());
    BlockHeader second = header(2, frag.tipHash().orElseThrow(), 2);
    frag.extend(second);
    ForgeSyncGate.BestCandidateTip b = MultiPeerFollower.pairedTip(frag);
    assertEquals(2L, b.view().blockNo());
    assertArrayEquals(frag.tipHash().orElseThrow(), b.tipHash());
  }

  /** AD21 (-): an empty fragment (a rollback emptied it) has no pair. */
  @Test
  void ad21AnEmptyFragmentHasNoPairedTip() {
    assertNull(MultiPeerFollower.pairedTip(new CandidateFragment(filled(32, 0), h -> true, 100)));
  }
}
