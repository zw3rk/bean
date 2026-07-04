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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.ForgeAdoptionTracker.Verdict;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * TDD for {@link ForgeAdoptionTracker}: the per-forge network adoption verdict that task #114 needs
 * to quantify the magic-164 orphaning. The crux is that the verdict must be read off the chain we
 * <em>follow</em> (the network), never off our own ChainDb (a producer's own fork is always
 * "adopted" to itself). Positive: a block we follow back from the upstream is ADOPTED. Negative: a
 * block the network outruns without re-delivering is ORPHANED. Both drive the greppable log line the
 * watch-forge-adoption-leios.sh parser consumes.
 */
final class ForgeAdoptionTrackerTest {

  private static byte[] hash(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < h.length; i++) {
      h[i] = (byte) (seed + i);
    }
    return h;
  }

  private static String hex(byte[] h) {
    return java.util.HexFormat.of().formatHex(h);
  }

  // ---- the pure decision ----

  @Test
  void decideIsAdoptedWhenTheHashIsSeenRegardlessOfSlots() {
    assertEquals(Verdict.ADOPTED, ForgeAdoptionTracker.decide(true, 100, Long.MIN_VALUE, 120));
    assertEquals(Verdict.ADOPTED, ForgeAdoptionTracker.decide(true, 100, 10_000, 120));
  }

  @Test
  void decideBoundaryOnGrace() {
    // Exactly grace past is still PENDING; one slot further is ORPHANED. Locks the boundary so a
    // brief network lead can't be misread as an orphan.
    assertEquals(Verdict.PENDING, ForgeAdoptionTracker.decide(false, 100, 100 + 120, 120));
    assertEquals(Verdict.ORPHANED, ForgeAdoptionTracker.decide(false, 100, 100 + 121, 120));
  }

  @Test
  void decideIsPendingBeforeTheNetworkHasMoved() {
    assertEquals(Verdict.PENDING, ForgeAdoptionTracker.decide(false, 100, Long.MIN_VALUE, 120));
    assertEquals(Verdict.PENDING, ForgeAdoptionTracker.decide(false, 100, 100, 120));
  }

  // ---- the live matcher: ADOPTED ----

  @Test
  void aBlockWeFollowBackIsAdopted() {
    List<String> lines = new ArrayList<>();
    ForgeAdoptionTracker t = new ForgeAdoptionTracker(120, lines::add);

    byte[] ours = hash(1);
    t.onForged(500, 1000, ours);
    assertTrue(lines.isEmpty(), "no verdict before the network re-delivers or outruns it");

    // The upstream rolls our very block forward again — the network took it.
    t.applyBlock(new LedgerPoint(1000, ours), new byte[0]);

    assertEquals(1, lines.size());
    String line = lines.get(0);
    assertTrue(line.contains("ADOPTED"), line);
    assertTrue(line.contains("our block 500 slot 1000"), line);
    assertTrue(line.contains(hex(ours)), "the full hash is emitted for the CSV join: " + line);
  }

  @Test
  void structuredVerdictSinkReceivesAdoptionDetails() {
    List<String> lines = new ArrayList<>();
    List<ForgeAdoptionTracker.AdoptionVerdict> verdicts = new ArrayList<>();
    ForgeAdoptionTracker t = new ForgeAdoptionTracker(120, lines::add, verdicts::add);

    byte[] ours = hash(2);
    t.onForged(501, 1000, ours);
    t.applyBlock(new LedgerPoint(1004, ours), new byte[0]);

    assertEquals(1, lines.size(), "the legacy log line still emits");
    assertEquals(1, verdicts.size(), "the structured ledger event emits too");
    ForgeAdoptionTracker.AdoptionVerdict verdict = verdicts.get(0);
    assertEquals(501L, verdict.blockNo());
    assertEquals(1000L, verdict.slot());
    assertEquals(hex(ours), verdict.hashHex());
    assertEquals(Verdict.ADOPTED, verdict.verdict());
    assertEquals(4L, verdict.latencySlots());
    assertEquals(0L, verdict.reorgDepth());
  }

  // ---- the live matcher: ORPHANED (the magic-164 shape) ----

  @Test
  void aBlockTheNetworkOutrunsIsOrphanedWithReorgDepth() {
    List<String> lines = new ArrayList<>();
    ForgeAdoptionTracker t = new ForgeAdoptionTracker(120, lines::add);

    // bean forges block 130850 @ slot 3044585 (the real orphaned magic-164 forge).
    long forgedSlot = 3_044_585L;
    byte[] ours = hash(42);
    t.onForged(130_850, forgedSlot, ours);

    // The network chain we follow marches on past our slot with OTHER blocks (never ours). Three
    // land inside the grace window (still PENDING), the fourth clears grace and triggers the verdict.
    t.applyBlock(new LedgerPoint(forgedSlot + 8, hash(50)), new byte[0]);
    t.applyBlock(new LedgerPoint(forgedSlot + 40, hash(51)), new byte[0]);
    t.applyBlock(new LedgerPoint(forgedSlot + 100, hash(52)), new byte[0]);
    assertTrue(lines.isEmpty(), "still within grace ⇒ no verdict yet");

    t.applyBlock(new LedgerPoint(forgedSlot + 130, hash(53)), new byte[0]); // clears grace (>120)

    assertEquals(1, lines.size());
    String line = lines.get(0);
    assertTrue(line.contains("ORPHANED"), line);
    assertTrue(line.contains("our block 130850 slot 3044585"), line);
    assertTrue(line.contains(hex(ours)), line);
    // depth = the 4 competing network blocks (all at slot ≥ our slot) that the network built
    // instead of ours.
    assertTrue(line.contains("reorg depth 4"), "depth counts blocks that outran ours: " + line);
  }

  @Test
  void adoptionWinsEvenIfSomeCompetingBlocksArrivedFirst() {
    // A block can be re-delivered after a couple of siblings were seen (propagation ordering). As
    // long as the hash comes back before grace expires, it is ADOPTED, not ORPHANED.
    List<String> lines = new ArrayList<>();
    ForgeAdoptionTracker t = new ForgeAdoptionTracker(120, lines::add);

    byte[] ours = hash(7);
    t.onForged(900, 2000, ours);
    t.applyBlock(new LedgerPoint(2005, hash(8)), new byte[0]); // a sibling, within grace
    t.applyBlock(new LedgerPoint(2000, ours), new byte[0]); // our block, followed back

    assertEquals(1, lines.size());
    assertTrue(lines.get(0).contains("ADOPTED"), lines.get(0));
  }

  @Test
  void onFollowedDrivesTheVerdictOnTheSinglePeerPath() {
    // On the leios --target single-peer path bean is stranded on its own fork, so followed network
    // blocks never reach the follow SINK (they don't link to bean's tip). NodeFollower feeds them
    // straight to onFollowed instead — the verdict must resolve from that stream alone.
    List<String> lines = new ArrayList<>();
    ForgeAdoptionTracker t = new ForgeAdoptionTracker(120, lines::add);

    byte[] ours = hash(3);
    t.onForged(700, 5000, ours);
    // The network (followed, not adopted) marches on with other blocks then outruns our slot.
    t.onFollowed(5010, hash(60));
    t.onFollowed(5200, hash(61)); // > 120 past 5000 ⇒ verdict fires
    assertEquals(1, lines.size());
    assertTrue(lines.get(0).contains("our block 700 slot 5000"), lines.get(0));
    assertTrue(lines.get(0).contains("ORPHANED"), lines.get(0));
  }

  @Test
  void eachForgeGetsExactlyOneVerdict() {
    // Two forges; one adopted, one orphaned. Exactly two lines, one per block, no duplicates.
    List<String> lines = new ArrayList<>();
    ForgeAdoptionTracker t = new ForgeAdoptionTracker(50, lines::add);

    byte[] adopted = hash(11);
    byte[] orphaned = hash(22);
    t.onForged(10, 100, adopted);
    t.onForged(11, 110, orphaned);

    t.applyBlock(new LedgerPoint(100, adopted), new byte[0]); // adopt block 10
    // Drive the network well past both slots without re-delivering block 11.
    t.applyBlock(new LedgerPoint(200, hash(99)), new byte[0]); // clears grace for block 11
    // Extra followed blocks must not re-emit a verdict for an already-resolved forge.
    t.applyBlock(new LedgerPoint(210, hash(98)), new byte[0]);

    assertEquals(2, lines.size(), lines.toString());
    assertTrue(lines.stream().anyMatch(l -> l.contains("our block 10 ") && l.contains("ADOPTED")));
    assertTrue(
        lines.stream().anyMatch(l -> l.contains("our block 11 ") && l.contains("ORPHANED")));
    assertFalse(
        lines.stream().anyMatch(l -> l.contains("our block 10 ") && l.contains("ORPHANED")),
        "an adopted block must never later flip to orphaned");
  }
}
