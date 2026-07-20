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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import java.lang.foreign.MemorySegment;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: {@code cardano-cli query tip}'s client-computed {@code syncProgress} must read
 * ~100.00 for a mainnet/preprod node genuinely at tip, not ~67-69% or some other Byron-skewed
 * fraction.
 *
 * <p>{@code syncProgress} is <b>entirely client-side</b> (bean serves no such field itself — {@code
 * grep syncProgress} over the Java sources returns nothing): cardano-cli's {@code query tip} fires
 * {@code GetSystemStart} + {@code GetInterpreter} (era history) + {@code GetChainPoint}, then
 * computes (verified against the local {@code cardano-cli} checkout, {@code
 * Cardano.CLI.EraBased.Query.Run}):
 *
 * <pre>{@code
 * tipTime  = getProgress(tipSlot, eraHistory)          -- Qry.slotToWallclock, RelativeTime seconds
 * nowTime  = now - systemStart                          -- RelativeTime seconds
 * percentage = min(tipTime + tolerance(600s), nowTime) / nowTime * 100
 * }</pre>
 *
 * <p>This test reproduces that exact formula (era-list walk = {@code
 * Ouroboros.Consensus.HardFork.History.Qry}'s {@code evalExprInEra}/{@code runQuery}: try each
 * served {@code EraSummary} in order, linear-interpolate {@code time = eraStart.time + (slot -
 * eraStart.slot) * slotLength}, and only accept it if it is within a bounded era's end) driven by
 * bean's <em>actually served</em> {@code GetSystemStart}/{@code GetInterpreter} bytes — not a
 * hand-approximation — so a regression in either query is caught here even though neither carries a
 * {@code syncProgress} field of its own.
 *
 * <p><b>Root cause of the live ~67.69% mainnet reading (2026-07-19):</b> reproducing the exact
 * figure requires the <i>pre</i>-fix {@code interpreter()} (a single Preview-shaped, uniformly-1s-
 * per-slot era history for every network — fixed on master by commit 160876a6a, 2026-06-13,
 * "node-app: per-network N2C era-history so query tip reports the right epoch"); driving that shape
 * with the real ZW3RK mainnet golden slot below (192,908,848 @ 2026-07-19T15:32:19Z, the same
 * golden pair {@link Regression_mainnet_byron_slot_offset} pins) reproduces ~69.3% — so the live
 * number reflects a deployed binary that predates that fix. <b>This regression instead targets the
 * smaller defect still live on master at the time of writing:</b> {@code
 * LocalStateQueryDispatcher.systemStart()} hand-rolled its own per-network genesis-instant table
 * instead of reusing {@link SlotTime#forNetwork} — wrong for Mainnet (missing the
 * 2017-09-23T21:44:51Z time-of-day, ~78,291s short, so `syncProgress` at tip asymptotes to ~99.97%
 * and never reads a clean 100.00) and wrong for PreProd (used the Byron→Shelley *transition*
 * instant 2022-06-21T00:00:00Z — absolute slot 86,400 — as if it were genesis, 20 days late vs the
 * real 2022-06-01T00:00:00Z). The fix reuses {@link SlotTime#forNetwork} for {@code
 * GetSystemStart}, the same Byron-aware genesis source {@code interpreter()} already derives its
 * era boundaries from (via {@code EpochSchedule}) — one genesis-time source, not two.
 */
final class Regression_n2c_syncprogress_byron_prefix {

  private static final long MAINNET_MAGIC = 764_824_073L;
  private static final long PREPROD_MAGIC = 1L;
  private static final long PREVIEW_MAGIC = 2L;

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static final byte[] GET_SYSTEM_START = hex("81 01");
  private static final byte[] GET_INTERPRETER = hex("82 00 82 02 81 00");

  /** One decoded {@code EraSummary}: start/end Bound (seconds, slot, epoch) + slot length. */
  private record EraSummary(
      long startTimeSec,
      long startSlot,
      Long endTimeSec, // null = EraUnbounded
      long endSlot,
      long slotLengthSec) {}

  /** Decode {@code SystemStart = [year, dayOfYear, picosecondsOfDay]} to POSIX seconds. */
  private static long decodeSystemStartSeconds(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    r.readArrayHeader();
    long year = r.readUInt();
    long dayOfYear = r.readUInt();
    long picosOfDay = r.readUInt();
    long dayStartEpochSec = LocalDate.ofYearDay((int) year, (int) dayOfYear).toEpochDay() * 86_400L;
    return dayStartEpochSec + picosOfDay / 1_000_000_000_000L;
  }

  /** Decode the {@code Summary} (list of {@code EraSummary}) GetInterpreter returns. */
  private static List<EraSummary> decodeEraSummaries(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long n = r.readArrayHeader();
    List<EraSummary> eras = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader(); // EraSummary [start, end, params]
      r.readArrayHeader(); // start Bound [time, slot, epoch]
      long startTime = r.readUInt();
      long startSlot = r.readUInt();
      r.readUInt(); // startEpoch — unused by slotToWallclock
      Long endTime = null;
      long endSlot = -1;
      if (r.peekMajorType() == 7) {
        r.readNull(); // EraUnbounded
      } else {
        r.readArrayHeader(); // end Bound
        endTime = r.readUInt();
        endSlot = r.readUInt();
        r.readUInt(); // endEpoch
      }
      r.readArrayHeader(); // EraParams [epochSize, slotLength, safeZone, genesisWindow]
      r.readUInt(); // epochSize — unused by slotToWallclock
      long slotLengthMs = r.readUInt();
      r.skipValue(); // safeZone
      r.readUInt(); // genesisWindow
      eras.add(new EraSummary(startTime, startSlot, endTime, endSlot, slotLengthMs / 1000));
    }
    return eras;
  }

  /**
   * {@code Qry.slotToWallclock}: try each era in list order; accept the first whose relative-slot
   * guard holds and, if the era is bounded, whose computed time does not exceed the era's end —
   * exactly {@code evalExprInEra}/{@code runQuery} in {@code
   * Ouroboros.Consensus.HardFork.History.Qry}.
   */
  private static long tipTimeSeconds(long tipSlot, List<EraSummary> eras) {
    for (EraSummary era : eras) {
      if (tipSlot < era.startSlot()) {
        continue;
      }
      long relSlot = tipSlot - era.startSlot();
      long absTime = era.startTimeSec() + relSlot * era.slotLengthSec();
      if (era.endTimeSec() == null || absTime <= era.endTimeSec()) {
        return absTime;
      }
    }
    throw new IllegalStateException("slot " + tipSlot + " past the served era horizon");
  }

  /**
   * {@code cardano-cli}'s {@code percentage}: {@code min(tipTime + tolerance, nowTime) / nowTime}.
   */
  private static double percentage(long tipTimeSec, long nowTimeSec) {
    long tolerance = 600;
    long sa = tipTimeSec + 1;
    long sb = nowTimeSec + 1;
    long ua = Math.min(sa + tolerance, sb);
    return ua / (double) sb * 100.0;
  }

  /** The full client-side computation, driven by bean's actually-served bytes. */
  private static double syncProgress(long magic, long tipSlot, Instant now) {
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(magic);
    long systemStartSec = decodeSystemStartSeconds(d.answer(GET_SYSTEM_START));
    List<EraSummary> eras = decodeEraSummaries(d.answer(GET_INTERPRETER));
    long tipTimeSec = tipTimeSeconds(tipSlot, eras);
    long nowSec = now.getEpochSecond() - systemStartSec;
    return percentage(tipTimeSec, nowSec);
  }

  @Test
  void mainnetAtTipReadsOneHundredPercent() {
    // The real ZW3RK mainnet cncli leadership golden (also pinned by
    // Regression_mainnet_byron_slot_offset): slot 192,908,848 begins at 2026-07-19T15:32:19Z. A
    // node
    // genuinely at that tip, queried at that exact instant, must read 100.00 — not ~67-69% (the
    // pre-160876a6a Byron-unaware interpreter shape) and not ~99.97% (the pre-fix
    // midnight-truncated
    // GetSystemStart this regression targets).
    double pct = syncProgress(MAINNET_MAGIC, 192_908_848L, Instant.parse("2026-07-19T15:32:19Z"));
    assertEquals(100.00, pct, 1e-9, "mainnet syncProgress at tip");
  }

  @Test
  void mainnetMidHistoryReadsTheCorrectFraction() {
    // A Shelley-era slot 100,000,000 past the boundary, queried well before "now" (no clamp
    // interference — the gap vastly exceeds cardano-cli's 600s tolerance): the fraction must match
    // the Byron-aware elapsed-time ratio, hand-cross-checked against SlotTime (the same source
    // interpreter() derives its era boundaries from).
    long tipSlot = 4_492_800L + 100_000_000L;
    long tipTimeMs = SlotTime.forNetwork("mainnet").posixMillis(tipSlot);
    Instant tip = Instant.ofEpochMilli(tipTimeMs);
    Instant now = tip.plusSeconds(50_000_000L); // ~1.58 years later — still mid-sync
    double pct = syncProgress(MAINNET_MAGIC, tipSlot, now);

    long systemStartSec = 1_506_203_091L; // SlotTime.forNetwork("mainnet") genesis, in seconds
    long tipElapsed = tip.getEpochSecond() - systemStartSec;
    long nowElapsed = now.getEpochSecond() - systemStartSec;
    double expected =
        percentage(tipElapsed, nowElapsed); // reuse cardano-cli's tolerance-aware calc
    assertEquals(expected, pct, 1e-9, "mainnet mid-history syncProgress fraction");
    // Sanity: genuinely mid-sync, not accidentally at/over 100%.
    assertTrue(pct < 99.0, "expected a real mid-sync fraction");
  }

  @Test
  void preprodAtTipReadsOneHundredPercent() {
    // PreProd golden slot from Regression_preprod_byron_slot_offset, cross-checked against
    // SlotTime.
    long tipSlot = 127_108_466L;
    long tipTimeMs = SlotTime.forNetwork("preprod").posixMillis(tipSlot);
    Instant tip = Instant.ofEpochMilli(tipTimeMs);
    double pct = syncProgress(PREPROD_MAGIC, tipSlot, tip);
    assertEquals(100.00, pct, 1e-9, "preprod syncProgress at tip");
  }

  @Test
  void previewAtTipIsUnaffectedByTheByronFix() {
    // Preview has no Byron prefix (shelleyFirstSlot=0); its GetSystemStart/GetInterpreter were
    // already correct before this fix (systemStartIsPreviewGenesisDate pins the unchanged bytes) —
    // this just confirms syncProgress itself still reads 100.00 at tip through the same client-side
    // formula.
    long tipSlot = 50_000_000L;
    long tipTimeMs = SlotTime.forNetwork("preview").posixMillis(tipSlot);
    Instant tip = Instant.ofEpochMilli(tipTimeMs);
    double pct = syncProgress(PREVIEW_MAGIC, tipSlot, tip);
    assertEquals(100.00, pct, 1e-9, "preview syncProgress at tip");
  }
}
