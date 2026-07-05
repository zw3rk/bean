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

import com.zw3rk.bean.node.ForgeAdoptionTracker.LocalChainMatch;
import com.zw3rk.bean.node.ForgeAdoptionTracker.Verdict;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

/**
 * TDD for {@link ForgeAdoptionTracker}: the per-forge network adoption verdict (task #114/#151).
 * The verdict is read off bean's OWN local-canonical chain (task #151): because bean follows the
 * network and rolls back off orphaned blocks, once the followed network tip has settled past a
 * forged block's slot, {@code chainDb.atNumber(N)} tells the truth — it carries our hash iff the
 * network kept our block, a different hash iff it replaced it. The prior "follow it back by hash"
 * design was inverted: ChainSync never re-delivers a block we already hold, so a canonical,
 * network-EXTENDED forge NEVER matched and every self-forge timed out to ORPHANED (preprod 0% while
 * 80% on-chain).
 *
 * <p>A liveness guard keeps the oracle honest: it is trusted only while bean's follow demonstrably
 * tracks the network (adopted tip within the caught-up threshold of the followed frontier); a
 * wedged follow (bean pinned to its own fork while the network races ahead) resolves PENDING, never
 * a spurious ADOPTED off our own frozen chain.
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

  /** A mutable stand-in for bean's local-canonical chain: block number -> canonical hash. */
  private static final class LocalChain {
    private final Map<Long, byte[]> byNumber = new HashMap<>();
    private final AtomicLong tipSlot = new AtomicLong(Long.MIN_VALUE);

    LongFunction<Optional<byte[]>> oracle() {
      return n -> Optional.ofNullable(byNumber.get(n));
    }

    LongSupplier tipSlot() {
      return tipSlot::get;
    }

    /**
     * Adopt a block at number/slot with a hash — advances the local tip slot (a healthy follow).
     */
    void adopt(long blockNo, long slot, byte[] h) {
      byNumber.put(blockNo, h);
      tipSlot.accumulateAndGet(slot, Math::max);
    }

    /** Freeze bean's local tip at a slot (the wedge: bean stops adopting network blocks). */
    void freezeTipAt(long slot) {
      tipSlot.set(slot);
    }
  }

  // ---- the pure decision ----

  @Test
  void decideIsPendingUntilPastGrace() {
    // Inside the grace/volatile window no verdict fires regardless of the local chain / liveness.
    assertEquals(
        Verdict.PENDING, ForgeAdoptionTracker.decide(false, true, LocalChainMatch.MATCHES));
    assertEquals(
        Verdict.PENDING, ForgeAdoptionTracker.decide(false, true, LocalChainMatch.DIFFERS));
  }

  @Test
  void decidePastGraceReadsTheLocalCanonicalChain() {
    assertEquals(Verdict.ADOPTED, ForgeAdoptionTracker.decide(true, true, LocalChainMatch.MATCHES));
    assertEquals(
        Verdict.ORPHANED, ForgeAdoptionTracker.decide(true, true, LocalChainMatch.DIFFERS));
    // Our chain has not reached N yet (transient after a deep rollback) ⇒ inconclusive, not
    // orphaned.
    assertEquals(Verdict.PENDING, ForgeAdoptionTracker.decide(true, true, LocalChainMatch.ABSENT));
  }

  @Test
  void decideNeverTrustsAWedgedFollow() {
    // The #114 hazard: a stuck follow leaves our own block on our frozen fork, so the oracle would
    // say MATCHES — but the network may have orphaned it. A non-live follow must resolve PENDING.
    assertEquals(
        Verdict.PENDING, ForgeAdoptionTracker.decide(true, false, LocalChainMatch.MATCHES));
    assertEquals(
        Verdict.PENDING, ForgeAdoptionTracker.decide(true, false, LocalChainMatch.DIFFERS));
  }

  @Test
  void followTrackingNetworkIsTheCaughtUpThreshold() {
    // Live: bean's tip is within the caught-up threshold of the followed frontier.
    assertTrue(ForgeAdoptionTracker.followTrackingNetwork(1_000, 1_000));
    assertTrue(
        ForgeAdoptionTracker.followTrackingNetwork(1_000, 1_000 + ForgeSyncGate.MAX_SLOTS_BEHIND));
    // Wedged: the network raced far past bean's frozen tip.
    assertFalse(
        ForgeAdoptionTracker.followTrackingNetwork(
            1_000, 1_000 + ForgeSyncGate.MAX_SLOTS_BEHIND + 1));
    // Unknown ⇒ not trusted.
    assertFalse(ForgeAdoptionTracker.followTrackingNetwork(Long.MIN_VALUE, 1_000));
    assertFalse(ForgeAdoptionTracker.followTrackingNetwork(1_000, Long.MIN_VALUE));
  }

  // ---- the live matcher: ADOPTED (the canonical, network-extended forge — the #151 shape) ----

  @Test
  void aForgeThatStaysCanonicalIsAdoptedNotOrphaned() {
    List<String> lines = new ArrayList<>();
    LocalChain chain = new LocalChain();
    ForgeAdoptionTracker t =
        new ForgeAdoptionTracker(120, lines::add, chain.oracle(), chain.tipSlot());

    byte[] ours = hash(1);
    // bean forges block 500 @ slot 1000 and appends it to its own chain.
    chain.adopt(500, 1000, ours);
    t.onForged(500, 1000, ours);
    assertTrue(lines.isEmpty(), "no verdict before the network settles past the slot");

    // The network EXTENDS our block: it never re-delivers 500 (we already hold it), it rolls
    // 501/502 forward, which build ON TOP of 500 — bean adopts them, tracking the network tip.
    chain.adopt(501, 1010, hash(2));
    t.onFollowed(1010, hash(2));
    chain.adopt(502, 1130, hash(3)); // clears grace (>120 past slot 1000)
    t.onFollowed(1130, hash(3));

    assertEquals(1, lines.size(), lines.toString());
    String line = lines.get(0);
    assertTrue(line.contains("ADOPTED"), line);
    assertTrue(line.contains("our block 500 slot 1000"), line);
    assertTrue(line.contains(hex(ours)), "the full hash is emitted for the CSV join: " + line);
  }

  @Test
  void structuredVerdictSinkReceivesAdoptionDetails() {
    List<String> lines = new ArrayList<>();
    List<ForgeAdoptionTracker.AdoptionVerdict> verdicts = new ArrayList<>();
    LocalChain chain = new LocalChain();
    ForgeAdoptionTracker t =
        new ForgeAdoptionTracker(120, lines::add, verdicts::add, chain.oracle(), chain.tipSlot());

    byte[] ours = hash(2);
    chain.adopt(501, 1000, ours);
    t.onForged(501, 1000, ours);
    chain.adopt(502, 1200, hash(9));
    t.onFollowed(1200, hash(9)); // settles past grace

    assertEquals(1, lines.size(), "the legacy log line still emits");
    assertEquals(1, verdicts.size(), "the structured ledger event emits too");
    ForgeAdoptionTracker.AdoptionVerdict verdict = verdicts.get(0);
    assertEquals(501L, verdict.blockNo());
    assertEquals(1000L, verdict.slot());
    assertEquals(hex(ours), verdict.hashHex());
    assertEquals(Verdict.ADOPTED, verdict.verdict());
    assertEquals(200L, verdict.latencySlots());
    assertEquals(0L, verdict.reorgDepth());
  }

  // ---- the live matcher: ORPHANED (a sibling replaced our block at its height) ----

  @Test
  void aForgeReplacedBySiblingAtItsNumberIsOrphaned() {
    List<String> lines = new ArrayList<>();
    LocalChain chain = new LocalChain();
    ForgeAdoptionTracker t =
        new ForgeAdoptionTracker(120, lines::add, chain.oracle(), chain.tipSlot());

    long forgedSlot = 3_044_585L;
    byte[] ours = hash(42);
    // bean forges 130850, but the network built a DIFFERENT block at height 130850. bean follows
    // the network and reorgs onto it: its local chain now carries the sibling at 130850.
    t.onForged(130_850, forgedSlot, ours);
    byte[] sibling = hash(70);
    chain.adopt(130_850, forgedSlot + 2, sibling); // reorg: our number now holds the sibling

    // The network marches past our slot; a few blocks land inside grace, then one clears it.
    chain.adopt(130_851, forgedSlot + 8, hash(50));
    t.onFollowed(forgedSlot + 8, hash(50));
    chain.adopt(130_852, forgedSlot + 40, hash(51));
    t.onFollowed(forgedSlot + 40, hash(51));
    chain.adopt(130_853, forgedSlot + 100, hash(52));
    t.onFollowed(forgedSlot + 100, hash(52));
    assertTrue(lines.isEmpty(), "still within grace ⇒ no verdict yet");

    chain.adopt(130_854, forgedSlot + 130, hash(53));
    t.onFollowed(forgedSlot + 130, hash(53)); // clears grace (>120)

    assertEquals(1, lines.size());
    String line = lines.get(0);
    assertTrue(line.contains("ORPHANED"), line);
    assertTrue(line.contains("our block 130850 slot 3044585"), line);
    assertTrue(line.contains(hex(ours)), line);
    // depth counts the network blocks that outran ours (all four followed blocks past our slot).
    assertTrue(line.contains("reorg depth 4"), "depth counts blocks that outran ours: " + line);
  }

  @Test
  void aWedgedFollowNeverMasqueradesAsAdopted() {
    // The #114 magic-164 wedge: bean's tip stays pinned to its own forge while the network races
    // ahead. The follow feed still advances the observed frontier (per-header onFollowed), but bean
    // never reorgs — so its own block sits on the frozen fork and the local oracle would say
    // MATCHES. The liveness guard must catch this and hold PENDING, never a spurious ADOPTED.
    List<String> lines = new ArrayList<>();
    LocalChain chain = new LocalChain();
    ForgeAdoptionTracker t =
        new ForgeAdoptionTracker(120, lines::add, chain.oracle(), chain.tipSlot());

    byte[] ours = hash(7);
    long forgedSlot = 5000;
    chain.adopt(700, forgedSlot, ours); // our block on our own fork
    t.onForged(700, forgedSlot, ours);
    chain.freezeTipAt(forgedSlot); // bean stops adopting — wedged on its own fork

    // The network frontier races far past our slot (headers keep arriving) but bean does not
    // follow.
    t.onFollowed(forgedSlot + 200, hash(60));
    t.onFollowed(forgedSlot + 400, hash(61)); // >> grace, but bean is wedged

    assertTrue(lines.isEmpty(), "a wedged follow must not verdict — PENDING, not a false ADOPTED");
  }

  @Test
  void onFollowedDrivesTheVerdictOnTheSinglePeerPath() {
    // On the leios --target single-peer path bean forges on its own fork and reorgs onto the
    // network branch when it wins. Once bean has adopted the network's block at our number and the
    // follow is live, the verdict resolves off the local chain from the onFollowed stream alone.
    List<String> lines = new ArrayList<>();
    LocalChain chain = new LocalChain();
    ForgeAdoptionTracker t =
        new ForgeAdoptionTracker(120, lines::add, chain.oracle(), chain.tipSlot());

    byte[] ours = hash(3);
    t.onForged(700, 5000, ours);
    // The network wins: bean reorgs so number 700 now holds the network's block, and follows on.
    byte[] networkAt700 = hash(80);
    chain.adopt(700, 5001, networkAt700);
    chain.adopt(701, 5010, hash(60));
    t.onFollowed(5010, hash(60));
    chain.adopt(702, 5200, hash(61));
    t.onFollowed(5200, hash(61)); // > 120 past 5000 ⇒ verdict fires
    assertEquals(1, lines.size());
    assertTrue(lines.get(0).contains("our block 700 slot 5000"), lines.get(0));
    assertTrue(lines.get(0).contains("ORPHANED"), lines.get(0));
  }

  @Test
  void eachForgeGetsExactlyOneVerdict() {
    // Two forges; one stays canonical (adopted), one is replaced at its number (orphaned). Exactly
    // two lines, one per block, no duplicates, and an adopted block never later flips to orphaned.
    List<String> lines = new ArrayList<>();
    LocalChain chain = new LocalChain();
    ForgeAdoptionTracker t =
        new ForgeAdoptionTracker(50, lines::add, chain.oracle(), chain.tipSlot());

    byte[] adopted = hash(11);
    byte[] orphaned = hash(22);
    chain.adopt(10, 100, adopted); // 10 stays canonical
    t.onForged(10, 100, adopted);
    t.onForged(11, 110, orphaned);
    chain.adopt(11, 111, hash(33)); // 11 replaced by a sibling at its number

    // Drive the network well past both slots.
    chain.adopt(12, 200, hash(99));
    t.onFollowed(200, hash(99)); // clears grace (>50) for both
    // Extra followed blocks must not re-emit a verdict for an already-resolved forge.
    chain.adopt(13, 210, hash(98));
    t.onFollowed(210, hash(98));

    assertEquals(2, lines.size(), lines.toString());
    assertTrue(lines.stream().anyMatch(l -> l.contains("our block 10 ") && l.contains("ADOPTED")));
    assertTrue(lines.stream().anyMatch(l -> l.contains("our block 11 ") && l.contains("ORPHANED")));
    assertFalse(
        lines.stream().anyMatch(l -> l.contains("our block 10 ") && l.contains("ORPHANED")),
        "an adopted block must never later flip to orphaned");
  }
}
