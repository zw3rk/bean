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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #171 (live-safe redesign): the single-peer <em>producer</em> fork policy. On that path {@link
 * SinglePeerForkReorg} runs with {@code abandonOwnForkAtEqualHeight = true}: at exactly equal
 * height it drops our own (un-diffusable) forge for the buffered network branch, instead of the
 * pure Praos VRF tiebreak a follower / multi-peer keeps. The producer's forge thread never reorgs
 * here — it only reads the lock-free {@link SinglePeerForkReorg#forgeShouldDeferToNetworkBranch}
 * snapshot the follow loop publishes. These tests pin BOTH policies (+/-) and the read-only defer
 * snapshot.
 */
final class SinglePeerForkReorgTest {

  /** A sink recording applied/rolled-back points (mirrors ReorgCoordinatorTest's). */
  private static final class RecordingSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(slot -> slot > point.slot());
    }
  }

  private static byte[] hashV(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  private static byte[] hash(int n) {
    return hashV(n, 0);
  }

  private static LedgerPoint point(int n, int variant) {
    return new LedgerPoint(100L * n, hashV(n, variant));
  }

  private static ChainDb.Block storedBlock(int n, int variant, byte[] prev) {
    return new ChainDb.Block(
        n, 100L * n, hashV(n, variant), prev, new byte[] {(byte) n}, new byte[] {(byte) (n + 50)});
  }

  private static ReorgCoordinator.ForkBlock fork(int n, int variant, byte[] prev) {
    return new ReorgCoordinator.ForkBlock(
        storedBlock(n, variant, prev), point(n, variant), new byte[] {(byte) (n + 200)});
  }

  private static ChainDb open(java.nio.file.Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  /** Seed our own chain 0..tip into the ChainDb + sink (blocks 1..tip stand for our own forges). */
  private static void seedOurChain(ChainDb db, RecordingSink sink, int tip) {
    for (int n = 0; n <= tip; n++) {
      byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
      db.addBlock(storedBlock(n, 0, prev));
      sink.applyBlock(point(n, 0), new byte[] {(byte) n});
    }
  }

  // --------------------------------------------------------------------- POSITIVE (producer)

  @Test
  void producerAbandonsOwnForkForAnEqualHeightNetworkBranch(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedOurChain(db, sink, 2); // our tip = block 2 (our own forge on block 1)
      SinglePeerForkReorg producer = new SinglePeerForkReorg(db, sink, /* abandon= */ true);

      // The network serves its OWN block 2 (2', forked at block 1) — EQUAL height to our forge.
      SinglePeerForkReorg.Result r = producer.offer(fork(2, 1, hash(1)), /* header= */ null);

      assertEquals(SinglePeerForkReorg.Result.SWITCHED, r, "abandon our fork at equal height");
      assertEquals(2, db.tip().orElseThrow().blockNo(), "same height, switched branch");
      assertTrue(
          java.util.Arrays.equals(hashV(2, 1), db.tip().orElseThrow().hash()),
          "tip is now the network block, not our forge");
      // Sink re-folded onto the branch (rolled back to the ancestor slot 100, re-applied slot 200).
      assertEquals(
          List.of(0L, 100L, 200L), sink.applied, "sink re-folded along the network branch");
      // After adopting, no branch is buffered ⇒ the forge thread must NOT defer.
      assertFalse(producer.forgeShouldDeferToNetworkBranch(), "buffer cleared after the switch");
    }
  }

  @Test
  void producerBuffersAShorterBranchThenAbandonsWhenItReachesEqualHeight(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedOurChain(db, sink, 3); // our tip = block 3 (self-extended private fork: forged 2 AND 3)
      SinglePeerForkReorg producer = new SinglePeerForkReorg(db, sink, true);

      // The network's competing branch accumulates: 2' (shorter, buffered), then 3' (EQUAL height).
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED,
          producer.offer(fork(2, 1, hash(1)), null),
          "a strictly shorter competing branch is buffered, not adopted");
      assertTrue(
          producer.forgeShouldDeferToNetworkBranch(), "a shorter branch is buffered → defer");
      assertEquals(
          SinglePeerForkReorg.Result.SWITCHED,
          producer.offer(fork(3, 1, hashV(2, 1)), null),
          "once the network matches our height, abandon our fork (no wait for strictly longer)");
      assertEquals(
          3, db.tip().orElseThrow().blockNo(), "same height, switched to the network branch");
      assertTrue(
          java.util.Arrays.equals(hashV(3, 1), db.tip().orElseThrow().hash()),
          "tip is the network's block 3', not our forged block 3");
      assertFalse(producer.forgeShouldDeferToNetworkBranch(), "buffer cleared after the switch");
    }
  }

  @Test
  void producerDefersWhileAStrictlyShorterNetworkBranchIsBuffered(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      // Our tip = block 3: we self-extended our private fork (forged 2 AND 3) ahead of the network.
      seedOurChain(db, sink, 3);
      SinglePeerForkReorg producer = new SinglePeerForkReorg(db, sink, true);

      // The network is building its competing chain but is still one block behind (2', block 2).
      assertEquals(SinglePeerForkReorg.Result.BUFFERED, producer.offer(fork(2, 1, hash(1)), null));
      assertEquals(3, db.tip().orElseThrow().blockNo(), "we keep our (longer) tip for now");
      // …but our tip is a private fork the network is contesting → the forge must SKIP, not deepen
      // it. This is the self-extending-fork / double-leader residual the follow-thread abandon
      // alone
      // does not cover.
      assertTrue(
          producer.forgeShouldDeferToNetworkBranch(),
          "a competing network branch is buffered ⇒ our tip is a private fork ⇒ defer the forge");
    }
  }

  // --------------------------------------------------------------------- NEGATIVE (follower)

  @Test
  void followerKeepsOwnForkAtEqualHeightAndNeverDefers(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedOurChain(db, sink, 2);
      SinglePeerForkReorg follower = new SinglePeerForkReorg(db, sink, /* abandon= */ false);

      // Equal height + null header ⇒ the strict Praos tiebreak keeps ours (anti-minority-fork).
      SinglePeerForkReorg.Result r = follower.offer(fork(2, 1, hash(1)), null);
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED, r, "follower keeps its tip at equal height");
      assertEquals(2, db.tip().orElseThrow().blockNo());
      assertTrue(
          java.util.Arrays.equals(hashV(2, 0), db.tip().orElseThrow().hash()),
          "follower's tip is unchanged (first-seen wins)");
      // The defer snapshot is OFF for a follower regardless of what is buffered.
      assertFalse(
          follower.forgeShouldDeferToNetworkBranch(),
          "the abandon/defer policy is producer-only; a follower never defers");
    }
  }

  @Test
  void followerStrictlyLongerBranchStillSwitches(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedOurChain(db, sink, 2);
      SinglePeerForkReorg follower = new SinglePeerForkReorg(db, sink, false);
      // #170's operative case: bean many blocks behind ⇒ the strictly longer branch wins.
      assertEquals(SinglePeerForkReorg.Result.BUFFERED, follower.offer(fork(2, 1, hash(1)), null));
      assertEquals(
          SinglePeerForkReorg.Result.SWITCHED, follower.offer(fork(3, 1, hashV(2, 1)), null));
      assertEquals(3, db.tip().orElseThrow().blockNo());
    }
  }

  // --------------------------------------------------------------------- defer edge cases

  @Test
  void defersNothingWithNoBufferedBranchAndAfterReset(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedOurChain(db, sink, 3);
      SinglePeerForkReorg producer = new SinglePeerForkReorg(db, sink, true);

      assertFalse(producer.forgeShouldDeferToNetworkBranch(), "no branch buffered yet ⇒ no defer");
      producer.offer(fork(2, 1, hash(1)), null); // buffer a shorter competing branch
      assertTrue(producer.forgeShouldDeferToNetworkBranch());
      producer.reset(); // the follow loop re-links / re-anchors ⇒ drop the branch
      assertFalse(producer.forgeShouldDeferToNetworkBranch(), "reset clears the defer snapshot");
    }
  }

  @Test
  void anUnanchorableBranchDoesNotCauseDefer(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedOurChain(db, sink, 2);
      SinglePeerForkReorg producer = new SinglePeerForkReorg(db, sink, true);
      // A block whose parent is NOT on our chain cannot anchor a fork below our tip.
      SinglePeerForkReorg.Result r = producer.offer(fork(5, 7, hashV(9, 9)), null);
      assertEquals(SinglePeerForkReorg.Result.UNANCHORABLE, r);
      assertFalse(
          producer.forgeShouldDeferToNetworkBranch(),
          "an unanchorable offer buffers nothing ⇒ no spurious defer");
    }
  }

  // --------------------------------------------------------------------- H-02 retention bounds

  @Test
  void rejectsADeepForkBeforeRetainingItsFirstBlock(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2)) {
      RecordingSink sink = new RecordingSink();
      seedOurChain(db, sink, 4);
      SinglePeerForkReorg reorg = new SinglePeerForkReorg(db, sink, true);

      // The candidate is still shorter, so the old implementation retained it indefinitely and
      // reached ChainDb's k check only if/when the peer later claimed a preferred height.
      assertEquals(
          SinglePeerForkReorg.Result.REJECTED_TOO_DEEP,
          reorg.offer(fork(2, 1, hash(1)), null),
          "an anchor already more than k behind the tip is rejected before retention");
      assertEquals(0, reorg.bufferedBlockCount(), "the rejected block was not retained");
      assertFalse(reorg.forgeShouldDeferToNetworkBranch(), "a rejected fork cannot defer forging");
    }
  }

  @Test
  void rejectsCumulativeBytesBeforeRetainingTheBlockThatCrossesTheCap(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedOurChain(db, sink, 4);
      // Each synthetic ForkBlock retains three bytes: stored header + stored body + raw apply body.
      SinglePeerForkReorg reorg = new SinglePeerForkReorg(db, sink, true, 5L);

      assertEquals(SinglePeerForkReorg.Result.BUFFERED, reorg.offer(fork(2, 1, hash(1)), null));
      assertEquals(
          SinglePeerForkReorg.Result.REJECTED_TOO_LARGE,
          reorg.offer(fork(3, 1, hashV(2, 1)), null),
          "the second block would cross the five-byte cumulative cap");
      assertEquals(0, reorg.bufferedBlockCount(), "an over-budget branch is reset immediately");
      assertEquals(0L, reorg.bufferedBytes(), "the byte accounting resets with the branch");
      assertFalse(
          reorg.forgeShouldDeferToNetworkBranch(), "an over-budget fork cannot defer forging");
    }
  }

  @Test
  void withinKAndByteBudgetBranchStillReorgs(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2)) {
      RecordingSink sink = new RecordingSink();
      seedOurChain(db, sink, 3);
      SinglePeerForkReorg reorg = new SinglePeerForkReorg(db, sink, true, 6L);

      assertEquals(SinglePeerForkReorg.Result.BUFFERED, reorg.offer(fork(2, 1, hash(1)), null));
      assertEquals(
          SinglePeerForkReorg.Result.SWITCHED,
          reorg.offer(fork(3, 1, hashV(2, 1)), null),
          "an honest branch at the exact k/byte bounds remains live");
      assertTrue(java.util.Arrays.equals(hashV(3, 1), db.tip().orElseThrow().hash()));
    }
  }
}
