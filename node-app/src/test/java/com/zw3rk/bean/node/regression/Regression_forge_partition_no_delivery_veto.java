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

import com.zw3rk.bean.node.ForgeSyncGate;
import com.zw3rk.bean.node.MultiPeerFollower;
import com.zw3rk.bean.node.NodeConfig;
import org.junit.jupiter.api.Test;

/**
 * Forge-on-partition guard (b) — the no-delivery forge gate + the de-masked stall progress.
 *
 * <p>Replays the 2026-11-26 darwin-2 shape (02:54–04:01Z: the delivery drought from ~02:55, 11
 * forges on the un-anchored tip, 7 orphaned, network blocks resuming at 04:01): a partitioned peer
 * set delivers nothing while own leader slots keep coming. The 512-block RCA fix #3 has two
 * halves, both pinned here:
 *
 * <ul>
 *   <li><b>Stall progress is network-delivery-keyed.</b> Every tip-freeze watchdog used to reset on
 *       any tip advance — including our own solo forges — so a partitioned producer reset its
 *       stall clock with every self-forge forever (the PARTITION log's "self-forges were masking
 *       the stall watchdogs' tip-advance reset"). The follow loop now drives the freeze watchdogs
 *       with {@link MultiPeerFollower#stallProgressVersion}, which freezes while only self-forges
 *       advance the tip and moves on genuine network delivery. Before the first delivery (genesis,
 *       bootstrapping, a single-producer devnet) it is the tip version — byte-identical to today.
 *   <li><b>Forging is suppressed after a bounded no-delivery window</b> ({@link
 *       ForgeSyncGate#noDeliveryVetoDecision}), default-OFF behind {@code --forge-no-delivery-veto}
 *       with a MONITOR mode that logs would-suppress decisions. Poisson gaps (a healthy quiet
 *       stretch far below the window) never suppress; neither do the no-baseline / not-following /
 *       no-stamp edges.
 * </ul>
 */
final class Regression_forge_partition_no_delivery_veto {

  private static final long T0 = 1_700_000_000_000L;
  private static final long WINDOW = ForgeSyncGate.NO_DELIVERY_FORGE_VETO_WINDOW_MILLIS;

  // ── the pure gate ──────────────────────────────────────────────────────────

  @Test
  void offNeverSuppressesEvenThroughAnHourLongDrought() {
    // Default-OFF: byte-identical to today — a 65-minute drought (the full d2 window) forges.
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.FORGE,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.OFF, true, true, T0, T0 + 3_900_000L, WINDOW));
  }

  @Test
  void enforceSuppressesOnceTheDroughtCrossesTheWindow() {
    long stamp = T0;
    // A leader slot 60 s after the last delivery: fresh — forge.
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.FORGE,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.ENFORCE, true, true, stamp, T0 + 60_000L, WINDOW));
    // A leader slot past the window with zero deliveries since: suppress (the 7 d2 orphans).
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.VETO,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.ENFORCE, true, true, stamp, T0 + WINDOW + 1, WINDOW));
  }

  @Test
  void boundaryDroughtEqualToTheWindowSuppresses() {
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.VETO,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.ENFORCE, true, true, T0, T0 + WINDOW, WINDOW));
  }

  @Test
  void monitorLogsButForges() {
    // MONITOR past the window: would-suppress, but the block is still emitted (the soak mode the
    // owner flips to ENFORCE only after zero disagreements on real data).
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.MONITOR_LOG,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.MONITOR, true, true, T0, T0 + WINDOW + 1, WINDOW));
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.FORGE,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.MONITOR, true, true, T0, T0 + 60_000L, WINDOW));
  }

  @Test
  void poissonGapNeverSuppresses() {
    // A healthy quiet stretch: 180 s with no delivery (a routine low-density gap at f=0.05,
    // P ≈ e^-9) is far below the 300 s window — a legitimate gap-ender still forges.
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.FORGE,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.ENFORCE, true, true, T0, T0 + 180_000L, WINDOW));
  }

  @Test
  void noBaselineNeverSuppresses_genesisBootstrappingDevnet() {
    // No delivery seen yet (cold boot, genesis, a single-producer devnet that never delivers):
    // "we WERE delivering, then it stopped" is false, so there is nothing to have stopped.
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.FORGE,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.ENFORCE, false, true, T0, T0 + WINDOW + 1, WINDOW));
    // No stamp at all (single-peer path before the first adoption): fail open.
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.FORGE,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.ENFORCE, true, true, -1L, T0 + WINDOW + 1, WINDOW));
  }

  @Test
  void soleProducerNeverSuppresses() {
    // Not following a network (single-peer / sole producer): our tip IS the tip — a delivery
    // drought is meaningless, so even an ancient stamp never vetoes (devnet liveness).
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.FORGE,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.ENFORCE, true, false, T0, T0 + 3_600_000L, WINDOW));
  }

  @Test
  void nonPositiveWindowAndClockSkewFailOpen() {
    // A misconfigured (zero/negative) window never vetoes — an unconfigured flag cannot change
    // forging — and a stamp from the future (clock skew) is not a drought.
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.FORGE,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.ENFORCE, true, true, T0, T0 + WINDOW + 1, 0L));
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.FORGE,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.ENFORCE, true, true, T0 + 60_000L, T0, WINDOW));
  }

  // ── the d2 timeline replay ─────────────────────────────────────────────────

  @Test
  void replayD2OutageShape_suppressesWhilePartitionedForgesWhenDelivering() {
    // d2 clock: last network delivery ≈02:55Z (T0), own leader slots through the drought, network
    // blocks resuming ≈04:01Z.
    // 03:07Z slot (the landed 150339 @3380852: deliveries flowing, stamp 60 s old): forge.
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.FORGE,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.ENFORCE, true, true, T0 + 660_000L, T0 + 720_000L, WINDOW));
    // 03:18Z slot (the orphaned 150344 @3381502: ~23 min with zero deliveries): suppress.
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.VETO,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.ENFORCE, true, true, T0, T0 + 1_380_000L, WINDOW));
    // Same slot in MONITOR: would-suppress, still forges (soak telemetry, no behaviour change).
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.MONITOR_LOG,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.MONITOR, true, true, T0, T0 + 1_380_000L, WINDOW));
    // 04:01Z: network blocks resume — the stamp is fresh again, so the next leader slot forges
    // (150414/150419 landed on both chains).
    long resumed = T0 + 3_900_000L;
    assertEquals(
        ForgeSyncGate.NoDeliveryVetoDecision.FORGE,
        ForgeSyncGate.noDeliveryVetoDecision(
            NodeConfig.ForgeVetoMode.ENFORCE, true, true, resumed, resumed + 60_000L, WINDOW));
  }

  // ── the de-masked stall progress ───────────────────────────────────────────

  @Test
  void stallProgressIsDeliveryKeyedOnceABaselineExists() {
    // Baseline seen (≥1 network delivery): the version is the delivery epoch — it freezes while
    // self-forges advance the tip, so the freeze watchdogs can see the partition.
    assertEquals(
        7L, MultiPeerFollower.stallProgressVersion(true, 7L, 12_001L),
        "with a baseline the epoch (frozen) is the progress, not the self-forged tip");
    // No baseline yet (genesis / bootstrapping / single-producer devnet): the tip version, i.e.
    // byte-identical to today — a solo forger never trips its own stall watchdogs.
    assertEquals(
        12_001L, MultiPeerFollower.stallProgressVersion(false, 0L, 12_001L),
        "without a baseline the tip version is the progress (today's behaviour)");
  }

}
