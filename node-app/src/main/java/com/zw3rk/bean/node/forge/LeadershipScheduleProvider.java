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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.LeadershipScheduleEmitter;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.LongFunction;

/**
 * Holds the consolidated producer's <b>precomputed per-epoch {@link LeadershipSchedule}</b> and
 * builds it off the forge path, so the per-slot forge loop can consult it (an O(1) lookup) instead
 * of re-running every pool's VRF leader check on every slot (#75/#104).
 *
 * <p><b>The contract with the forge loop.</b> {@link #leadersAt(long)} returns the pool indices
 * leading a slot <em>if</em> a schedule for its epoch is ready, else {@link Optional#empty()} — the
 * signal to <b>fall back to the live per-slot check</b> (produce every pool, as before). Falling
 * back is always correct (it is the pre-#75 behaviour), so a missing/not-yet-built schedule can
 * never cost a forge — it only forgoes the optimization for those slots.
 *
 * <p><b>Boundary handling (safety req. 2).</b> A schedule is per-epoch. At an epoch boundary the
 * new epoch has no schedule yet, so the loop falls back to the live check while a build is kicked
 * in the background. A build is attempted only once the epoch's η is <em>frozen</em> (past its
 * randomness-stabilisation point — {@link LeadershipScheduleEmitter#epochNonceStable}) and
 * available from the follow, and every pool's σ has settled (a still-aggregating σ returns {@code
 * null}, and we never bake a transient {@code σ=0} miss into a whole-epoch skip). Once built and
 * published, the loop uses it for the rest of the epoch.
 *
 * <p><b>Why the schedule matches the live verdict (safety req. 1).</b> {@link
 * LeadershipSchedule#compute} decides leadership with {@link
 * com.zw3rk.bean.consensus.BlockForge#leadsSlot} — the exact composition {@code
 * isLeader(evaluateVrf(...))} the live forge uses — over the <em>same</em> η (read here from the
 * same follow source the producer forges with) and the <em>same</em> σ. η and σ are frozen for the
 * epoch, so the schedule's verdict is bit-identical to the live one; the producer still recomputes
 * the VRF cert when it actually forges the elected pool (safety req. 3).
 *
 * <p>The heavy full-epoch VRF sweep runs on a dedicated daemon <b>platform</b> thread (never a
 * virtual one — a multi-second CPU sweep would pin a carrier), one at a time per epoch.
 */
public final class LeadershipScheduleProvider {

  private static final System.Logger LOG =
      System.getLogger(LeadershipScheduleProvider.class.getName());

  private final EpochSchedule epochs;
  private final Ratio activeSlotCoeff;
  private final long stabilityWindow;
  // η for an epoch (the follow's live, network-matching nonce); null when the follow has not yet
  // reached/frozen that epoch — the same source the producer forges with, so η matches.
  private final LongFunction<byte[]> epochNonce;
  // Per pool, index-aligned with the producer's pool list: the VRF secret key and the σ lookup. The
  // σ function MUST return null (not Ratio.ZERO) for a not-yet-settled epoch, so a transient miss
  // defers the build instead of baking a whole-epoch "leads nothing".
  private final List<byte[]> vrfSecretKeys;
  private final List<LongFunction<Ratio>> sigmaForEpoch;
  private final List<LongFunction<Boolean>> memberForEpoch;

  // Published schedules keyed by epoch (current + at most a neighbour); pruned on install. A
  // volatile-per-entry ConcurrentHashMap: the forge thread reads, the build thread publishes.
  private final Map<Long, LeadershipSchedule> schedules = new ConcurrentHashMap<>();
  // Epochs with an in-flight build — dedupes concurrent/sequential build spawns.
  private final Set<Long> building = ConcurrentHashMap.newKeySet();
  // WP2 off-forge-path build telemetry: one record per completed build attempt (installed or
  // deferred), fed to this sink by the daemon build thread. Null ⇒ no telemetry (the default and
  // every test constructor). Confined to the build thread; never touched on the forge path.
  private final Consumer<ScheduleBuild> buildTelemetry;

