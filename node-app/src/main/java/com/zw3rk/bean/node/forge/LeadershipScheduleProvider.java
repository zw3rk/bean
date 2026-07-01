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
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.EpochSchedule;
import com.zw3rk.bean.node.LeadershipScheduleEmitter;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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

  // Published schedules keyed by epoch (current + at most a neighbour); pruned on install. A
  // volatile-per-entry ConcurrentHashMap: the forge thread reads, the build thread publishes.
  private final Map<Long, LeadershipSchedule> schedules = new ConcurrentHashMap<>();
  // Epochs with an in-flight build — dedupes concurrent/sequential build spawns.
  private final Set<Long> building = ConcurrentHashMap.newKeySet();

  public LeadershipScheduleProvider(
      EpochSchedule epochs,
      Ratio activeSlotCoeff,
      long stabilityWindow,
      LongFunction<byte[]> epochNonce,
      List<byte[]> vrfSecretKeys,
      List<LongFunction<Ratio>> sigmaForEpoch) {
    if (vrfSecretKeys.size() != sigmaForEpoch.size()) {
      throw new IllegalArgumentException(
          "vrfSecretKeys ("
              + vrfSecretKeys.size()
              + ") and sigmaForEpoch ("
              + sigmaForEpoch.size()
              + ") must be index-aligned per pool");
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
  }

  /** The number of pools this provider schedules (the producer's pool count). */
  public int poolCount() {
    return vrfSecretKeys.size();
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
      return Optional.of(s.leadersAt(slot));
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
        .start(
            () -> {
              try {
                buildFor(epoch, liveSlot).ifPresent(sc -> install(epoch, sc));
              } catch (RuntimeException e) {
                System.err.println(
                    "leadership-schedule: build for epoch " + epoch + " failed: " + e);
              } finally {
                // Clear the in-flight flag so a still-unready epoch (η/σ pending) is retried next
                // slot; once installed, leadersAt short-circuits on schedules.containsKey.
                building.remove(epoch);
              }
            });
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
   * Build the schedule for {@code epoch} synchronously (the testable seam; also the body of the
   * background build). Returns empty — <em>defer, do not bake</em> — when the epoch's η is not yet
   * frozen, η is unavailable, or any pool's σ has not settled ({@code sigmaForEpoch} returns {@code
   * null}). Never produces a schedule from a transient miss, which would silently skip a pool for
   * the whole epoch.
   */
  Optional<LeadershipSchedule> buildFor(long epoch, long liveSlot) {
    if (!etaReady(epoch, liveSlot)) {
      return Optional.empty();
    }
    byte[] eta = epochNonce.apply(epoch);
    if (eta == null) {
      return Optional.empty();
    }
    List<LeadershipSchedule.PoolLeadershipInputs> inputs = new ArrayList<>(vrfSecretKeys.size());
    for (int i = 0; i < vrfSecretKeys.size(); i++) {
      Ratio sigma = sigmaForEpoch.get(i).apply(epoch);
      if (sigma == null) {
        return Optional
            .empty(); // σ not settled yet — retry next slot, never a σ=0 whole-epoch skip
      }
      inputs.add(new LeadershipSchedule.PoolLeadershipInputs(vrfSecretKeys.get(i), sigma));
    }
    long from = epochs.firstSlotOf(epoch);
    long to = epochs.firstSlotOf(epoch + 1);
    return Optional.of(LeadershipSchedule.compute(epoch, from, to, eta, activeSlotCoeff, inputs));
  }

  /**
   * Publish a built schedule (volatile via the map) and prune epochs older than {@code epoch-1}.
   */
  void install(long epoch, LeadershipSchedule schedule) {
    schedules.put(epoch, schedule);
    schedules.keySet().removeIf(e -> e < epoch - 1);
    System.out.printf(
        "📅 leadership schedule ready: epoch %d — %d leader slot(s) across %d pool(s)%n",
        epoch, schedule.leaderSlotCount(), schedule.poolCount());
  }

  /** Test hook: the schedule currently held for {@code epoch}, if any. */
  Optional<LeadershipSchedule> scheduleFor(long epoch) {
    return Optional.ofNullable(schedules.get(epoch));
  }
}
