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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.ForgeAdoptionTracker;
import com.zw3rk.bean.node.ForgeAdoptionTracker.AdoptionVerdict;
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
 * Regression for FORGE-5 (2026-07-13 deep review §FORGE-5) — the adoption tracker's verdict was
 * <b>first-writer-wins and terminal</b>: {@link ForgeAdoptionTracker} removed a pending forge the
 * instant it first resolved, and {@code rollbackTo} was a no-op, so a later reorg never corrected
 * an inverted verdict.
 *
 * <p><b>Why it inverted precisely on the worst-adoption net.</b> The grace window is slot-based
 * (120 slots) — ~6 blocks on preview/preprod but only <b>1-2 blocks on leios</b> (f=0.05, 70-180 s
 * gaps). A same-height fork battle can therefore still be live when the tracker first reads the
 * local-canonical chain: our block temporarily carries the height (MATCHES → ADOPTED) but the
 * network then reorgs it out — and the terminal ADOPTED was never revised, so the KPI CSV disagreed
 * with the chain explorer.
 *
 * <p><b>The fix.</b> A verdict is now PROVISIONAL: the entry survives its first resolution and is
 * <em>revised</em> when a later reorg flips the local-canonical answer, until the network has built
 * a density-independent number of blocks past our slot (finalization), at which point the fork is
 * out of the reorg window and the verdict settles.
 */
final class Regression_forge5_fork_reorg_revises_verdict {

  private static byte[] hash(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < h.length; i++) {
      h[i] = (byte) (seed + i);
    }
    return h;
  }

  /** A mutable stand-in for bean's local-canonical chain (block number -> canonical hash). */
  private static final class LocalChain {
    private final Map<Long, byte[]> byNumber = new HashMap<>();
    private final AtomicLong tipSlot = new AtomicLong(Long.MIN_VALUE);

    LongFunction<Optional<byte[]>> oracle() {
      return n -> Optional.ofNullable(byNumber.get(n));
    }

    LongSupplier tipSlot() {
      return tipSlot::get;
    }

    /** Set (or reorg) the canonical hash at a block number, advancing the live tip slot. */
    void put(long blockNo, long slot, byte[] h) {
      byNumber.put(blockNo, h);
      tipSlot.accumulateAndGet(slot, Math::max);
    }
  }

  @Test
  void sameHeightForkResolvedThenReorgedRevisesVerdict() {
    List<AdoptionVerdict> verdicts = new ArrayList<>();
    LocalChain chain = new LocalChain();
    // grace = 5 slots (tiny, like leios where 120 slots is 1-2 blocks): the fork can still be live
    // at the first resolution. verdictSink captures the structured stream.
    ForgeAdoptionTracker t =
        new ForgeAdoptionTracker(
            5, System.out::println, verdicts::add, chain.oracle(), chain.tipSlot());

    byte[] ours = hash(1);
    long slot = 1000;
    t.onForged(500, slot, ours);

    // First resolution: our block temporarily holds height 500 (the fork battle has not settled),
    // and the follow is live. The tracker reads MATCHES → ADOPTED.
    chain.put(500, slot, ours);
    chain.put(501, slot + 10, hash(2)); // clears grace (>5 past slot 1000), live tip advances
    t.onFollowed(slot + 10, hash(2));
    assertEquals(1, verdicts.size(), "the first (provisional) verdict fires once");
    assertEquals(Verdict.ADOPTED, verdicts.get(0).verdict(), "our block held the height ⇒ ADOPTED");
    assertEquals(500L, verdicts.get(0).blockNo());

    // THE REORG: the network wins the same-height battle and replaces our block at 500 with a
    // sibling. bean follows it and rolls back off our block; its local chain now carries the
    // sibling
    // at 500. The OLD tracker had already removed the entry (terminal ADOPTED) and never revisited
    // —
    // the inverted verdict. The fixed tracker REVISES it to ORPHANED.
    chain.put(500, slot + 12, hash(9)); // reorg: number 500 now holds the sibling
    chain.put(502, slot + 20, hash(3)); // network marches on, follow still live
    t.onFollowed(slot + 20, hash(3));

    assertEquals(2, verdicts.size(), "a resolved-then-reorged forge is REVISED, not terminal");
    assertEquals(
        Verdict.ORPHANED,
        verdicts.get(1).verdict(),
        "the reorg that replaced our block at its height corrects the verdict to ORPHANED");
    assertEquals(500L, verdicts.get(1).blockNo(), "…for the same forged block");
  }

  @Test
  void verdictFinalizesAfterEnoughFollowedBlocks() {
    List<AdoptionVerdict> verdicts = new ArrayList<>();
    LocalChain chain = new LocalChain();
    // finalizeBlocks = 3: once the network has built 3 blocks past our slot the fork is out of the
    // reorg window and the verdict settles — a later reorg no longer revises it (bounds memory and
    // avoids revising a genuinely-settled block).
    ForgeAdoptionTracker t =
        new ForgeAdoptionTracker(
            5, 3, System.out::println, verdicts::add, chain.oracle(), chain.tipSlot());

    byte[] ours = hash(1);
    long slot = 2000;
    t.onForged(600, slot, ours);
    chain.put(600, slot, ours);
    // Drive 3 followed blocks past our slot ⇒ the verdict finalizes as ADOPTED.
    chain.put(601, slot + 10, hash(2));
    t.onFollowed(slot + 10, hash(2));
    chain.put(602, slot + 20, hash(3));
    t.onFollowed(slot + 20, hash(3));
    chain.put(603, slot + 30, hash(4));
    t.onFollowed(slot + 30, hash(4));
    assertTrue(verdicts.size() >= 1, "the verdict resolved");
    assertEquals(Verdict.ADOPTED, verdicts.get(verdicts.size() - 1).verdict());
    int finalizedCount = verdicts.size();

    // A late reorg AFTER finalization must NOT revise (the entry is gone).
    chain.put(600, slot + 40, hash(9));
    chain.put(604, slot + 50, hash(5));
    t.onFollowed(slot + 50, hash(5));
    assertEquals(
        finalizedCount,
        verdicts.size(),
        "a reorg past the finalization window does not re-verdict");
  }
}