  public LeadershipScheduleProvider(
      EpochSchedule epochs,
      Ratio activeSlotCoeff,
      long stabilityWindow,
      LongFunction<byte[]> epochNonce,
      List<byte[]> vrfSecretKeys,
      List<LongFunction<Ratio>> sigmaForEpoch) {
    this(epochs, activeSlotCoeff, stabilityWindow, epochNonce, vrfSecretKeys, sigmaForEpoch, null);
  }

  /** As above, with a WP2 schedule-build telemetry sink (null ⇒ no telemetry). */
  public LeadershipScheduleProvider(
      EpochSchedule epochs,
      Ratio activeSlotCoeff,
      long stabilityWindow,
      LongFunction<byte[]> epochNonce,
      List<byte[]> vrfSecretKeys,
      List<LongFunction<Ratio>> sigmaForEpoch,
      Consumer<ScheduleBuild> buildTelemetry) {
    this(
        epochs,
        activeSlotCoeff,
        stabilityWindow,
        epochNonce,
        vrfSecretKeys,
        sigmaForEpoch,
        buildTelemetry,
        java.util.Collections.nCopies(vrfSecretKeys.size(), ignored -> true));
  }

  /** As above, with an epoch membership lookup so absent pools stay excluded even when f=1. */
  public LeadershipScheduleProvider(
      EpochSchedule epochs,
      Ratio activeSlotCoeff,
      long stabilityWindow,
      LongFunction<byte[]> epochNonce,
      List<byte[]> vrfSecretKeys,
      List<LongFunction<Ratio>> sigmaForEpoch,
      Consumer<ScheduleBuild> buildTelemetry,
      List<LongFunction<Boolean>> memberForEpoch) {
    if (vrfSecretKeys.size() != sigmaForEpoch.size()) {
      throw new IllegalArgumentException(
          "vrfSecretKeys ("
              + vrfSecretKeys.size()
              + ") and sigmaForEpoch ("
              + sigmaForEpoch.size()
              + ") must be index-aligned per pool");
    }
    if (vrfSecretKeys.size() != memberForEpoch.size()) {
      throw new IllegalArgumentException("vrfSecretKeys and memberForEpoch must be index-aligned");
    }
    this.epochs = epochs;
    this.activeSlotCoeff = activeSlotCoeff;
    this.stabilityWindow = stabilityWindow;
    this.epochNonce = epochNonce;
    // Defensive copy of each key (a reference into caller state would let it mutate under us).
    List<byte[]> keys = new ArrayList<>(vrfSecretKeys.size());
    for (byte[] k : vrfSecretKeys) {
      keys.add(k.clone());
    }
    this.vrfSecretKeys = List.copyOf(keys);
    this.sigmaForEpoch = List.copyOf(sigmaForEpoch);
    this.memberForEpoch = List.copyOf(memberForEpoch);
    this.buildTelemetry = buildTelemetry;
  }

  /**
   * The outcome of one off-forge-path schedule build (WP2), for the {@code
   * forge-schedule-build-<net>.csv} telemetry. {@code installed} carries the pool/leader/prove
   * counts; a deferred/failed build reports its reason and 0 counts where unknown.
   */
  public enum BuildResult {
    INSTALLED,
    ETA_NOT_READY,
    SIGMA_NOT_READY,
    FAILED
  }

  /** One schedule-build attempt's telemetry (WP2), emitted by the build thread once it finishes. */
  public record ScheduleBuild(
      String buildStartTs,
      String buildFinishTs,
      long buildMs,
      long scheduleEpoch,
      long fromSlot,
      long toSlot,
      int poolCount,
      int nonzeroSigmaPoolCount,
      long vrfProvesAttempted,
      int leaderSlotsFound,
      BuildResult buildResult) {}

  /** The number of pools this provider schedules (the producer's pool count). */
  public int poolCount() {
    return vrfSecretKeys.size();
  }

  /**
   * FORGE-4: the active-slot coefficient f this provider elects leadership with. Exposed so the
   * producer can assert (in code, not a comment) that it equals the forge's f — a HIT skips the
   * live {@code isLeader} re-check, so a divergent f would KES-sign an invalid-leadership block.
   */
  public Ratio activeSlotCoeff() {
    return activeSlotCoeff;
  }

