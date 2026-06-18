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

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.PoolKeys;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Computes <b>our pools' leadership schedule</b> for an epoch from the <em>live</em> node state —
 * the same η + σ the producer forges with — and writes it as an iCalendar ({@code .ics}) plus a log
 * line. This is the node-side replacement for the offline {@code LeadershipScheduleIT}: that one
 * needs a Mithril snapshot at the prior epoch (which does not exist until the epoch settles),
 * whereas the running node already holds the determined η and σ for the next epoch (once past the
 * randomness-stabilisation window), so it can emit the upcoming schedule directly.
 *
 * <p>For each slot of the target epoch and each pool, {@link BlockForge#evaluateVrf} the slot VRF
 * against η then {@link BlockForge#isLeader} against the pool's relative stake σ — identical to the
 * producer's per-slot leadership test, so the schedule is authoritative.
 */
public final class LeadershipScheduleEmitter {

  private static final HexFormat HEX = HexFormat.of();
  private static final DateTimeFormatter ICAL_UTC =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

  private LeadershipScheduleEmitter() {}

  /** A pool's computed leader slots for the target epoch (name + id hex + the slots). */
  public record PoolLeaders(String pool, String poolId, List<Long> slots) {}

  /**
   * Build the iCalendar text for {@code epoch} from the already-computed {@code leaders} (one
   * VEVENT per leader slot, a 2-minute block at the slot's wall-clock = {@code systemStart} +
   * slot·1s). Pure (no crypto / no I/O) so the format is unit-testable; {@link #emit} computes the
   * slots and calls this.
   */
  public static String buildIcal(long epoch, List<PoolLeaders> leaders, Instant systemStart) {
    StringBuilder ics = new StringBuilder();
    ics.append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n")
        .append("PRODID:-//cardano-bean//leadership-schedule//EN\r\nCALSCALE:GREGORIAN\r\n")
        .append("X-WR-CALNAME:cardano-bean leader slots (epoch ")
        .append(epoch)
        .append(")\r\n");
    for (PoolLeaders pl : leaders) {
      for (long slot : pl.slots()) {
        appendEvent(ics, pl.pool(), pl.poolId(), epoch, slot, systemStart);
      }
    }
    ics.append("END:VCALENDAR\r\n");
    return ics.toString();
  }

  /**
   * Compute the leadership schedule for {@code targetEpoch} (η = {@code epochNonce}, σ from {@code
   * sigmaSource}) over each pool in {@code keyDirs}, write it to {@code icalOut}, and return the
   * leader slots per pool (also logged). The slot wall-clock uses {@code systemStart} + 1 s/slot.
   */
  public static void emit(
      Path icalOut,
      long targetEpoch,
      byte[] epochNonce,
      List<Path> keyDirs,
      PoolDistributionSource sigmaSource,
      EpochSchedule epochs,
      Instant systemStart,
      Ratio activeSlotCoeff)
      throws Exception {
    long from = epochs.firstSlotOf(targetEpoch);
    long to = epochs.firstSlotOf(targetEpoch + 1);

    List<PoolLeaders> leaders = new ArrayList<>();
    int totalSlots = 0;
    for (Path dir : keyDirs) {
      if (!Files.isDirectory(dir)) {
        continue;
      }
      String pool = dir.getFileName().toString();
      PoolKeys keys = PoolKeys.loadFrom(dir);
      String poolId = HEX.formatHex(Blake2b.hash224(keys.coldVerificationKey()));
      Ratio sigma = sigmaFor(sigmaSource, targetEpoch, poolId);
      if (sigma.numerator().signum() == 0) {
        System.out.printf(
            "📅 epoch %d: %s (%s…) σ=0 → 0 leader slots%n",
            targetEpoch, pool, poolId.substring(0, 12));
        continue;
      }
      List<Long> slots = new ArrayList<>();
      for (long slot = from; slot < to; slot++) {
        BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, epochNonce, keys.vrfSecretKey());
        if (BlockForge.isLeader(cert, sigma, activeSlotCoeff)) {
          slots.add(slot);
        }
      }
      System.out.printf(
          "📅 epoch %d: %s (%s…) → %d leader slot(s): %s%n",
          targetEpoch, pool, poolId.substring(0, 12), slots.size(), slots);
      leaders.add(new PoolLeaders(pool, poolId, slots));
      totalSlots += slots.size();
    }

    Files.writeString(icalOut, buildIcal(targetEpoch, leaders, systemStart));
    System.out.printf(
        "📅 wrote leadership iCalendar for epoch %d (%d leader slot(s)): %s%n",
        targetEpoch, totalSlots, icalOut.toAbsolutePath());
  }

  /**
   * Emit the schedule for the <b>current</b> epoch's remaining slots ({@code currentEpoch}, only
   * slots ≥ {@code fromSlot} — the ones still to come) <em>and</em> the next epoch ({@code
   * currentEpoch + 1}) into one iCalendar, so the file always shows the soonest upcoming blocks
   * (the current epoch can still hold many leader slots ahead of the live tip; emitting only the
   * next epoch hid them). Each VEVENT carries its own epoch.
   */
  public static void emitUpcoming(
      Path icalOut,
      long currentEpoch,
      byte[] currentNonce,
      byte[] nextNonce,
      long fromSlot,
      List<Path> keyDirs,
      PoolDistributionSource sigmaSource,
      EpochSchedule epochs,
      Instant systemStart,
      Ratio activeSlotCoeff)
      throws Exception {
    List<PoolLeaders> all = new ArrayList<>();
    all.addAll(
        computeLeaders(
            currentEpoch, currentNonce, fromSlot, keyDirs, sigmaSource, epochs, activeSlotCoeff));
    all.addAll(
        computeLeaders(
            currentEpoch + 1, nextNonce, fromSlot, keyDirs, sigmaSource, epochs, activeSlotCoeff));
    int total = all.stream().mapToInt(p -> p.slots().size()).sum();
    String calName =
        "cardano-bean leader slots (epochs " + currentEpoch + "–" + (currentEpoch + 1) + ")";
    Files.writeString(icalOut, buildIcal(calName, all, epochs.shelleyEpochLength(), systemStart));
    System.out.printf(
        "📅 wrote leadership iCalendar for epochs %d–%d (%d upcoming leader slot(s)): %s%n",
        currentEpoch, currentEpoch + 1, total, icalOut.toAbsolutePath());
  }

  /**
   * Compute one epoch's leader slots (≥ {@code fromSlot}) for each pool in {@code keyDirs} — the
   * inner VRF leadership loop, shared by {@link #emit} and {@link #emitUpcoming}. σ = 0 ⇒ no slots.
   */
  public static List<PoolLeaders> computeLeaders(
      long targetEpoch,
      byte[] epochNonce,
      long fromSlot,
      List<Path> keyDirs,
      PoolDistributionSource sigmaSource,
      EpochSchedule epochs,
      Ratio activeSlotCoeff)
      throws Exception {
    long from = Math.max(fromSlot, epochs.firstSlotOf(targetEpoch));
    long to = epochs.firstSlotOf(targetEpoch + 1);
    List<PoolLeaders> leaders = new ArrayList<>();
    for (Path dir : keyDirs) {
      if (!Files.isDirectory(dir)) {
        continue;
      }
      String pool = dir.getFileName().toString();
      PoolKeys keys = PoolKeys.loadFrom(dir);
      String poolId = HEX.formatHex(Blake2b.hash224(keys.coldVerificationKey()));
      Ratio sigma = sigmaFor(sigmaSource, targetEpoch, poolId);
      if (sigma.numerator().signum() == 0) {
        continue;
      }
      List<Long> slots = new ArrayList<>();
      for (long slot = from; slot < to; slot++) {
        BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, epochNonce, keys.vrfSecretKey());
        if (BlockForge.isLeader(cert, sigma, activeSlotCoeff)) {
          slots.add(slot);
        }
      }
      System.out.printf(
          "📅 epoch %d: %s (%s…) → %d upcoming leader slot(s): %s%n",
          targetEpoch, pool, poolId.substring(0, 12), slots.size(), slots);
      leaders.add(new PoolLeaders(pool, poolId, slots));
    }
    return leaders;
  }

  /**
   * As {@link #buildIcal(long, List, Instant)} but spanning epochs: each slot's epoch is derived.
   */
  public static String buildIcal(
      String calName, List<PoolLeaders> leaders, long epochLength, Instant systemStart) {
    StringBuilder ics = new StringBuilder();
    ics.append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n")
        .append("PRODID:-//cardano-bean//leadership-schedule//EN\r\nCALSCALE:GREGORIAN\r\n")
        .append("X-WR-CALNAME:")
        .append(calName)
        .append("\r\n");
    for (PoolLeaders pl : leaders) {
      for (long slot : pl.slots()) {
        appendEvent(ics, pl.pool(), pl.poolId(), slot / epochLength, slot, systemStart);
      }
    }
    ics.append("END:VCALENDAR\r\n");
    return ics.toString();
  }

  /** This pool's relative stake σ for {@code epoch} — identical to the producer's sigmaForEpoch. */
  private static Ratio sigmaFor(PoolDistributionSource source, long epoch, String poolIdHex) {
    return source
        .poolDistributionForEpoch(epoch)
        .flatMap(
            pd ->
                pd.pools().stream()
                    .filter(p -> HEX.formatHex(p.poolId()).equals(poolIdHex))
                    .findFirst())
        .map(p -> Ratio.of(p.stakeNumerator(), p.stakeDenominator()))
        .orElse(Ratio.ZERO);
  }

  /** One VEVENT for a leader slot — a 2-minute calendar block at the slot's wall-clock time. */
  private static void appendEvent(
      StringBuilder ics, String pool, String poolId, long epoch, long slot, Instant systemStart) {
    Instant start = systemStart.plusSeconds(slot);
    ics.append("BEGIN:VEVENT\r\nUID:bean-")
        .append(pool)
        .append('-')
        .append(slot)
        .append("@cardano-bean\r\nDTSTAMP:")
        .append(ICAL_UTC.format(Instant.now()))
        .append("\r\nDTSTART:")
        .append(ICAL_UTC.format(start))
        .append("\r\nDTEND:")
        .append(ICAL_UTC.format(start.plusSeconds(120)))
        .append("\r\nSUMMARY:")
        .append(pool)
        .append(" block (slot ")
        .append(slot)
        .append(")\r\nDESCRIPTION:cardano-bean pool ")
        .append(pool)
        .append(" (")
        .append(poolId)
        .append(") is a Praos slot leader at slot ")
        .append(slot)
        .append(", epoch ")
        .append(epoch)
        .append(".\r\nEND:VEVENT\r\n");
  }
}
