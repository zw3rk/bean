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
import com.zw3rk.bean.node.ForgeAdoptionTracker.Verdict;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #151 (RCA task #149): {@link ForgeAdoptionTracker} reported every canonical,
 * network-EXTENDED self-forge as ORPHANED — preprod showed 0% adoption while ~80% of the same
 * blocks were on-chain per Koios.
 *
 * <p><b>Mechanism of the bug.</b> The old tracker defined ADOPTED as "we later follow our own
 * forged block back from the upstream (its hash reappears on the follow feed)". But ChainSync NEVER
 * re-delivers a block the node already holds: when bean forges block N it appends N to its ChainDb
 * (tip = N) and then follows peers forward from its own tip, rolling N+1, N+2 (which build ON TOP
 * of N) — it never re-receives N itself. So the followed-hash never equalled the forged hash,
 * ADOPTED never fired, and once the network passed the grace margin the verdict timed out to
 * ORPHANED. The semantics were inverted.
 *
 * <p><b>The pin.</b> This reproduces the exact preprod shape: a forged block that stays canonical
 * (bean's own chain keeps it at its block number) and is EXTENDED by the network (later blocks
 * build on it, which bean adopts, so its tip tracks the network). The tracker MUST report ADOPTED,
 * never ORPHANED. This asserts the local-canonical oracle (task #151): the verdict is read off
 * bean's own chain at block-number N — authoritative because bean follows the network and rolls
 * back off orphaned blocks — not off a hash re-delivery that can never happen.
 */
final class Regression_151_adoption_local_canonical {

  private static byte[] hash(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < h.length; i++) {
      h[i] = (byte) (seed + i);
    }
    return h;
  }

  @Test
  void aCanonicalNetworkExtendedForgeReportsAdoptedNotOrphaned() {
    // bean's local-canonical chain: block number -> hash, plus the adopted tip slot (a healthy,
    // network-tracking follow). This is the ChainDb.atNumber / tip that the production tracker
    // reads.
    Map<Long, byte[]> localByNumber = new HashMap<>();
    AtomicLong localTipSlot = new AtomicLong(Long.MIN_VALUE);

    List<String> lines = new ArrayList<>();
    List<ForgeAdoptionTracker.AdoptionVerdict> verdicts = new ArrayList<>();
    ForgeAdoptionTracker tracker =
        new ForgeAdoptionTracker(
            120,
            lines::add,
            verdicts::add,
            n -> Optional.ofNullable(localByNumber.get(n)),
            localTipSlot::get);

    // The real preprod shape: bean forges block 4902055 @ some slot; the canonical chain's 4902056
    // has parent_hash == our 4902055 (Koios), i.e. the network built ON TOP of our block.
    long forgedBlock = 4_902_055L;
    long forgedSlot = 88_000_000L;
    byte[] ours = hash(55);
    localByNumber.put(forgedBlock, ours); // bean appends its own forge; it stays canonical
    localTipSlot.accumulateAndGet(forgedSlot, Math::max);
    tracker.onForged(forgedBlock, forgedSlot, ours);

    // The network EXTENDS our block. It NEVER re-delivers 4902055 (bean already holds it) — this is
    // exactly the condition the old follow-back logic could never satisfy. bean adopts the
    // descendants, so its tip tracks the network frontier.
    localByNumber.put(forgedBlock + 1, hash(56));
    localTipSlot.accumulateAndGet(forgedSlot + 20, Math::max);
    tracker.onFollowed(forgedSlot + 20, hash(56));

    localByNumber.put(forgedBlock + 2, hash(57));
    localTipSlot.accumulateAndGet(forgedSlot + 200, Math::max); // settles past grace (>120)
    tracker.onFollowed(forgedSlot + 200, hash(57));

    // The bug: exactly one ORPHANED verdict. The fix: exactly one ADOPTED verdict.
    assertEquals(1, verdicts.size(), "one verdict per forge");
    assertEquals(
        Verdict.ADOPTED,
        verdicts.get(0).verdict(),
        "a canonical, network-extended forge is ADOPTED — the old follow-back logic wrongly"
            + " reported ORPHANED because ChainSync never re-delivers a block we already hold");
    assertEquals(1, lines.size());
    assertTrue(lines.get(0).contains("ADOPTED"), lines.get(0));
    assertTrue(lines.get(0).contains("our block 4902055"), lines.get(0));
  }
}