  /** FORGE-4: the randomness-stabilisation window this provider uses (must match the forge's). */
  public long stabilityWindow() {
    return stabilityWindow;
  }

  /** FORGE-4: the epoch schedule this provider uses (must match the forge's). */
  public EpochSchedule epochs() {
    return epochs;
  }

  /**
   * The pool indices leading {@code slot} per the precomputed schedule, or {@link Optional#empty()}
   * if no schedule for its epoch is ready yet — in which case the caller must fall back to the live
   * per-slot check. Kicks a background build for the epoch when one is missing and its inputs are
   * ready. Cheap and non-blocking: the forge thread never runs the VRF sweep here.
   */
  public Optional<int[]> leadersAt(long slot) {
    long epoch = epochs.epochOf(slot);
    LeadershipSchedule s = schedules.get(epoch);
    if (s != null && s.covers(slot)) {
      // #201: a schedule is installed once and never rebuilt (requestBuildAsync short-circuits on
      // containsKey), so a build that ran on a not-yet-frozen η would govern the WHOLE epoch — and
      // silently, because the forge only ever evaluates the pools an installed schedule names, so
      // an elected slot the wrong schedule omits is never even tried. certFor's η guard catches the
      // false positives (the forge recomputes) but nothing caught the false negatives. Revalidate
      // the fingerprint against the η in force: on a mismatch drop the schedule and fall back to
      // the live per-slot check while a rebuild runs. One 32-byte compare per slot.
      byte[] eta = epochNonce.apply(epoch);
      if (eta == null || s.etaMatches(eta)) {
        return Optional.of(s.leadersAt(slot));
      }
      schedules.remove(epoch, s);
    }
    requestBuildAsync(epoch, slot);
    return Optional.empty();
  }

  /**
   * The precomputed leader {@link BlockForge.VrfCert} for pool {@code poolIndex} at {@code slot} —
   * the cert the schedule already proved when it decided this slot's leadership — for the forge to
   * reuse instead of re-proving the identical VRF on the announce path. Returns it <b>only</b> when
   * it is byte-identical to a fresh {@code evaluateVrf(slot, epochNonce, vrfSecretKey)}: the pool's
   * key must match the schedule's key for that index (the VRF-key guard, defending the pool
   * index↔key alignment), a schedule for the slot's epoch must be installed, and its η + slot
   * guards must pass ({@link LeadershipSchedule#certFor}). Any miss ⇒ {@link Optional#empty()} so
   * the forge recomputes — byte-identical, never wrong.
   *
   * <p>Unlike {@link #leadersAt}, this NEVER kicks a build: it is called on the forge's critical
   * path, so a miss must be a cheap "recompute" and never touch the σ/η build machinery. Bound to a
   * pool index, it is installed as that pool's {@link
   * com.zw3rk.bean.consensus.ForgeLoop.LeaderVrfCache}.
   */
  public Optional<BlockForge.VrfCert> certFor(
      int poolIndex, long slot, byte[] epochNonce, byte[] vrfSecretKey) {
    if (poolIndex < 0 || poolIndex >= vrfSecretKeys.size()) {
      return Optional.empty();
    }
    // VRF-key guard: only ever hand back a cert proved with THIS pool's key. The schedule is
    // index-aligned with vrfSecretKeys, so this also asserts the forge's pool index maps to the key
    // the cert was proved under (a constant-time compare over our own key material).
    if (!MessageDigest.isEqual(vrfSecretKeys.get(poolIndex), vrfSecretKey)) {
      return Optional.empty();
    }
    LeadershipSchedule s = schedules.get(epochs.epochOf(slot));
    if (s == null) {
      return Optional.empty(); // no schedule for this epoch yet ⇒ forge recomputes (fall back)
    }
    return s.certFor(poolIndex, slot, epochNonce);
  }

