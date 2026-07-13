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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.node.ForgeAdoptionTracker.Verdict;
import com.zw3rk.bean.node.forge.BlockProducer;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The FAD-09 per-led-slot adoption ledger used to compute adopted / eligible led slots. */
final class ForgeAdoptionLedgerTest {

  private static ForgeLoop.Forged forged(long blockNo, long slot, byte[] hash) {
    return new ForgeLoop.Forged(
        blockNo, slot, hash, new byte[0], new byte[0], new byte[0], new byte[0]);
  }

  private static byte[] hash(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < h.length; i++) {
      h[i] = (byte) (seed + i);
    }
    return h;
  }

  @Test
  void adoptedForgeWritesPendingRowThenFinalizesEligibleLedSlot() {
    List<String> rows = new ArrayList<>();
    ForgeAdoptionLedger ledger = new ForgeAdoptionLedger(rows::add);
    byte[] hash = hash(1);

    ledger.onLedSlot(
        "preview",
        115230955L,
        "deadbeefcafef00d1234",
        BlockProducer.OutcomeReason.FORGED,
        Boolean.TRUE,
        Optional.of(forged(4398374L, 115230955L, hash)),
        "2026-07-04T00:00:00Z");
    // FORGE-7: a DURABLE pending row lands the instant the block is forged — before any verdict —
    // so
    // the led slot survives a restart / wedged follow and stays in the eligible-led denominator.
    assertEquals(1, rows.size(), "a pending row is written the instant the block is forged");
    String[] pend = rows.get(0).trim().split(",", -1);
    assertEquals(17, pend.length, rows.get(0));
    assertEquals("115230955", pend[2], "pending row carries the slot (dedupe/join key)");
    assertEquals("true", pend[4], "pending row counts in the eligible-led denominator");
    assertEquals("true", pend[6], "forged");
    assertEquals(
        HexFormat.of().formatHex(hash), pend[8], "pending row carries the hash (dedupe key)");
    assertEquals("pending", pend[10], "adoption_status=pending");
    assertEquals(
        "", pend[11], "pending is NEVER counted in the win-rate numerator (adopted != true)");

    ledger.onAdoptionVerdict(
        new ForgeAdoptionTracker.AdoptionVerdict(
            4398374L, 115230955L, HexFormat.of().formatHex(hash), Verdict.ADOPTED, 4L, 0L));

    assertEquals(
        2, rows.size(), "the verdict appends a resolved row for the same hash (#152 dedupes)");
    String[] c = rows.get(1).trim().split(",", -1);
    assertEquals(17, c.length, rows.get(1));
    assertEquals("preview", c[1]);
    assertEquals("115230955", c[2]);
    assertEquals("deadbeefcafef00d", c[3]);
    assertEquals("true", c[4], "eligible-led denominator");
    assertEquals("forged", c[5]);
    assertEquals("true", c[6]);
    assertEquals("4398374", c[7]);
    assertEquals(HexFormat.of().formatHex(hash), c[8]);
    assertEquals("local-canonical", c[9]);
    assertEquals("adopted", c[10]);
    assertEquals("true", c[11], "adopted numerator");
    assertEquals("", c[12], "no skip reason for an adopted forge");
    assertEquals("4", c[13], "adoption latency in slots");
    assertEquals("", c[14]);
    assertEquals("", c[15]);
    assertEquals("", c[16]);
  }

  @Test
  void eligibleLedSkipIsAFinalFailureRowWithSkipReason() {
    List<String> rows = new ArrayList<>();
    ForgeAdoptionLedger ledger = new ForgeAdoptionLedger(rows::add);

    ledger.onLedSlot(
        "preview",
        42L,
        "abcd",
        BlockProducer.OutcomeReason.FORGE_VETO,
        Boolean.TRUE,
        Optional.empty(),
        "T");

    assertEquals(1, rows.size());
    String[] c = rows.get(0).trim().split(",", -1);
    assertEquals("true", c[4], "the slot remains in the eligible-led denominator");
    assertEquals("forge_veto", c[5]);
    assertEquals("false", c[6]);
    assertEquals("producer", c[9]);
    assertEquals("not_forged", c[10]);
    assertEquals("false", c[11], "not adopted");
    assertEquals("forge_veto", c[12], "operator-visible skip reason");
  }

  @Test
  void eligibleNoEtaSkipIsAFinalDenominatorFailureRow() {
    List<String> rows = new ArrayList<>();
    ForgeAdoptionLedger ledger = new ForgeAdoptionLedger(rows::add);

    ledger.onLedSlot(
        "preview",
        43L,
        "abcd",
        BlockProducer.OutcomeReason.NO_ETA,
        Boolean.TRUE,
        Optional.empty(),
        "T");

    assertEquals(1, rows.size());
    String[] c = rows.get(0).trim().split(",", -1);
    assertEquals("true", c[4], "missing eta on a known led slot counts in the denominator");
    assertEquals("no_eta", c[5]);
    assertEquals("not_forged", c[10]);
    assertEquals("false", c[11]);
    assertEquals("no_eta", c[12]);
  }

  @Test
  void eligibleNoSigmaSkipIsAFinalDenominatorFailureRow() {
    List<String> rows = new ArrayList<>();
    ForgeAdoptionLedger ledger = new ForgeAdoptionLedger(rows::add);

    ledger.onLedSlot(
        "preview",
        44L,
        "abcd",
        BlockProducer.OutcomeReason.NO_SIGMA,
        Boolean.TRUE,
        Optional.empty(),
        "T");

    assertEquals(1, rows.size());
    String[] c = rows.get(0).trim().split(",", -1);
    assertEquals("true", c[4], "missing sigma on a known led slot counts in the denominator");
    assertEquals("no_sigma", c[5]);
    assertEquals("not_forged", c[10]);
    assertEquals("false", c[11]);
    assertEquals("no_sigma", c[12]);
  }

  @Test
  void orphanedForgeFinalizesEligibleRowAsNotAdopted() {
    List<String> rows = new ArrayList<>();
    ForgeAdoptionLedger ledger = new ForgeAdoptionLedger(rows::add);
    byte[] hash = hash(7);

    ledger.onLedSlot(
        "preview",
        200L,
        "deadbeefcafef00d1234",
        BlockProducer.OutcomeReason.FORGED,
        Boolean.TRUE,
        Optional.of(forged(88L, 200L, hash)),
        "T");
    // FORGE-7: the pending row is written first (durable denominator), then the verdict row.
    assertEquals(1, rows.size(), "pending row written on forge");
    assertEquals("pending", rows.get(0).trim().split(",", -1)[10]);

    ledger.onAdoptionVerdict(
        new ForgeAdoptionTracker.AdoptionVerdict(
            88L, 200L, HexFormat.of().formatHex(hash), Verdict.ORPHANED, 0L, 5L));

    assertEquals(2, rows.size(), "the verdict appends the resolved row");
    String[] c = rows.get(1).trim().split(",", -1);
    assertEquals("local-canonical", c[9]);
    assertEquals("orphaned", c[10]);
    assertEquals("false", c[11], "orphaned led slot stays denominator-only");
    assertEquals("orphaned", c[12]);
    assertEquals("", c[13]);
    assertEquals("5", c[14], "reorg depth explains the loss");
  }

  @Test
  void unknownVerdictDoesNotCreateAKpiRow() {
    List<String> rows = new ArrayList<>();
    ForgeAdoptionLedger ledger = new ForgeAdoptionLedger(rows::add);

    ledger.onAdoptionVerdict(
        new ForgeAdoptionTracker.AdoptionVerdict(
            1L, 2L, HexFormat.of().formatHex(hash(99)), Verdict.ORPHANED, 0L, 5L));

    assertTrue(rows.isEmpty(), "a hash-only verdict without a led-slot row cannot enter the KPI");
  }

  @Test
  void nonLedSlotIsNotWrittenToTheDenominatorLedger() {
    List<String> rows = new ArrayList<>();
    ForgeAdoptionLedger ledger = new ForgeAdoptionLedger(rows::add);

    ledger.onLedSlot(
        "preview",
        10L,
        "abcd",
        BlockProducer.OutcomeReason.NOT_LED,
        Boolean.FALSE,
        Optional.empty(),
        "T");

    assertTrue(rows.isEmpty(), "non-led slots are outside adopted / eligible led slots");
  }
}
