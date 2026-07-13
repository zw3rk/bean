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

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.node.ForgeAdoptionLedger;
import com.zw3rk.bean.node.ForgeAdoptionTracker.AdoptionVerdict;
import com.zw3rk.bean.node.ForgeAdoptionTracker.Verdict;
import com.zw3rk.bean.node.forge.BlockProducer.OutcomeReason;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for FORGE-7 (2026-07-13 deep review): adoption KPI rows for forged slots were lost
 * across restarts and silent evictions.
 *
 * <p><b>The defect.</b> {@link ForgeAdoptionLedger} wrote a led-slot's KPI row <em>only</em> once
 * the network adoption verdict resolved ({@code onAdoptionVerdict}); until then the forge lived
 * only in an in-memory {@code pendingByHash} map (bounded, silent-evicting). A restart — deploys
 * are frequent and lockstep — or a wedged follow that never resolves the verdict dropped every
 * in-flight forge: the led slot vanished from {@code forge-adoption-ledger-<net>.csv} entirely,
 * contributing to <em>neither</em> the denominator (a forged-but-unresolved slot) <em>nor</em> the
 * numerator. The KPI was therefore biased downward exactly during an outage window, when adoption
 * is worst.
 *
 * <p><b>The fix.</b> The row is now written <em>immediately</em> on the forge with {@code
 * adoption_status=pending} (carrying the hash + slot so the offline #152 pipeline dedupes by hash
 * and a later verdict row supersedes it), then finalized with a second resolved row on the verdict.
 * The pending row carries {@code eligible_led=true} (so a forged-but-unresolved slot still counts
 * in the denominator) with {@code adopted=""} (so it is never counted by the win-rate numerator —
 * only an ADOPTED verdict row is).
 *
 * <p><b>The pin.</b> A forge writes a durable pending row before any verdict; the row survives a
 * simulated restart (re-reading the durable CSV through a fresh ledger instance whose in-memory
 * pending map is empty); and a verdict on the live instance appends the resolved row for the same
 * hash. Pre-fix, no row existed until the verdict, so the first assertion fails.
 */
final class Regression_forge7_pending_row_survives_restart {

  // CSV column indices into forge-adoption-ledger-<net>.csv (ts_iso,network,slot,pool,eligible_led,
  // outcome_reason,forged,block_no,hash,verdict_source,adoption_status,adopted,skip_reason,...).
  private static final int SLOT = 2;
  private static final int ELIGIBLE_LED = 4;
  private static final int HASH = 8;
  private static final int ADOPTION_STATUS = 10;
  private static final int ADOPTED = 11;

  private static ForgeLoop.Forged forged(long blockNo, long slot, byte[] hash) {
    return new ForgeLoop.Forged(
        blockNo, slot, hash, new byte[0], new byte[0], new byte[0], new byte[0]);
  }

  private static byte[] hash32(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < h.length; i++) {
      h[i] = (byte) (seed + i);
    }
    return h;
  }

  @Test
  void forgeWritesDurablePendingRowThatSurvivesRestartThenVerdictFinalizes() {
    // The durable CSV: a shared row list standing in for forge-adoption-ledger-<net>.csv on disk. A
    // process restart drops the ledger's in-memory pending map but NOT the rows already persisted.
    List<String> csv = new ArrayList<>();
    ForgeAdoptionLedger ledger = new ForgeAdoptionLedger(csv::add);

    byte[] hash = hash32(0xAB);
    String hashHex = HexFormat.of().formatHex(hash);

    // (1) A producer forges a block at an eligible led slot.
    ledger.onLedSlot(
        "preview",
        5000L,
        "beefcafebeefcafe00",
        OutcomeReason.FORGED,
        Boolean.TRUE,
        Optional.of(forged(4200L, 5000L, hash)),
        "2026-07-13T00:00:00Z");

    // FORGE-7 core: the KPI row is DURABLE the instant the block is forged — before any verdict.
    // Pre-fix this wrote nothing (row only on verdict), so this first assertion fails.
    assertEquals(
        1, csv.size(), "a pending row is written immediately on forge, before any verdict");
    String[] pend = csv.get(0).trim().split(",", -1);
    assertEquals("pending", pend[ADOPTION_STATUS], "adoption_status=pending");
    assertEquals(
        "true",
        pend[ELIGIBLE_LED],
        "counts in the eligible-led denominator (forged-but-unresolved)");
    assertEquals("", pend[ADOPTED], "never counted in the win-rate numerator (adopted != true)");
    assertEquals(
        "5000", pend[SLOT], "carries the slot so the offline #152 dedupe/join keys correctly");
    assertEquals(hashHex, pend[HASH], "carries the hash so the offline #152 dedupe keys correctly");

    // (2) Simulate a deploy/restart: a FRESH ledger instance (empty in-memory pending) reopens the
    // same durable CSV. Re-reading it shows the forged slot is STILL recorded — not evaporated.
    ForgeAdoptionLedger afterRestart = new ForgeAdoptionLedger(csv::add);
    assertEquals(1, csv.size(), "the pending row persists across a restart (denominator not lost)");
    assertEquals("pending", csv.get(0).trim().split(",", -1)[ADOPTION_STATUS]);

    // A verdict arriving on the fresh instance (whose pending map is empty) writes no extra row:
    // the
    // durable pending row already stands as the record, so there is nothing to double-count.
    afterRestart.onAdoptionVerdict(
        new AdoptionVerdict(4200L, 5000L, hashHex, Verdict.ADOPTED, 3L, 0L));
    assertEquals(1, csv.size(), "a post-restart verdict with no live pending writes no extra row");

    // (3) On the ORIGINAL (live) instance the verdict finalizes with a second, resolved row for the
    // same hash — the offline #152 pipeline dedupes the pending+resolved pair by hash.
    ledger.onAdoptionVerdict(new AdoptionVerdict(4200L, 5000L, hashHex, Verdict.ADOPTED, 3L, 0L));
    assertEquals(2, csv.size(), "the verdict appends a resolved row on the live instance");
    String[] resolved = csv.get(1).trim().split(",", -1);
    assertEquals(hashHex, resolved[HASH], "same hash → the #152 dedupe collapses the pair");
    assertEquals("adopted", resolved[ADOPTION_STATUS]);
    assertEquals("true", resolved[ADOPTED], "only an ADOPTED verdict enters the numerator");
  }
}
