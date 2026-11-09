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

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.node.ForgeAdoptionTracker.Verdict;
import com.zw3rk.bean.node.forge.BlockProducer;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * ZD55: {@link ForgeAdoptionTracker} REVISES a verdict when a reorg flips it (FORGE-5), but {@link
 * ForgeAdoptionLedger} dropped the pending entry on the first verdict, so every later revision was
 * discarded and the KPI CSV kept the superseded one for ever.
 */
final class Regression_zd55_revised_adoption_verdict_reaches_the_ledger {

  private static byte[] hash(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < h.length; i++) {
      h[i] = (byte) (seed + i);
    }
    return h;
  }

  private static ForgeAdoptionLedger ledgerWithForge(List<String> rows, byte[] hash) {
    ForgeAdoptionLedger ledger = new ForgeAdoptionLedger(rows::add);
    ledger.onLedSlot(
        "preview",
        500L,
        "deadbeefcafef00d1234",
        BlockProducer.OutcomeReason.FORGED,
        Boolean.TRUE,
        Optional.of(
            new ForgeLoop.Forged(
                77L, 500L, hash, new byte[0], new byte[0], new byte[0], new byte[0])),
        "T");
    return ledger;
  }

  private static ForgeAdoptionTracker.AdoptionVerdict verdict(byte[] hash, Verdict v) {
    return new ForgeAdoptionTracker.AdoptionVerdict(
        77L, 500L, HexFormat.of().formatHex(hash), v, 3L, v == Verdict.ORPHANED ? 2L : 0L);
  }

  @Test
  void anAdoptedVerdictRevisedToOrphanedAppendsTheOrphanedRow() {
    List<String> rows = new ArrayList<>();
    byte[] hash = hash(1);
    ForgeAdoptionLedger ledger = ledgerWithForge(rows, hash);

    ledger.onAdoptionVerdict(verdict(hash, Verdict.ADOPTED));
    ledger.onAdoptionVerdict(verdict(hash, Verdict.ORPHANED)); // a reorg flipped it (FORGE-5)

    assertEquals(3, rows.size(), "pending row, the first verdict, and the revision");
    String[] last = rows.get(2).trim().split(",", -1);
    assertEquals("orphaned", last[10], "the last row per hash is the settled answer");
    assertEquals("false", last[11], "and it is not in the win-rate numerator");
    assertEquals("adopted", rows.get(1).trim().split(",", -1)[10]);
  }

  @Test
  void anOrphanedVerdictRevisedToAdoptedAppendsTheAdoptedRow() {
    List<String> rows = new ArrayList<>();
    byte[] hash = hash(9);
    ForgeAdoptionLedger ledger = ledgerWithForge(rows, hash);

    ledger.onAdoptionVerdict(verdict(hash, Verdict.ORPHANED));
    ledger.onAdoptionVerdict(verdict(hash, Verdict.ADOPTED));

    String[] last = rows.get(rows.size() - 1).trim().split(",", -1);
    assertEquals("adopted", last[10]);
    assertEquals("true", last[11]);
  }

  @Test
  void aVerdictForAnUnknownHashStillCreatesNoRow() {
    List<String> rows = new ArrayList<>();
    ForgeAdoptionLedger ledger = ledgerWithForge(rows, hash(1));

    ledger.onAdoptionVerdict(verdict(hash(200), Verdict.ADOPTED));

    assertEquals(1, rows.size(), "only the pending row of the forged block");
  }
}
