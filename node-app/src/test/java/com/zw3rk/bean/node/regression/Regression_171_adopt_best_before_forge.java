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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.BlockSink;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.node.SinglePeerForkReorg;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#171, complementary to #170): even with #170's single-peer FOLLOW reorg, bean's
 * magic-164 producer orphaned 100% of its forges. RCA (live, 2026-07-03): the FORGE loop reads
 * {@link ChainDb#tip()}, which after a forge is bean's OWN un-adopted previous block; at the next
 * leader slot bean forges AGAIN on its own block (131065 then 131066-on-131065), building a
 * multi-block PRIVATE fork the network already beat — before #170's follow-reorg (which only
 * switches on a strictly-longer branch, and so is <em>starved</em> while bean self-extends its fork
 * to equal height) catches up. So bean never forges on the network's true tip.
 *
 * <p>The fix — {@link SinglePeerForkReorg#adoptBestBeforeForge()} — is the forge-thread counterpart
 * of the follow loop's {@link SinglePeerForkReorg#offer}. Called immediately before the producer
 * reads the tip to build a block, it reorgs bean off a stale PRIVATE fork onto the network branch
 * the follow loop accumulated whenever that branch is at least as long as bean's current tip (the
 * {@code >=} forge-time policy — bean, a single NAT'd edge producer, cannot diffuse its own
 * equal-height fork, so keeping it is a guaranteed orphan; abandoning it to forge on the network
 * chain gives the next block a fair shot). {@code offer}'s strictly-longer Praos policy is
 * unchanged (so #170 stays green); the equal-height adopt is the new, forge-only behaviour.
 *
 * <p>Synthetic ground truth (CLAUDE.md): the blocks + fork point are hand-constructed so the
 * expected reorg is known by construction — no network, no oracle.
 */
final class Regression_171_adopt_best_before_forge {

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

  // byte 31 = block number, byte 30 = branch variant (0 = network/main, 1 = our forge, 2 = the
  // competing network branch).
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
   * OWN block 2 (variant 1) on top of P — the private fork that lost the height race, exactly the
   * "131065 then 131066-on-131065" stranding the RCA observed.
   */
  private static void seedForkedOnOurOwnForge(ChainDb db, RecordingSink sink) {
    db.addBlock(block(0, 0, new byte[0]));
    sink.applyBlock(new LedgerPoint(0L, hashV(0, 0)), new byte[0]);
    db.addBlock(block(1, 0, hashV(0, 0))); // P — the common ancestor
    sink.applyBlock(new LedgerPoint(100L, hashV(1, 0)), new byte[0]);
    db.addBlock(block(2, 1, hashV(1, 0))); // OUR forge, variant 1, extends P
    sink.applyBlock(new LedgerPoint(200L, hashV(2, 1)), new byte[0]);
  }

  /**
   * THE FIX: bean sits on its own forge (height 2); the follow loop has buffered the network's
   * competing block 2' at the SAME height (2), which {@code offer} keeps ours on (a genuine Praos
   * tie, anti-minority-fork). Before forging, {@code adoptBestBeforeForge} adopts the equal-length
   * network branch anyway — bean cannot diffuse its own fork, so it reorgs off it onto the network
   * chain and forges there. Without this bean would extend its private fork forever (100% orphan).
   */
  @Test
  void adoptsAnEqualHeightNetworkBranchOffOurPrivateForkBeforeForging(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedForkedOnOurOwnForge(db, sink);
      SinglePeerForkReorg reorg = new SinglePeerForkReorg(db, sink);

      // The follow loop buffers the network's block 2' (variant 2, prev = P) — equal height, so
      // offer keeps ours (BUFFERED); bean is still stranded on its private forge 2 (variant 1).
      assertEquals(SinglePeerForkReorg.Result.BUFFERED, reorg.offer(fork(2, 2, hashV(1, 0)), null));
      assertArrayEquals(
          hashV(2, 1), db.tip().orElseThrow().hash(), "still on our private forge after offer");

      // Before forging, adopt-best reorgs onto the equal-height network branch: rolls back to P and
      // adopts 2', so the next forge builds on the NETWORK tip, not our stale fork.
      assertEquals(SinglePeerForkReorg.Result.SWITCHED, reorg.adoptBestBeforeForge());
      assertEquals(2, db.tip().orElseThrow().blockNo());
      assertArrayEquals(hashV(2, 2), db.tip().orElseThrow().hash(), "now on the network block 2'");
      assertTrue(db.get(hashV(2, 2)).isPresent(), "network block 2' is on our chain");
      assertFalse(db.get(hashV(2, 1)).isPresent(), "our stale private forge was dropped");
      // The sink re-folded along the network branch (rolled back to P at slot 100, applied 2').
      assertTrue(sink.rolledBackTo.contains(100L), "sink rolled back to the fork point P");
      assertEquals(List.of(0L, 100L, 200L), sink.applied, "re-folded onto the network branch");
    }
  }

  /**
   * After the adopt, bean genuinely follows the network chain: the network's NEXT block 3' links
   * onto 2' and extends normally — bean has stopped building a private fork.
   */
  @Test
  void afterAdoptingBeanExtendsTheNetworkChainNotAPrivateFork(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedForkedOnOurOwnForge(db, sink);
      SinglePeerForkReorg reorg = new SinglePeerForkReorg(db, sink);
      reorg.offer(fork(2, 2, hashV(1, 0)), null);
      assertEquals(SinglePeerForkReorg.Result.SWITCHED, reorg.adoptBestBeforeForge());

      // The network's block 3' (prev = 2') now extends bean's (reorged) tip — it links.
      assertTrue(db.addBlock(block(3, 2, hashV(2, 2))), "network 3' links onto the adopted tip 2'");
      assertEquals(3, db.tip().orElseThrow().blockNo());
    }
  }

  /**
   * NEGATIVE — already on the best tip: with no competing branch buffered, adopt-best is a no-op
   * and the producer forges on its own tip (a sole/leading producer must never be blocked or
   * rewound).
   */
  @Test
  void isANoOpWhenNoCompetingBranchIsBuffered(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedForkedOnOurOwnForge(db, sink);
      SinglePeerForkReorg reorg = new SinglePeerForkReorg(db, sink);

      assertEquals(SinglePeerForkReorg.Result.BUFFERED, reorg.adoptBestBeforeForge());
      assertArrayEquals(hashV(2, 1), db.tip().orElseThrow().hash(), "tip untouched");
      assertTrue(sink.rolledBackTo.isEmpty(), "sink untouched");
    }
  }

  /**
   * NEGATIVE — our tip is genuinely ahead: bean just forged 3 on top of its fork while the buffered
   * network branch is only at height 2. The network branch is strictly SHORTER, so adopt-best keeps
   * ours (bean's newest block may still be adopted; do not throw it away for a shorter branch).
   */
  @Test
  void keepsOurTipWhenTheNetworkBranchIsStrictlyShorter(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      seedForkedOnOurOwnForge(db, sink);
      SinglePeerForkReorg reorg = new SinglePeerForkReorg(db, sink);
      reorg.offer(fork(2, 2, hashV(1, 0)), null); // buffer the network block 2' (height 2)

      // Bean forges again on its own fork: block 3 (variant 1) on top of forge 2 → our tip = 3.
      db.addBlock(block(3, 1, hashV(2, 1)));
      sink.applyBlock(new LedgerPoint(300L, hashV(3, 1)), new byte[0]);

      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED,
          reorg.adoptBestBeforeForge(),
          "network branch (h2) is shorter than our tip (h3) — keep ours");
      assertArrayEquals(hashV(3, 1), db.tip().orElseThrow().hash(), "tip untouched");
      assertTrue(sink.rolledBackTo.isEmpty(), "sink untouched");
    }
  }

  /**
   * NEGATIVE — a fork deeper than {@code k}: the reorg engine ({@code switchToFork} enforces the
   * common-prefix bound) refuses it, reported {@code REJECTED_TOO_DEEP}, chain untouched. Suspect
   * the peer rather than roll back the settled chain.
   */
  @Test
  void refusesAForkDeeperThanK(@TempDir java.nio.file.Path dir) {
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
      // A competing branch forking at block 1 (depth 4 - 1 = 3 > k = 1), buffered up to equal
      // height.
      reorg.offer(fork(2, 2, hashV(1, 0)), null); // buffered (h2 < our tip h4)
      reorg.offer(fork(3, 2, hashV(2, 2)), null); // buffered (h3 < our tip h4)
      reorg.offer(fork(4, 2, hashV(3, 2)), null); // buffered (h4 == our tip h4)

      assertEquals(SinglePeerForkReorg.Result.REJECTED_TOO_DEEP, reorg.adoptBestBeforeForge());
      assertArrayEquals(hashV(4, 1), db.tip().orElseThrow().hash(), "chain untouched — too deep");
      assertTrue(sink.rolledBackTo.isEmpty(), "sink untouched — too deep");
    }
  }
}