  /**
   * ZD15: whether the σ the forge holds for {@code slot} equals the σ the installed schedule
   * decided pool {@code poolIndex}'s leadership with. A cache HIT skips {@code isLeader} on the
   * strength of that decision, so a σ that moved since (or a schedule that is gone) must send the
   * forge back to the live check. Cheap: one map read and one rational compare.
   */
  public boolean sigmaAgrees(int poolIndex, long slot, Ratio sigma) {
    LeadershipSchedule s = schedules.get(epochs.epochOf(slot));
    return s != null && s.sigmaMatches(poolIndex, sigma);
  }

  /**
   * The <b>telemetry-only</b> classification of {@link #certFor}'s outcome (WP2), mirroring its
   * guards so a forge miss says exactly WHY it recomputed — the preprod diagnostic. Cheap
   * (constant-time guard checks + one map read, no VRF prove, no build), so it is safe on the forge
   * path; the forge calls it only on a miss. Never a correctness input.
   *
   * <ul>
   *   <li>{@link ForgeLoop.VrfCacheStatus#KEY_MISMATCH} — the pool's VRF key ≠ the schedule's key
   *       for this index (defensive; the wiring keeps them aligned, so this rarely fires);
   *   <li>{@link ForgeLoop.VrfCacheStatus#NO_SCHEDULE} — no schedule installed for the slot's epoch
   *       (the common preprod cause: the epoch sweep has not finished yet);
   *   <li>{@link ForgeLoop.VrfCacheStatus#ETA_MISMATCH} — a schedule exists but its η ≠ the
   *       forge's;
   *   <li>{@link ForgeLoop.VrfCacheStatus#NO_CERT_FOR_SLOT} — η + slot are covered but this pool
   *       did not lead this slot per the schedule (so nothing was cached);
   *   <li>{@link ForgeLoop.VrfCacheStatus#HIT} — the schedule holds this pool's cert for the slot;
   *   <li>{@link ForgeLoop.VrfCacheStatus#UNKNOWN} — an out-of-range pool index (should not
   *       happen).
   * </ul>
   */
  public ForgeLoop.VrfCacheStatus statusFor(
      int poolIndex, long slot, byte[] epochNonce, byte[] vrfSecretKey) {
    if (poolIndex < 0 || poolIndex >= vrfSecretKeys.size()) {
      return ForgeLoop.VrfCacheStatus.UNKNOWN;
    }
    if (!MessageDigest.isEqual(vrfSecretKeys.get(poolIndex), vrfSecretKey)) {
      return ForgeLoop.VrfCacheStatus.KEY_MISMATCH;
    }
    LeadershipSchedule s = schedules.get(epochs.epochOf(slot));
    if (s == null || !s.covers(slot)) {
      return ForgeLoop.VrfCacheStatus.NO_SCHEDULE;
    }
    if (!s.etaMatches(epochNonce)) {
      return ForgeLoop.VrfCacheStatus.ETA_MISMATCH;
    }
    return s.leads(slot, poolIndex)
        ? ForgeLoop.VrfCacheStatus.HIT
        : ForgeLoop.VrfCacheStatus.NO_CERT_FOR_SLOT;
  }

  /** The epoch a forged {@code slot} belongs to — the {@code schedule_epoch} detail column. */
  public long scheduleEpochOf(long slot) {
    return epochs.epochOf(slot);
  }

  /** Whether a schedule for {@code slot}'s epoch is installed ({@code schedule_present}). */
  public boolean schedulePresent(long slot) {
    return schedules.containsKey(epochs.epochOf(slot));
  }

  /** Whether an installed schedule actually covers {@code slot} ({@code schedule_covers_slot}). */
  public boolean scheduleCovers(long slot) {
    LeadershipSchedule s = schedules.get(epochs.epochOf(slot));
    return s != null && s.covers(slot);
  }

  /** Whether a build for {@code slot}'s epoch is in flight ({@code schedule_build_inflight}). */
  public boolean buildInFlight(long slot) {
    return building.contains(epochs.epochOf(slot));
  }

  // --- build machinery ---

