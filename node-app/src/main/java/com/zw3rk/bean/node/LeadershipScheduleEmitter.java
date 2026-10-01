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
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.forge.PoolKeys;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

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

  private static final System.Logger LOG =
      System.getLogger(LeadershipScheduleEmitter.class.getName());

  private static final HexFormat HEX = HexFormat.of();
  private static final DateTimeFormatter ICAL_UTC =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

  private LeadershipScheduleEmitter() {}

  /** A pool's computed leader slots for the target epoch (name + id hex + the slots). */
  public record PoolLeaders(String pool, String poolId, List<Long> slots) {}

  /**
   * The outcome of an {@link #emit} call: a schedule was written ({@link #EMITTED}), or the call
   * was refused because the target epoch's η is not yet frozen ({@link #WITHHELD_UNSTABLE}) — see
   * {@link #emit} / {@link #epochNonceStable}. (#111)
   */
  public enum Result {
    /** The schedule was computed and written. */
    EMITTED,
    /** Refused: the target epoch's η has not yet frozen, so no schedule was computed or written. */
    WITHHELD_UNSTABLE,
    /**
     * Refused: the target epoch's stake distribution (σ) is not yet available from the live fold,
     * so every pool's σ would spuriously coalesce to 0. Nothing was computed or written (FORGE-10).
     */
    WITHHELD_SIGMA_UNAVAILABLE
  }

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
   * Whether {@code targetEpoch}'s η nonce is already FINAL at {@code liveSlot} — i.e. the chain has
   * reached that epoch's randomness-stabilisation point, after which no further block can change
   * its η. Until then a schedule for the epoch would be computed from a still-evolving candidate
   * nonce and <b>must not be generated</b> (it would change with the next block). Mirrors the
   * candidate-freeze rule in {@link com.zw3rk.bean.ledger.conway.PraosNonces} — the candidate
   * stops evolving once {@code slot + stabilityWindow >= firstSlotOfTargetEpoch}. Pure, so the
   * timing is unit-testable without crypto or a live chain. For the <em>current</em> epoch this is
   * trivially true (the live slot is already within it); it only gates a premature <em>future</em>
   * epoch. (#110/#111)
   *
   * @param liveSlot the chain's current slot (e.g. the network tip)
   * @param firstSlotOfTargetEpoch the first slot of the target epoch ({@code
   *     EpochSchedule.firstSlotOf})
   * @param stabilityWindow the randomness-stabilisation window in slots ({@code 4k/f}, i.e. 80·k)
   */
  public static boolean epochNonceStable(
      long liveSlot, long firstSlotOfTargetEpoch, long stabilityWindow) {
    return liveSlot + stabilityWindow >= firstSlotOfTargetEpoch;
  }

  /**
   * The earliest slot at which {@link #epochNonceStable} turns true — when the target epoch's η is
   * frozen and its schedule may first be generated ({@code firstSlotOfTargetEpoch -
   * stabilityWindow}). (#110/#111)
   */
  public static long epochNonceStableFrom(long firstSlotOfTargetEpoch, long stabilityWindow) {
    return firstSlotOfTargetEpoch - stabilityWindow;
  }

  /**
   * The unstarted thread the node's periodic ical-emitter loop must run on: a dedicated
   * <b>platform</b> daemon thread, never a virtual one. {@link #emit}'s full-epoch VRF sweep
   * (epochLength × pools leader checks — 432,000 × 20 ≈ 8.6M native VRF evaluations, ~690 s
   * measured on preprod) is CPU-bound with no yield point, so on a virtual thread it pins its
   * carrier for the entire sweep — the same rule {@link
   * com.zw3rk.bean.node.forge.LeadershipScheduleProvider} documents for its own sweep ("never
   * a virtual one — a multi-second CPU sweep would pin a carrier"). Daemon, so an in-flight sweep
   * never blocks node shutdown. The caller starts it.
   */
  public static Thread emitterLoopThread(Runnable loop) {
    // WS78: node-wide: an unhandled failure in the emitter halts the node (NodeFatal).
    return Thread.ofPlatform()
        .name("leadership-ical")
        .daemon()
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .unstarted(loop);
  }

  /**
   * Compute the leadership schedule for {@code targetEpoch} (η = {@code epochNonce}, σ from {@code
   * sigmaSource}) over each pool in {@code keyDirs} and write it to {@code icalOut}. The slot
   * wall-clock uses {@code systemStart} + 1 s/slot.
   *
   * <p><b>Refuses to generate an unfrozen schedule.</b> If {@code targetEpoch}'s η is not yet final
   * at {@code liveSlot} (the candidate nonce is still evolving — {@link #epochNonceStable} is
   * false), this computes <em>nothing</em> and writes <em>no file</em>, returning {@link
   * Result#WITHHELD_UNSTABLE}: a schedule built from a moving η would reshuffle with the next
   * block, so it must not be produced. The current epoch always passes; only a premature future
   * epoch is refused. Returns {@link Result#EMITTED} once written. (#110/#111)
   */
  public static Result emit(
      Path icalOut,
      long targetEpoch,
      byte[] epochNonce,
      List<Path> keyDirs,
      PoolDistributionSource sigmaSource,
      EpochSchedule epochs,
      Instant systemStart,
      Ratio activeSlotCoeff,
      long liveSlot,
      long stabilityWindow)
      throws Exception {
    long from = epochs.firstSlotOf(targetEpoch);
    long to = epochs.firstSlotOf(targetEpoch + 1);

    // Refuse to GENERATE a schedule whose η is not yet frozen: epoch `targetEpoch`'s nonce stops
    // evolving only once the chain passes its randomness-stabilisation point (from - 4k/f). Before
    // that, computing leader slots from the still-moving candidate would publish numbers the next
    // block invalidates — so we compute and write nothing at all. (#111)
    if (!epochNonceStable(liveSlot, from, stabilityWindow)) {
      return Result.WITHHELD_UNSTABLE;
    }

    // FORGE-10: refuse to bake a transient σ=0. The PoolDistributionSource contract is explicit —
    // Optional.empty() means "I cannot derive leadership for this epoch yet", NEVER "no pools". The
    // old code coalesced that to Ratio.ZERO (sigmaFor's orElse), so an unavailable distribution
    // printed a false "σ=0 → 0 leader slots" for every pool and wrote an empty schedule — and the
    // 📅
    // log is the team's designated schedule source of truth. So when there ARE pools to schedule
    // but
    // the distribution is unavailable, DEFER exactly like the producer's provider
    // (LeadershipScheduleProvider.attemptBuild → SIGMA_NOT_READY): compute nothing, write nothing.
    // A
    // pool ABSENT from an AVAILABLE distribution is a genuine σ=0 (no active stake) and is still
    // reported below. Pool dirs are resolved first so the zero-pool case still emits an empty
    // calendar (matching the provider's zero-pool INSTALLED and the existing emit contract).
    List<Path> poolDirs = keyDirs.stream().filter(Files::isDirectory).toList();
    Optional<PoolDistribution> distribution = sigmaSource.poolDistributionForEpoch(targetEpoch);
    if (!poolDirs.isEmpty() && distribution.isEmpty()) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "📅 epoch %d: leadership schedule withheld — σ not yet available"
                  + " (stake distribution unavailable for this epoch)",
              targetEpoch));
      return Result.WITHHELD_SIGMA_UNAVAILABLE;
    }
    PoolDistribution pd = distribution.orElse(null); // non-null whenever poolDirs is non-empty

    List<PoolLeaders> leaders = new ArrayList<>();
    int totalSlots = 0;
    for (Path dir : poolDirs) {
      String pool = dir.getFileName().toString();
      PoolKeys keys = PoolKeys.loadFrom(dir);
      String poolId = HEX.formatHex(Blake2b.hash224(keys.coldVerificationKey()));
      Ratio sigma = sigmaFor(pd, poolId);
      if (sigma.numerator().signum() == 0) {
        // Genuine σ=0: the pool is absent from an AVAILABLE distribution (no active stake), so it
        // leads no slots. Distinct from the unavailable-distribution case, which deferred above.
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "📅 epoch %d: %s (%s…) σ=0 → 0 leader slots",
                targetEpoch, pool, poolId.substring(0, 12)));
        continue;
      }
      List<Long> slots = new ArrayList<>();
      for (long slot = from; slot < to; slot++) {
        // The exact leadership predicate the producer decides with (BlockForge.leadsSlot =
        // isLeader(evaluateVrf(...))) — shared with the producer's precomputed LeadershipSchedule
        // (#75), so this .ics and the live forge never disagree on a leader slot.
        if (BlockForge.leadsSlot(slot, epochNonce, keys.vrfSecretKey(), sigma, activeSlotCoeff)) {
          slots.add(slot);
        }
      }
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "📅 epoch %d: %s (%s…) → %d leader slot(s): %s",
              targetEpoch, pool, poolId.substring(0, 12), slots.size(), slots));
      leaders.add(new PoolLeaders(pool, poolId, slots));
      totalSlots += slots.size();
    }

    Files.writeString(icalOut, buildIcal(targetEpoch, leaders, systemStart));
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "📅 wrote leadership iCalendar for epoch %d (%d leader slot(s)): %s",
            targetEpoch, totalSlots, icalOut.toAbsolutePath()));
    return Result.EMITTED;
  }

  /**
   * This pool's relative stake σ within an <em>available</em> distribution — identical to the
   * producer's sigmaForEpoch. {@link Ratio#ZERO} iff the pool is absent from the distribution (a
   * genuine σ=0: no active stake). Callers MUST gate on distribution availability first (FORGE-10);
   * an unavailable distribution is a DEFER, never a coalesced σ=0.
   */
  private static Ratio sigmaFor(PoolDistribution pd, String poolIdHex) {
    return pd.pools().stream()
        .filter(p -> HEX.formatHex(p.poolId()).equals(poolIdHex))
        .findFirst()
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
