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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.node.SinglePeerForkReorg;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#170, the real fix for #114): on the single-peer {@code --target} follow path bean
 * orphaned 100% of its forged magic-164 blocks because it forged onto its OWN previous forge — a
 * private fork the network already beat — and then had no way to switch off it. {@link
 * ChainDb#addBlock} extends the CURRENT tip only, so once bean's tip is its own forged block the
 * network's blocks (which fork BELOW that tip, at the forge's parent) no longer link and were
 * silently skipped ({@code inOurChain=false} in {@link NodeFollower#persistFollowedBlock}). There
 * was no single-peer reorg to roll bean back to the fork point and adopt the longer network branch,
 * so bean was stranded on its private fork forever.
 *
 * <p>The fix — {@link SinglePeerForkReorg} — is the single-peer counterpart of the multi-peer
 * {@code selectAndMaybeSwitch}: it accumulates the competing branch the upstream serves that forks
 * below our tip and, once that branch is strictly longer (the Praos longest-chain rule), reorgs
 * onto it through the same {@link ReorgCoordinator} the multi-peer path uses — rolling the {@link
 * ChainDb} back to the fork point, adopting the network branch, and re-folding the derived state
 * (UTxO + CertState) along it.
 *
 * <p>Synthetic ground truth (CLAUDE.md): the blocks + fork point are hand-constructed so the
 * expected reorg is known by construction — no network, no oracle.
 */
final class Regression_170_single_peer_forge_reorg {

  /** A sink that records the applied-slot sequence and rolls it back precisely (like the UTxO). */
  private static final class RecordingSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();
    final List<Long> rolledBackTo = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      rolledBackTo.add(point.slot());
      applied.removeIf(slot -> slot > point.slot());
    }
  }

  // Distinct hashes: byte 31 = block number, byte 30 = branch variant (0 = network/main, 1 = our
  // forge, 2 = the competing network branch).
  private static byte[] hashV(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  private static ChainDb.Block block(int n, int variant, byte[] prev) {
    return new ChainDb.Block(
        n, 100L * n, hashV(n, variant), prev, new byte[] {(byte) n}, new byte[] {(byte) (n + 50)});
  }

  private static ReorgCoordinator.ForkBlock fork(int n, int variant, byte[] prev) {
    ChainDb.Block b = block(n, variant, prev);
    return new ReorgCoordinator.ForkBlock(
        b, new LedgerPoint(b.slotNo(), b.hash()), new byte[] {(byte) (n + 200)});
  }

  private static ChainDb open(java.nio.file.Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  /**
   * Seed the shared chain 0..1 (block 1 = P, the fork point) into the store + sink, then forge our
   * OWN block 2 (variant 1) on top of P — the private fork that lost the height race.
   */
  private static void seedForkedOnOurOwnForge(ChainDb db, RecordingSink sink) {
    byte[] prev0 = new byte[0];
    db.addBlock(block(0, 0, prev0));
    sink.applyBlock(new LedgerPoint(0L, hashV(0, 0)), new byte[0]);
    db.addBlock(block(1, 0, hashV(0, 0))); // P — the common ancestor
    sink.applyBlock(new LedgerPoint(100L, hashV(1, 0)), new byte[0]);
    db.addBlock(block(2, 1, hashV(1, 0))); // OUR forge, variant 1, extends P
    sink.applyBlock(new LedgerPoint(200L, hashV(2, 1)), new byte[0]);
  }

  /**
   * The bug, pinned on the OLD behaviour: a network block that forks below our tip (its prev is P,
   * one below our forged tip) does not link — {@link ChainDb#addBlock} extends the current tip only
   * and returns {@code false}. Without a reorg the network block can never be adopted and the chain
   * tip stays stuck on our orphaned forge, exactly the stranding #114 observed.
   */
  @Test
  void oldPathSkipsTheNetworkBlockAndStaysStuckOnOurForge(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedForkedOnOurOwnForge(db, sink);
      assertArrayEquals(hashV(2, 1), db.tip().orElseThrow().hash(), "tip is our forge");

      // The network's block at the same height (variant 2, prev = P) does not link to our forged
      // tip; addBlock refuses it — the pre-#170 follow path then skips it (inOurChain=false).
      ChainDb.Block networkBlock = block(2, 2, hashV(1, 0));
      assertFalse(db.addBlock(networkBlock), "a fork below our tip does not link");
      assertArrayEquals(
          hashV(2, 1),
          db.tip().orElseThrow().hash(),
          "OLD behaviour: stranded on our own forge; the network block was skipped");
    }
  }

  /**
   * The fix: buffer the competing branch and reorg once it is strictly longer. Block 2' (variant 2)
   * ties our forge at height 2 → buffered; block 3' (variant 2) makes the branch strictly longer →
   * bean reorgs: rolls back to P, adopts 2',3', and re-folds the sink along the new branch.
   */
  @Test
  void reorgsOntoTheLongerNetworkBranchForkedBelowOurForge(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedForkedOnOurOwnForge(db, sink);

      SinglePeerForkReorg reorg = new SinglePeerForkReorg(db, sink);

      // Network block 2' ties our forge (both height 2) — buffered, chain untouched (keep ours at a
      // genuine tie; anti-minority-fork).
      SinglePeerForkReorg.Result r2 = reorg.offer(fork(2, 2, hashV(1, 0)), null);
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED, r2, "an equal-length fork is only buffered");
      assertArrayEquals(
          hashV(2, 1), db.tip().orElseThrow().hash(), "still on our forge while the branch ties");

      // Network block 3' makes the branch strictly longer → reorg.
      SinglePeerForkReorg.Result r3 = reorg.offer(fork(3, 2, hashV(2, 2)), null);
      assertEquals(SinglePeerForkReorg.Result.SWITCHED, r3, "a strictly-longer branch is adopted");

      // Storage switched to the network tip 3'; our forge 2' (variant 1) is gone.
      assertEquals(3, db.tip().orElseThrow().blockNo());
      assertArrayEquals(hashV(3, 2), db.tip().orElseThrow().hash());
      assertTrue(db.get(hashV(2, 2)).isPresent(), "network block 2' is now on our chain");
      assertFalse(db.get(hashV(2, 1)).isPresent(), "our orphaned forge 2' was dropped");

      // The sink rolled back to the fork point P (slot 100) then re-applied the network branch —
      // the
      // net applied sequence equals having applied the branch from P (UTxO/CertState re-fold).
      assertTrue(sink.rolledBackTo.contains(100L), "sink rolled back to the fork point P");
      assertEquals(
          List.of(0L, 100L, 200L, 300L), sink.applied, "re-folded along the network branch");
    }
  }

  /**
   * A network block whose parent is NOT on our chain cannot be anchored below our tip (a deeper /
   * unknown fork honest Praos never serves single-peer) — reported {@code UNANCHORABLE}, chain
   * untouched, so the caller falls back to the pre-#170 skip.
   */
  @Test
  void anUnanchorableForkLeavesTheChainUntouched(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedForkedOnOurOwnForge(db, sink);
      SinglePeerForkReorg reorg = new SinglePeerForkReorg(db, sink);

      byte[] unknownParent = hashV(9, 9); // not on our chain
      SinglePeerForkReorg.Result r = reorg.offer(fork(3, 2, unknownParent), null);
      assertEquals(SinglePeerForkReorg.Result.UNANCHORABLE, r);
      assertArrayEquals(hashV(2, 1), db.tip().orElseThrow().hash(), "chain untouched");
      assertTrue(sink.rolledBackTo.isEmpty(), "sink untouched");
    }
  }

  /**
   * A fork whose common ancestor is deeper than {@code k} is refused by the reorg engine ({@code
   * switchToFork} enforces the Ouroboros common-prefix bound) — reported {@code REJECTED_TOO_DEEP},
   * chain untouched. Suspect the peer.
   */
  @Test
  void aTooDeepForkIsRejected(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 1)) { // k = 1: a fork at block 1 under a tip at block 4 is > k deep
      RecordingSink sink = new RecordingSink();
      byte[] prev = new byte[0];
      for (int n = 0; n <= 3; n++) {
        db.addBlock(block(n, 0, prev));
        sink.applyBlock(new LedgerPoint(100L * n, hashV(n, 0)), new byte[0]);
        prev = hashV(n, 0);
      }
      db.addBlock(block(4, 1, hashV(3, 0))); // our forge at height 4
      sink.applyBlock(new LedgerPoint(400L, hashV(4, 1)), new byte[0]);
      db.awaitSettled();

      SinglePeerForkReorg reorg = new SinglePeerForkReorg(db, sink);
      // A competing branch forking at block 1 (depth 4 - 1 = 3 > k = 1) that is strictly longer.
      reorg.offer(fork(2, 2, hashV(1, 0)), null); // buffered (height 2 < our tip 4)
      reorg.offer(fork(3, 2, hashV(2, 2)), null); // buffered (height 3 < our tip 4)
      SinglePeerForkReorg.Result r = reorg.offer(fork(5, 2, hashV(3, 2)), null); // now longer
      assertEquals(SinglePeerForkReorg.Result.REJECTED_TOO_DEEP, r);
      assertArrayEquals(hashV(4, 1), db.tip().orElseThrow().hash(), "chain untouched — too deep");
    }
  }

  /** Idempotence: re-offering the branch tip (a re-delivery) does not corrupt the buffer. */
  @Test
  void reofferingTheBranchTipIsIdempotent(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedForkedOnOurOwnForge(db, sink);
      SinglePeerForkReorg reorg = new SinglePeerForkReorg(db, sink);

      reorg.offer(fork(2, 2, hashV(1, 0)), null); // buffered
      SinglePeerForkReorg.Result again = reorg.offer(fork(2, 2, hashV(1, 0)), null); // re-delivered
      assertEquals(SinglePeerForkReorg.Result.BUFFERED, again, "duplicate is harmless");
      SinglePeerForkReorg.Result r3 = reorg.offer(fork(3, 2, hashV(2, 2)), null);
      assertEquals(SinglePeerForkReorg.Result.SWITCHED, r3);
      assertArrayEquals(hashV(3, 2), db.tip().orElseThrow().hash());
    }
  }
}
