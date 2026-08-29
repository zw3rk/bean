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

import com.zw3rk.bean.node.ForgeAdoptionTracker.AdoptionVerdict;
import com.zw3rk.bean.node.ForgeAdoptionTracker.Verdict;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * {@link ForgePoisonBench} — the 2026-08-28 magic-164 orphan-run containment (19 consecutive
 * orphaned self-forges, every non-empty body poisoned by a mempool residue the network refuses).
 *
 * <p>The bench watches the {@link ForgeAdoptionTracker} verdict stream and strikes the riders of
 * <b>refusal-shaped</b> orphans only — the network replaced our block at the same height with a
 * block whose slot is beyond the VRF-tiebreak window, i.e. it had ours in hand and declined to
 * build on it. Honest races (same-height winners inside the tiebreak window) and propagation losses
 * never bench anything; benched transactions stay in the mempool and keep relaying — the bench only
 * keeps them out of OUR next bodies, and it always expires.
 */
final class ForgePoisonBenchTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >> 8);
    id[1] = (byte) seed;
    return id;
  }

  private static byte[] blockHash(int seed) {
    byte[] h = new byte[32];
    h[31] = (byte) seed;
    h[30] = (byte) (seed >> 8);
    return h;
  }

  /** A bench over a controllable canonical chain (block number → winner slot). */
  private static final class Fixture {
    final Map<Long, Long> winnerSlotAt = new HashMap<>();
    final List<String> lines = new ArrayList<>();
    final ForgePoisonBench bench =
        new ForgePoisonBench(
            n -> {
              Long s = winnerSlotAt.get(n);
              return s == null ? OptionalLong.empty() : OptionalLong.of(s);
            },
            lines::add);

    void orphaned(long blockNo, long ourSlot, byte[] hash, long winnerSlot) {
      winnerSlotAt.put(blockNo, winnerSlot);
      bench.onVerdict(
          new AdoptionVerdict(blockNo, ourSlot, HEX.formatHex(hash), Verdict.ORPHANED, 0, 3));
    }

    void adopted(long blockNo, long ourSlot, byte[] hash) {
      bench.onVerdict(
          new AdoptionVerdict(blockNo, ourSlot, HEX.formatHex(hash), Verdict.ADOPTED, 40, 0));
    }
  }

  // ---- the failing case (−): the 2026-08-28 defect — nothing benched a refused body ----

  @Test
  void refusalShapedOrphans_benchTheRiders() {
    Fixture f = new Fixture();
    byte[] t1 = txId(1);
    byte[] t2 = txId(2);
    // Two consecutive self-forges carrying the same residue; the network replaces each at the
    // same height with a block 10+ slots LATER — it had ours and refused it (the incident's
    // +10/+25/+36/+62 winners).
    f.bench.onForged(100, 1000, blockHash(1), List.of(t1, t2));
    f.orphaned(100, 1000, blockHash(1), 1010);
    assertFalse(f.bench.isBenched(t1, 1011), "one refusal is not yet evidence — no bench");
    f.bench.onForged(101, 1030, blockHash(2), List.of(t1, t2));
    f.orphaned(101, 1030, blockHash(2), 1055);
    assertTrue(f.bench.isBenched(t1, 1056), "two refusal-shaped strikes bench the rider");
    assertTrue(f.bench.isBenched(t2, 1056), "every rider of the refused bodies is benched");
  }

  // ---- correct cases (+): the shapes that must NEVER bench ----

  @Test
  void tiebreakWindowLoss_neverStrikes() {
    Fixture f = new Fixture();
    byte[] t1 = txId(1);
    for (int i = 0; i < 6; i++) {
      long slot = 1000 + i * 40L;
      f.bench.onForged(100 + i, slot, blockHash(i), List.of(t1));
      // The winner sits INSIDE the VRF-tiebreak window (ours+1 .. ours+5): an honest slot battle
      // (ChainOrder Restricted(5)), not a refusal. It must never strike.
      f.orphaned(100 + i, slot, blockHash(i), slot + 1 + (i % 5));
    }
    assertFalse(f.bench.isBenched(t1, 2000), "tiebreak losses are honest bad luck, never benched");
  }

  @Test
  void unknownWinner_neverStrikes() {
    Fixture f = new Fixture();
    byte[] t1 = txId(1);
    for (int i = 0; i < 6; i++) {
      long slot = 1000 + i * 40L;
      f.bench.onForged(100 + i, slot, blockHash(i), List.of(t1));
      // No canonical block resolvable at our height (deep rollback in flight): the refusal shape
      // is unprovable, so no strike.
      f.bench.onVerdict(
          new AdoptionVerdict(100 + i, slot, HEX.formatHex(blockHash(i)), Verdict.ORPHANED, 0, 3));
    }
    assertFalse(f.bench.isBenched(t1, 2000), "an unresolvable winner never strikes");
  }

  @Test
  void adoption_clearsStrikesAndRun() {
    Fixture f = new Fixture();
    byte[] t1 = txId(1);
    f.bench.onForged(100, 1000, blockHash(1), List.of(t1));
    f.orphaned(100, 1000, blockHash(1), 1010);
    // The tx rides a block the network KEEPS: it is mined — every strike it carried is void.
    f.bench.onForged(101, 1030, blockHash(2), List.of(t1));
    f.adopted(101, 1030, blockHash(2));
    f.bench.onForged(102, 1060, blockHash(3), List.of(t1));
    f.orphaned(102, 1060, blockHash(3), 1070);
    assertFalse(
        f.bench.isBenched(t1, 1071),
        "adoption cleared the first strike, so one later refusal is again below the threshold");
  }

  @Test
  void revisedVerdict_orphanedThenAdopted_unbenches() {
    Fixture f = new Fixture();
    byte[] t1 = txId(1);
    f.bench.onForged(100, 1000, blockHash(1), List.of(t1));
    f.orphaned(100, 1000, blockHash(1), 1010);
    f.bench.onForged(101, 1030, blockHash(2), List.of(t1));
    f.orphaned(101, 1030, blockHash(2), 1055);
    assertTrue(f.bench.isBenched(t1, 1056));
    // FORGE-5 revision: a reorg flips block 101's verdict to ADOPTED — the strike it contributed
    // must be withdrawn (and the mined tx's entry cleared entirely).
    f.adopted(101, 1030, blockHash(2));
    assertFalse(f.bench.isBenched(t1, 1057), "a revised-to-adopted block withdraws its strike");
  }

  @Test
  void benchExpires_thenRetries_andDeepensOnRepeat() {
    Fixture f = new Fixture();
    byte[] t1 = txId(1);
    f.bench.onForged(100, 1000, blockHash(1), List.of(t1));
    f.orphaned(100, 1000, blockHash(1), 1010);
    f.bench.onForged(101, 1030, blockHash(2), List.of(t1));
    f.orphaned(101, 1030, blockHash(2), 1040);
    assertTrue(f.bench.isBenched(t1, 1041), "benched at the strike threshold");
    long firstRelease = f.bench.benchedUntil(t1);
    assertTrue(firstRelease > 1040, "the bench has a release slot");
    assertFalse(f.bench.isBenched(t1, firstRelease), "the bench EXPIRES — the tx gets a retry");
    // The retry rides another refusal-shaped orphan: the bench deepens (exponential backoff).
    f.bench.onForged(102, firstRelease + 5, blockHash(3), List.of(t1));
    f.orphaned(102, firstRelease + 5, blockHash(3), firstRelease + 20);
    long secondRelease = f.bench.benchedUntil(t1);
    assertTrue(
        secondRelease - (firstRelease + 20) > firstRelease - 1040,
        "a repeat offender is benched for longer");
  }

  @Test
  void emptyBodies_neverStrike_andDontCountTowardThePoisonRun() {
    Fixture f = new Fixture();
    for (int i = 0; i < 10; i++) {
      long slot = 1000 + i * 40L;
      f.bench.onForged(100 + i, slot, blockHash(i), List.of());
      f.orphaned(100 + i, slot, blockHash(i), slot + 30);
    }
    assertEquals(0, f.bench.consecutiveNonEmptyOrphans(), "empty bodies are the propagation class");
    assertTrue(
        f.lines.stream().noneMatch(l -> l.contains("[forge-poison]")),
        "no poison alarm for empty-body orphans");
  }

  // ---- defect B: the self-detection alarm (always on, filter flag or not) ----

  @Test
  void threeConsecutiveNonEmptyOrphans_raiseTheAlarm() {
    Fixture f = new Fixture();
    byte[] t1 = txId(1);
    for (int i = 0; i < 3; i++) {
      long slot = 1000 + i * 40L;
      f.bench.onForged(100 + i, slot, blockHash(i), List.of(t1));
      f.orphaned(100 + i, slot, blockHash(i), slot + 2); // even honest-shaped orphans count
    }
    assertTrue(
        f.lines.stream().anyMatch(l -> l.contains("[forge-poison]") && l.contains("3 consecutive")),
        "three consecutive non-empty orphans must be announced loudly: " + f.lines);
  }

  @Test
  void alarmEscalatesByDoubling_notEveryOrphan() {
    Fixture f = new Fixture();
    byte[] t1 = txId(1);
    for (int i = 0; i < 12; i++) {
      long slot = 1000 + i * 40L;
      f.bench.onForged(100 + i, slot, blockHash(i), List.of(t1));
      f.orphaned(100 + i, slot, blockHash(i), slot + 30);
    }
    long alarms = f.lines.stream().filter(l -> l.contains("consecutive")).count();
    assertEquals(3, alarms, "alarm at 3, 6 and 12 — doubling, not spam: " + f.lines);
  }

  @Test
  void adoptedEmptyBlocks_dontMaskAnOngoingBodyRefusalRun() {
    Fixture f = new Fixture();
    byte[] t1 = txId(1);
    // The incident shape: non-empty forges refused while interleaved EMPTY forges are adopted
    // (12:31–16:47Z: 83808/83874/83937 empty-adopted between the refused bodies). An adopted
    // empty body says nothing about body acceptance — the run must keep counting, or a poison
    // regime alternating empty-adopted / retry-orphaned never re-alarms.
    int blockNo = 100;
    long slot = 1000;
    for (int i = 0; i < 3; i++) {
      f.bench.onForged(blockNo, slot, blockHash(blockNo), List.of(t1));
      f.orphaned(blockNo, slot, blockHash(blockNo), slot + 30);
      blockNo++;
      slot += 40;
      f.bench.onForged(blockNo, slot, blockHash(blockNo), List.of());
      f.adopted(blockNo, slot, blockHash(blockNo));
      blockNo++;
      slot += 40;
    }
    assertEquals(
        3,
        f.bench.consecutiveNonEmptyOrphans(),
        "the run counts BODY verdicts only — adopted empties are neutral");
    assertTrue(
        f.lines.stream().anyMatch(l -> l.contains("3 consecutive")),
        "the alarm still fires through interleaved empty adoptions: " + f.lines);
    // A non-empty ADOPTED body IS a body verdict: it breaks the run.
    f.bench.onForged(blockNo, slot, blockHash(blockNo), List.of(t1));
    f.adopted(blockNo, slot, blockHash(blockNo));
    assertEquals(0, f.bench.consecutiveNonEmptyOrphans(), "an accepted body resets the run");
  }

  @Test
  void duplicateVerdictTransition_strikesOnce() {
    Fixture f = new Fixture();
    byte[] t1 = txId(1);
    f.bench.onForged(100, 1000, blockHash(1), List.of(t1));
    f.orphaned(100, 1000, blockHash(1), 1020);
    // The tracker CAS guarantees one emit per transition, but the bench must also be idempotent.
    f.orphaned(100, 1000, blockHash(1), 1020);
    f.orphaned(100, 1000, blockHash(1), 1020);
    assertFalse(f.bench.isBenched(t1, 1021), "one block contributes at most one strike");
  }
}