  /**
   * Kick a background build of {@code epoch} if it has no schedule yet, its η is ready (cheap
   * pre-check on the caller thread — no VRF sweep, no σ aggregation), and no build is already
   * in-flight. The σ readiness + the sweep happen on the build thread, off the forge path.
   */
  private void requestBuildAsync(long epoch, long liveSlot) {
    if (schedules.containsKey(epoch) || !etaReady(epoch, liveSlot) || !building.add(epoch)) {
      return;
    }
    Thread.ofPlatform()
        .daemon(true)
        .name("leadership-schedule-" + epoch)
        // WS78: node-wide: an unhandled failure in the schedule build halts.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              // WP2: time the build off the forge path and emit one telemetry record for it
              // (installed or deferred), so forge-schedule-build-<net>.csv shows the preprod sweep
              // cost + why a build deferred. from/to are deterministic from the epoch, so they are
              // reported even when the build defers before computing them.
              String startTs = nowIso();
              long startNanos = System.nanoTime();
              BuildResult result = BuildResult.FAILED;
              int nonzero = 0;
              long provesAttempted = 0;
              int leaderSlots = 0;
              try {
                BuildAttempt a = attemptBuild(epoch, liveSlot);
                result = a.result();
                nonzero = a.nonzeroSigmaPoolCount();
                provesAttempted = a.vrfProvesAttempted();
                if (a.schedule().isPresent()) {
                  LeadershipSchedule sc = a.schedule().get();
                  install(epoch, sc);
                  leaderSlots = sc.leaderSlotCount();
                }
              } catch (RuntimeException e) {
                result = BuildResult.FAILED;
                LOG.log(
                    System.Logger.Level.WARNING,
                    "leadership-schedule: build for epoch " + epoch + " failed: " + e);
              } finally {
                // Clear the in-flight flag so a still-unready epoch (η/σ pending) is retried next
                // slot; once installed, leadersAt short-circuits on schedules.containsKey.
                building.remove(epoch);
              }
              emitBuildTelemetry(
                  startTs, startNanos, epoch, result, nonzero, provesAttempted, leaderSlots);
            });
  }

  /** Current UTC instant as a whole-second ISO-8601 string (the build-telemetry timestamp form). */
  private static String nowIso() {
    return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
  }

  /** Build the WP2 {@link ScheduleBuild} record and hand it to the sink (no-op when unwired). */
  private void emitBuildTelemetry(
      String startTs,
      long startNanos,
      long epoch,
      BuildResult result,
      int nonzeroSigma,
      long provesAttempted,
      int leaderSlots) {
    if (buildTelemetry == null) {
      return;
    }
    long buildMs = Math.max(0, (System.nanoTime() - startNanos) / 1_000_000);
    ScheduleBuild rec =
        new ScheduleBuild(
            startTs,
            nowIso(),
            buildMs,
            epoch,
            epochs.firstSlotOf(epoch),
            epochs.firstSlotOf(epoch + 1),
            vrfSecretKeys.size(),
            nonzeroSigma,
            provesAttempted,
            leaderSlots,
            result);
    try {
      buildTelemetry.accept(rec);
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING, "leadership-schedule: build telemetry sink failed: " + e);
    }
  }

  /**
   * The richer build outcome (WP2): the schedule (present iff installed) plus its classification
   * and the sweep counts, so the build thread can both install AND report. {@code
   * nonzeroSigmaPoolCount} counts pools with non-zero σ; {@code vrfProvesAttempted} counts the
   * actual slot × pool sweep (which includes zero-σ pools when f=1). Both are meaningful only for
   * {@link BuildResult#INSTALLED} (0 when the build deferred before counting).
   */
  record BuildAttempt(
      Optional<LeadershipSchedule> schedule,
      BuildResult result,
      int nonzeroSigmaPoolCount,
      long vrfProvesAttempted) {
    static BuildAttempt deferred(BuildResult reason) {
      return new BuildAttempt(Optional.empty(), reason, 0, 0);
    }
  }

  /**
   * Attempt the build for {@code epoch} synchronously, returning the schedule (if installable) plus
   * the reason + sweep counts. The testable core of the background build and of {@link #buildFor}.
   * <em>Defer, do not bake</em> when η is not frozen/available ({@link BuildResult#ETA_NOT_READY})
   * or any pool's σ has not settled ({@link BuildResult#SIGMA_NOT_READY}).
   */
  BuildAttempt attemptBuild(long epoch, long liveSlot) {
    if (!etaReady(epoch, liveSlot)) {
      return BuildAttempt.deferred(BuildResult.ETA_NOT_READY);
    }
    byte[] eta = epochNonce.apply(epoch);
    if (eta == null) {
      return BuildAttempt.deferred(BuildResult.ETA_NOT_READY);
    }
    List<LeadershipSchedule.PoolLeadershipInputs> inputs = new ArrayList<>(vrfSecretKeys.size());
    int nonzeroSigma = 0;
    int sweptPools = 0;
    for (int i = 0; i < vrfSecretKeys.size(); i++) {
      Ratio sigma = sigmaForEpoch.get(i).apply(epoch);
      if (sigma == null) {
        return BuildAttempt.deferred(BuildResult.SIGMA_NOT_READY);
      }
      Boolean member = memberForEpoch.get(i).apply(epoch);
      if (member == null) {
        return BuildAttempt.deferred(BuildResult.SIGMA_NOT_READY);
      }
      if (member && sigma.numerator().signum() != 0) {
        nonzeroSigma++; // a σ=0 pool leads nothing, so its slot sweep is skipped in compute
      }
      if (member
          && (sigma.numerator().signum() != 0 || activeSlotCoeff.compareTo(Ratio.ONE) >= 0)) {
        sweptPools++;
      }
      inputs.add(new LeadershipSchedule.PoolLeadershipInputs(vrfSecretKeys.get(i), sigma, member));
    }
    long from = epochs.firstSlotOf(epoch);
    long to = epochs.firstSlotOf(epoch + 1);
    // Every swept pool costs one VRF prove per slot; at f=1 this includes zero-σ pools.
    long provesAttempted = (long) sweptPools * Math.max(0, to - from);
    LeadershipSchedule sc =
        LeadershipSchedule.compute(epoch, from, to, eta, activeSlotCoeff, inputs);
    return new BuildAttempt(Optional.of(sc), BuildResult.INSTALLED, nonzeroSigma, provesAttempted);
  }

  /**
   * Cheap η readiness: {@code epoch}'s nonce is frozen at {@code liveSlot} (past its stabilisation
   * point) and available from the follow. No σ aggregation, so this is safe to call on the forge
   * thread each slot. The <em>current</em> epoch is always frozen (we are inside it); this only
   * defers a premature future epoch.
   */
  boolean etaReady(long epoch, long liveSlot) {
    long from = epochs.firstSlotOf(epoch);
    return LeadershipScheduleEmitter.epochNonceStable(liveSlot, from, stabilityWindow)
        && epochNonce.apply(epoch) != null;
  }

  /**
   * Build the schedule for {@code epoch} synchronously (the testable seam), or empty — <em>defer,
   * do not bake</em> — when the epoch's η is not yet frozen/available or any pool's σ has not
   * settled. The cert-only view over {@link #attemptBuild}; never produces a schedule from a
   * transient miss, which would silently skip a pool for the whole epoch.
   */
  Optional<LeadershipSchedule> buildFor(long epoch, long liveSlot) {
    return attemptBuild(epoch, liveSlot).schedule();
  }

  /**
   * Publish a built schedule (volatile via the map) and prune epochs older than {@code epoch-1}.
   */
  void install(long epoch, LeadershipSchedule schedule) {
    schedules.put(epoch, schedule);
    schedules.keySet().removeIf(e -> e < epoch - 1);
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "📅 leadership schedule ready: epoch %d — %d leader slot(s) across %d pool(s)",
            epoch, schedule.leaderSlotCount(), schedule.poolCount()));
  }

  /** Test hook: the schedule currently held for {@code epoch}, if any. */
  Optional<LeadershipSchedule> scheduleFor(long epoch) {
    return Optional.ofNullable(schedules.get(epoch));
  }
}
