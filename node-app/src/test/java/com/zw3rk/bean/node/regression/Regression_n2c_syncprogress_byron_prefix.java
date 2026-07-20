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
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: {@code cardano-cli query tip}'s client-computed {@code syncProgress} must read
 * ~100.00 for a mainnet/preprod node genuinely at tip — not the ~67.72% the live ZW3RK mainnet
 * producer reported at tip on 2026-07-20.
 *
 * <p><b>Root cause — {@code Bound.time} is PICOSECONDS, not seconds.</b> {@code syncProgress} is
 * <b>entirely client-side</b> (bean serves no such field — {@code grep syncProgress} over the Java
 * sources is empty): {@code query tip} fires {@code GetSystemStart} + {@code GetInterpreter} (era
 * history) + {@code GetChainPoint}, then computes (verified against the local checkouts, {@code
 * Cardano.CLI.EraBased.Query.Run.percentage} + {@code Cardano.Api.Query.getProgress} + {@code
 * Ouroboros.Consensus.HardFork.History.Qry.slotToWallclock}):
 *
 * <pre>{@code
 * tipTime  = eraStart.time + (tipSlot - eraStart.slot) * eraSlotLength   -- first era whose guards hold
 * nowTime  = now - systemStart
 * percentage = min(tipTime + tolerance(600s), nowTime) / nowTime * 100
 * }</pre>
 *
 * <p>A {@code Bound}'s {@code time} is a {@code RelativeTime}, whose CBOR instance is {@code toCBOR
 * . nominalDiffTimeToSeconds} — a {@code Pico} ({@code Data.Fixed E12}) whose {@code ToCBOR (Fixed
 * a)} emits the <b>raw mantissa integer, i.e. picoseconds</b> (cardano-slotting {@code
 * Time.hs}:79-87 + cardano-binary {@code ToCBOR.hs}:499). bean wrote {@code Bound.time} as a plain
 * integer of <em>seconds</em>, so cardano-cli's {@code fromCBOR :: Pico} divides it by {@code 1e12}
 * — mainnet's Byron→Shelley boundary {@code 89,856,000 s} reads as {@code 0.00009 s}, collapsing
 * the whole 208-epoch Byron era to zero wall-clock. The tip's wall-clock then omits Byron's {@code
 * 89,856,000 s} and equals only the Shelley-relative slots {@code 188,464,691 s}, giving {@code
 * 188.46M / 278.32M ≈ 67.72%}. (Contrast {@code EraParams.slotLength}, a {@code SlotLength} encoded
 * as a plain integer of <em>milliseconds</em> — bean got that one right.)
 *
 * <p><b>Why the prior regression missed it:</b> its {@code decodeEraSummaries} read {@code
 * Bound.time} with {@code readUInt} as <em>seconds</em> — the same wrong unit bean encoded it with
 * — so the {@code 1e12} error cancelled on both sides and it read a false {@code 100.00}. The prior
 * "fix" ({@code a5a93574c}, ms→s) is cosmetic to this symptom: {@code 89,856,000} and {@code
 * 89,856,000,000} <em>both</em> read as {@code ~0} after the {@code 1e12} divide. This regression
 * therefore decodes {@code Bound.time} the way cardano-cli actually does — as PICOSECONDS (a bare
 * uint, or a tag-2 bignum once it exceeds {@code 2^64}: mainnet's {@code 8.9856e19 ps}) — so it
 * fails on the seconds encoding (reproduces ~67.72%) and passes only on the picosecond fix.
 */
final class Regression_n2c_syncprogress_byron_prefix {

  private static final long MAINNET_MAGIC = 764_824_073L;
  private static final long PREPROD_MAGIC = 1L;
  private static final long PREVIEW_MAGIC = 2L;

  /**
   * Picoseconds per second — the {@code Pico}/{@code Fixed E12} resolution {@code Bound.time} uses.
   */
  private static final BigInteger PICOS_PER_SEC = BigInteger.valueOf(1_000_000_000_000L);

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

  /**
   * Decode a {@code Bound.time} exactly as cardano-cli does: {@code RelativeTime}'s CBOR is an
   * integer of PICOSECONDS (a {@code Pico}/{@code Fixed E12} mantissa) — a bare uint for small
   * values, a tag-2 bignum once it exceeds {@code 2^64} (mainnet's Shelley boundary, {@code
   * 89,856,000 s = 8.9856e19 ps}). Returns whole seconds (bean's boundaries are integer seconds, so
   * the picosecond value is always an exact multiple of {@code 1e12}).
   */
  private static long decodeBoundTimeSeconds(CborReader r) {
    BigInteger picos;
    if (r.peekMajorType() == 6) { // tag → positive bignum
      long tag = r.readTag();
      if (tag != 2) {
        throw new IllegalStateException("Bound.time: expected positive-bignum tag 2, got " + tag);
      }
      byte[] be = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      picos = new BigInteger(1, be); // unsigned big-endian magnitude
    } else {
      picos = BigInteger.valueOf(r.readUInt());
    }
    return picos.divide(PICOS_PER_SEC).longValueExact();
  }

  /** Decode the {@code Summary} (list of {@code EraSummary}) GetInterpreter returns. */
  private static List<EraSummary> decodeEraSummaries(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long n = r.readArrayHeader();
    List<EraSummary> eras = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader(); // EraSummary [start, end, params]
      r.readArrayHeader(); // start Bound [time, slot, epoch]
      long startTime = decodeBoundTimeSeconds(r); // PICOSECONDS on the wire — cardano-cli's decode
      long startSlot = r.readUInt();
      r.readUInt(); // startEpoch — unused by slotToWallclock
      Long endTime = null;
      long endSlot = -1;
      if (r.peekMajorType() == 7) {
        r.readNull(); // EraUnbounded
      } else {
        r.readArrayHeader(); // end Bound
        endTime = decodeBoundTimeSeconds(r);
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
  void mainnetShelleyBoundaryTimeIsEncodedInPicoseconds() {
    // The sharpest lock: bean's served mainnet Byron→Shelley boundary Bound.time must equal
    // 89,856,000 s × 1e12 = 89,856,000,000,000,000,000 ps (a tag-2 bignum, > 2^64) — NOT the plain
    // integer 89,856,000 (seconds) the pre-fix writeEraSummary emitted. This is exactly the wire
    // value cardano-slotting's `toCBOR . nominalDiffTimeToSeconds` produces for RelativeTime.
    List<EraSummary> eras =
        decodeEraSummaries(new LocalStateQueryDispatcher(MAINNET_MAGIC).answer(GET_INTERPRETER));
    assertEquals(2, eras.size(), "mainnet era history is Byron + Shelley");
    long boundarySec = 4_492_800L * 20L; // 89,856,000
    assertEquals(boundarySec, eras.get(0).endTimeSec(), "Byron end Bound.time (seconds)");
    assertEquals(boundarySec, eras.get(1).startTimeSec(), "Shelley start Bound.time (seconds)");
  }

  @Test
  void mainnetAtTipReadsOneHundredPercent() {
    // The real ZW3RK mainnet cncli leadership golden (also pinned by
    // Regression_mainnet_byron_slot_offset): slot 192,908,848 begins at 2026-07-19T15:32:19Z. A
    // node genuinely at that tip, queried at that instant, must read 100.00 — not the ~67.72% the
    // seconds-encoded Bound.time yields once cardano-cli reads it as picoseconds (Byron collapses).
    double pct = syncProgress(MAINNET_MAGIC, 192_908_848L, Instant.parse("2026-07-19T15:32:19Z"));
    assertEquals(100.00, pct, 1e-9, "mainnet syncProgress at tip");
  }

  @Test
  void mainnetMidHistoryReadsTheCorrectFraction() {
    // A Shelley-era slot 100,000,000 past the boundary, queried well before "now" (no clamp
    // interference — the gap vastly exceeds cardano-cli's 600s tolerance): the fraction must match
    // the Byron-aware elapsed-time ratio, hand-cross-checked against SlotTime (the same source
    // interpreter() derives its era boundaries from). Byron's 89,856,000 s must be counted in
    // tipTime — the whole point of the picosecond fix.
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
    // SlotTime. PreProd's Byron prefix is only 4 epochs (1,728,000 s) so the pre-fix error was
    // smaller (~98.7%), but still non-100 — the picosecond fix restores it.
    long tipSlot = 127_108_466L;
    long tipTimeMs = SlotTime.forNetwork("preprod").posixMillis(tipSlot);
    Instant tip = Instant.ofEpochMilli(tipTimeMs);
    double pct = syncProgress(PREPROD_MAGIC, tipSlot, tip);
    assertEquals(100.00, pct, 1e-9, "preprod syncProgress at tip");
  }

  @Test
  void previewAtTipIsUnaffectedByTheByronFix() {
    // Preview has no Byron prefix (shelleyFirstSlot=0); its single era starts at Bound.time 0
    // (0 ps == 0 s either way), so its GetInterpreter bytes are unchanged and syncProgress reads
    // 100.00 at tip before and after the fix.
    long tipSlot = 50_000_000L;
    long tipTimeMs = SlotTime.forNetwork("preview").posixMillis(tipSlot);
    Instant tip = Instant.ofEpochMilli(tipTimeMs);
    double pct = syncProgress(PREVIEW_MAGIC, tipSlot, tip);
    assertEquals(100.00, pct, 1e-9, "preview syncProgress at tip");
  }
}
