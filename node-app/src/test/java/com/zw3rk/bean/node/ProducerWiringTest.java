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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.AsyncForgeTelemetry;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.node.forge.BlockProducer;
import com.zw3rk.bean.node.leios.LeiosProducerNotifier;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * The producer-spine hard-fork refuse gate (T1.2 / #48): the producer must refuse to forge once the
 * <em>enacted</em> protocol major moves into an era bean cannot produce blocks for — but a Dijkstra
 * major (12) is now a <b>forge</b> era (the arm-8 Leios ranking block), not a refuse era. The
 * ceiling is derived from the Era registry, never hard-coded.
 */
final class ProducerWiringTest {

  @Test
  void doesNotRefuseAtConwayMajors() {
    // Conway's whole window (9..11) is forgeable, so the spine never refuses there.
    for (int major = Era.CONWAY.protocolMajorLow();
        major <= Era.CONWAY.protocolMajorHigh();
        major++) {
      assertFalse(
          ProducerWiring.refuseForgeForEnactedMajor(major),
          "the producer must forge at the Conway major " + major);
    }
  }

  @Test
  void doesNotRefuseAtTheDijkstraMajor() {
    // The core of #48: a Dijkstra enacted major (12) must NOT refuse — bean forges the arm-8
    // ranking
    // block. (Before the era-aware gate this refused, because the gate hard-coded Conway's 11.)
    assertFalse(
        ProducerWiring.refuseForgeForEnactedMajor(Era.DIJKSTRA.protocolMajorLow()),
        "a Dijkstra major (12) is a forge era, not a refuse era");
  }

  @Test
  void refusesBeyondTheHighestForgeableEra() {
    // An enacted major past every era bean can forge is a genuine "bean too old" refuse — bean
    // would
    // otherwise stamp a version it cannot honour for a block format it does not implement.
    assertTrue(
        ProducerWiring.refuseForgeForEnactedMajor(Era.highestForgeableProtocolMajor() + 1),
        "a post-Dijkstra major (an era bean does not implement) must refuse");
  }

  @Test
  void theForgeCeilingIsDerivedFromTheEraRegistry() {
    // The refuse boundary is exactly the registry's highest forge-implemented major (Dijkstra's
    // 12),
    // not a separate hard-coded constant that could drift.
    assertFalse(ProducerWiring.refuseForgeForEnactedMajor(Era.highestForgeableProtocolMajor()));
    assertTrue(ProducerWiring.refuseForgeForEnactedMajor(Era.highestForgeableProtocolMajor() + 1));
  }

  @Test
  void publicProducerProtocolMajorOverrideRequiresExplicitDevTestOptIn() {
    assertThrows(
        IllegalStateException.class,
        () -> ProducerWiring.validateProtocolMajorOverride(11, true, 2L, false));
    assertThrows(
        IllegalStateException.class,
        () -> ProducerWiring.validateProtocolMajorOverride(11, true, 1L, false));
    assertThrows(
        IllegalStateException.class,
        () -> ProducerWiring.validateProtocolMajorOverride(11, true, 764824073L, false));
  }

  @Test
  void protocolMajorOverrideIsStillAllowedForDevnetOrExplicitOptIn() {
    ProducerWiring.validateProtocolMajorOverride(12, true, 164L, false);
    ProducerWiring.validateProtocolMajorOverride(11, true, 2L, true);
    ProducerWiring.validateProtocolMajorOverride(-1, true, 2L, false);
    ProducerWiring.validateProtocolMajorOverride(11, false, 2L, false);
  }

  // ---- T1.6 from-genesis producer η source + the throttle-overflow that hid its deadlock --------

  @Test
  void multiPeerOverrideWinsAsTheEtaSource() {
    // When a multi-peer LiveEpochNonce override is supplied it is the η source verbatim (its
    // seedIfUnset/per-adoption publish owns η under multi-peer) — never replaced by the monitor.
    BlockProducer.FollowEpochNonce override = epoch -> new byte[] {1, 2, 3};
    assertSame(
        override,
        ProducerWiring.resolveFollowEpochNonce(override, null, false),
        "a non-null override is the η source");
    assertSame(
        override,
        ProducerWiring.resolveFollowEpochNonce(override, null, true),
        "the override wins even from genesis");
  }

  @Test
  void fromGenesisSelfMaintainsEtaRatherThanReadingTheEmptyMonitor() {
    // The single-peer from-genesis fix (#52): with no override, a from-genesis producer must return
    // null so BlockProducer self-maintains η from the seeded neutral nonce. Reading the (empty)
    // HeaderMonitor instead yielded forEpoch(0)==null every slot → the producer never forged (the
    // genesis bootstrap deadlock). null monitor here exercises the self-maintain branch; the
    // non-null-monitor case (fromGenesis short-circuits before any monitor deref) is covered live
    // by
    // GenesisLeadershipForgeIT.
    assertNull(
        ProducerWiring.resolveFollowEpochNonce(null, null, true),
        "from genesis with no override ⇒ self-maintain (null), not the empty monitor");
    // Snapshot-less single-peer with no monitor at all also self-maintains.
    assertNull(
        ProducerWiring.resolveFollowEpochNonce(null, null, false),
        "no override + no monitor ⇒ self-maintain (null)");
  }

  @Test
  void syncWarnFiresTheFirstTimeThenThrottles_noSentinelUnderflow() {
    // The throttle-overflow regression: lastSyncWarnSlot starts at Long.MIN_VALUE; the old inline
    // `wallClockSlot - w >= 30` underflowed to a negative difference, so the "catching up" warning
    // NEVER fired and silently hid the caughtUp deadlock. It must fire the first time (sentinel)…
    assertTrue(
        ProducerWiring.dueForSyncWarn(Long.MIN_VALUE, 4180L),
        "first warning (unset sentinel) must fire — not underflow to a negative diff");
    // …then throttle: not again within 30 slots, again at/after 30.
    assertFalse(ProducerWiring.dueForSyncWarn(4180L, 4181L), "1 slot later ⇒ throttled");
    assertFalse(ProducerWiring.dueForSyncWarn(4180L, 4180L + 29), "29 slots later ⇒ throttled");
    assertTrue(ProducerWiring.dueForSyncWarn(4180L, 4180L + 30), "30 slots later ⇒ due again");
    // Sanity: the sentinel-with-zero-wallclock case the old code also mishandled.
    assertEquals(true, ProducerWiring.dueForSyncWarn(Long.MIN_VALUE, 0L), "sentinel always due");
  }

  // ---------------------------------------------------------- #171 composeForgeableGate

  @Test
  void composeForgeableGate_bothNull_isNull() {
    // Multi-peer / relay: no single-peer skip and (veto OFF) no veto ⇒ no gate at all — exactly the
    // pre-#171 behaviour (ForgeLoop's forgeableAtSlot defaults always-true).
    assertNull(ProducerWiring.composeForgeableGate(null, null));
  }

  @Test
  void composeForgeableGate_oneNull_isTheOtherVerbatim() {
    ForgeLoop.ForgeableGate skip =
        (s, tip) -> s != 7 ? ForgeLoop.Verdict.forgeOn(tip) : ForgeLoop.Verdict.skip(); // skip 7
    ForgeLoop.ForgeableGate veto =
        (s, tip) -> s != 9 ? ForgeLoop.Verdict.forgeOn(tip) : ForgeLoop.Verdict.skip(); // veto 9
    assertSame(
        veto, ProducerWiring.composeForgeableGate(null, veto), "no skip ⇒ the veto verbatim");
    assertSame(
        skip, ProducerWiring.composeForgeableGate(skip, null), "no veto ⇒ the skip verbatim");
  }

  @Test
  void composeForgeableGate_both_isSkipAndVeto_shortCircuit() {
    // The composed gate forges only when BOTH allow it; a SKIP (single-peer defer) short-circuits
    // so the veto is never consulted (there is nothing to forge on our losing fork).
    java.util.concurrent.atomic.AtomicBoolean vetoConsulted =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    ForgeLoop.ForgeableGate skip =
        (s, tip) -> s != 7 ? ForgeLoop.Verdict.forgeOn(tip) : ForgeLoop.Verdict.skip(); // skip 7
    ForgeLoop.ForgeableGate veto =
        (s, tip) -> {
          vetoConsulted.set(true);
          return s != 9 ? ForgeLoop.Verdict.forgeOn(tip) : ForgeLoop.Verdict.skip(); // veto 9
        };
    ForgeLoop.ForgeableGate gate = ProducerWiring.composeForgeableGate(skip, veto);

    // Slot 7: single-peer says SKIP ⇒ gate false, and the veto is NOT consulted (short-circuit).
    vetoConsulted.set(false);
    assertFalse(gate.decide(7, Optional.empty()).forge(), "skip ⇒ do not forge");
    assertFalse(vetoConsulted.get(), "a skip must short-circuit before the veto");

    // Slot 9: single-peer allows, veto says SKIP ⇒ gate false (veto consulted).
    vetoConsulted.set(false);
    assertFalse(gate.decide(9, Optional.empty()).forge(), "veto ⇒ do not forge");
    assertTrue(vetoConsulted.get(), "the veto is consulted when the single-peer gate allows");

    // Slot 5: both allow ⇒ forge.
    assertTrue(gate.decide(5, Optional.empty()).forge(), "both allow ⇒ forge");
  }

  // ------------------------------------------------ feat/partition-forge-veto composePartitionVeto

  private static final long S = 115_565_000L; // an elected leader slot
  private static final Optional<com.zw3rk.bean.storage.ImmutableDb.StoredBlock> TIP =
      Optional.empty();

  private static java.util.function.Supplier<MultiPeerFollower.PartitionState> confirmed() {
    return () -> new MultiPeerFollower.PartitionState(true, 320, 9);
  }

  private static java.util.function.Supplier<MultiPeerFollower.PartitionState> healthy() {
    return () -> MultiPeerFollower.PartitionState.HEALTHY;
  }

  private static final ForgeSyncGate.PartitionVetoMode OFF = ForgeSyncGate.PartitionVetoMode.OFF;
  private static final ForgeSyncGate.PartitionVetoMode MONITOR =
      ForgeSyncGate.PartitionVetoMode.MONITOR;
  private static final ForgeSyncGate.PartitionVetoMode ENFORCE =
      ForgeSyncGate.PartitionVetoMode.ENFORCE;

  /**
   * RED→GREEN, guardrail 1. RED (today, on the leios path): the forgeable gate is {@code
   * composeForgeableGate(null,null) == null}, which ForgeLoop treats as {@link
   * ForgeLoop.ForgeableGate#ALWAYS} — so a CONFIRMED partition still forges a solo block that will
   * orphan. GREEN: wrapping with the partition veto (ENFORCE, confirmed) SKIPs the slot — no solo
   * block. OFF returns the inner gate verbatim (byte-identical), so nothing changes by default.
   */
  @Test
  void composePartitionVeto_redToGreen_confirmedPartitionSkipsInsteadOfForgingSoloBlock() {
    // RED — today's leios gate forges the solo block even when a partition is confirmed.
    assertNull(ProducerWiring.composeForgeableGate(null, null));
    assertTrue(
        ForgeLoop.ForgeableGate.ALWAYS.decide(S, TIP).forge(),
        "today (no partition veto): the elected slot forges a solo block onto the stale tip");

    // GREEN — ENFORCE + confirmed ⇒ the veto skips, so no solo block is emitted to be orphaned.
    ForgeLoop.ForgeableGate green = ProducerWiring.composePartitionVeto(null, ENFORCE, confirmed());
    assertFalse(
        green.decide(S, TIP).forge(),
        "ENFORCE + CONFIRMED partition ⇒ VETO ⇒ the elected slot is skipped (no solo block)");

    // Guardrail 1 — OFF returns the inner gate verbatim (null stays null ⇒ ALWAYS-forge).
    assertNull(
        ProducerWiring.composePartitionVeto(null, OFF, confirmed()),
        "OFF ⇒ inner verbatim (null) ⇒ byte-identical, no veto even when confirmed");
  }

  /** Guardrail 1: mode OFF returns a non-null inner gate verbatim (same reference, unchanged). */
  @Test
  void composePartitionVeto_off_isInnerVerbatim() {
    ForgeLoop.ForgeableGate inner =
        (s, tip) -> s != 7 ? ForgeLoop.Verdict.forgeOn(tip) : ForgeLoop.Verdict.skip();
    assertSame(
        inner,
        ProducerWiring.composePartitionVeto(inner, OFF, confirmed()),
        "OFF ⇒ the wrapper is a no-op (inner returned by identity)");
  }

  /**
   * Guardrails 2–5: NOT confirmed (healthy delivering net / sole-producer devnet / unconfigured
   * density / single-peer / first-suspicion — all publish HEALTHY) ⇒ the veto never fires and the
   * inner gate decides, in EVERY armed mode. A null inner (leios/relay path) ⇒ forge on the read
   * tip.
   */
  @Test
  void composePartitionVeto_notConfirmed_delegatesToInner() {
    for (ForgeSyncGate.PartitionVetoMode mode :
        new ForgeSyncGate.PartitionVetoMode[] {MONITOR, ENFORCE}) {
      // Null inner (leios path): not confirmed ⇒ forge on the tip (byte-identical to ALWAYS).
      assertTrue(
          ProducerWiring.composePartitionVeto(null, mode, healthy()).decide(S, TIP).forge(),
          "armed + HEALTHY + null inner ⇒ forge (" + mode + ")");
      // Non-null inner: not confirmed ⇒ the inner gate's verdict passes through unchanged.
      ForgeLoop.ForgeableGate inner =
          (s, tip) -> s == 9 ? ForgeLoop.Verdict.skip() : ForgeLoop.Verdict.forgeOn(tip);
      ForgeLoop.ForgeableGate gate = ProducerWiring.composePartitionVeto(inner, mode, healthy());
      assertTrue(
          gate.decide(S, TIP).forge(), "not confirmed ⇒ inner decides — forge (" + mode + ")");
      assertFalse(
          gate.decide(9, TIP).forge(), "not confirmed ⇒ inner decides — its skip (" + mode + ")");
    }
  }

  /**
   * ENFORCE + confirmed ⇒ VETO short-circuits BEFORE the inner gate — the inner is never consulted
   * (there is nothing to forge during a confirmed partition).
   */
  @Test
  void composePartitionVeto_enforceConfirmed_skipsWithoutConsultingInner() {
    java.util.concurrent.atomic.AtomicBoolean innerConsulted =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    ForgeLoop.ForgeableGate inner =
        (s, tip) -> {
          innerConsulted.set(true);
          return ForgeLoop.Verdict.forgeOn(tip);
        };
    ForgeLoop.ForgeableGate gate = ProducerWiring.composePartitionVeto(inner, ENFORCE, confirmed());
    assertFalse(gate.decide(S, TIP).forge(), "confirmed ⇒ skip");
    assertFalse(
        innerConsulted.get(), "the confirmed-partition veto short-circuits before the inner");
  }

  /**
   * MONITOR + confirmed ⇒ log-but-FORGE: the block is still emitted (the inner gate decides), so a
   * soak run can align the would-veto lines with the actual orphan/rollback episodes before
   * flipping to ENFORCE. Contrast with ENFORCE above (which skips the same slot).
   */
  @Test
  void composePartitionVeto_monitorConfirmed_forgesAndConsultsInner() {
    java.util.concurrent.atomic.AtomicBoolean innerConsulted =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    ForgeLoop.ForgeableGate inner =
        (s, tip) -> {
          innerConsulted.set(true);
          return ForgeLoop.Verdict.forgeOn(tip);
        };
    ForgeLoop.ForgeableGate gate = ProducerWiring.composePartitionVeto(inner, MONITOR, confirmed());
    assertTrue(
        gate.decide(S, TIP).forge(),
        "MONITOR + CONFIRMED ⇒ log a would-veto but STILL FORGE (the block is emitted)");
    assertTrue(innerConsulted.get(), "MONITOR forges through the inner gate (not short-circuited)");

    // Null inner (leios path): MONITOR + confirmed still forges on the read tip.
    assertTrue(
        ProducerWiring.composePartitionVeto(null, MONITOR, confirmed()).decide(S, TIP).forge(),
        "MONITOR + CONFIRMED + null inner ⇒ forge on the tip (soak, not skip)");
  }

  // ---------------------------------------- PROBLEM 3: the resolved partition-veto boot config
  // echo

  /**
   * The boot config echo reports mode + confirmFires + density + the armed state, so an operator
   * can VERIFY on the box that the flags took effect (the live soak had no such echo). OFF ⇒ a
   * "disabled" line; MONITOR/ENFORCE ⇒ the resolved confirmFires + density +
   * "armed"/"skips"/"logs".
   */
  @Test
  void partitionVetoConfigEcho_reportsResolvedModeConfirmFiresDensityAndArmedState() {
    String off = ProducerWiring.partitionVetoConfigEcho(OFF, 2, 0.05);
    assertTrue(off.contains("mode=off"), "OFF ⇒ mode=off");
    assertTrue(off.contains("disabled"), "OFF ⇒ disabled");

    String monitor = ProducerWiring.partitionVetoConfigEcho(MONITOR, 1, 0.05);
    assertTrue(monitor.contains("mode=monitor"), "mode echoed");
    assertTrue(monitor.contains("confirmFires=1"), "confirmFires echoed (the un-verifiable value)");
    assertTrue(monitor.contains("activeSlotsPerSecond=0.050"), "density echoed");
    assertTrue(monitor.contains("armed"), "density>0 ⇒ armed");
    assertTrue(monitor.contains("logs a would-veto"), "MONITOR logs, never skips");

    String enforce = ProducerWiring.partitionVetoConfigEcho(ENFORCE, 3, 0.05);
    assertTrue(enforce.contains("confirmFires=3"), "a higher bar is echoed verbatim");
    assertTrue(enforce.contains("skips"), "ENFORCE skips elected slots");

    // Density unset (no multi-peer follower configured) ⇒ the echo says the veto can never arm.
    String noDensity = ProducerWiring.partitionVetoConfigEcho(MONITOR, 1, 0.0);
    assertTrue(noDensity.contains("density-unset"), "density=0 ⇒ off (can never arm)");
  }

  @Test
  void packMempoolSnapshotForForgeDrainsOnlyIncludedTransactions() {
    Mempool.Tx first = mempoolTx(1, uintItem(1), emptyWitness());
    Mempool.Tx oversized = mempoolTx(2, bytesItem(96), emptyWitness());
    Mempool.Tx later = mempoolTx(3, uintItem(2), emptyWitness());
    long extraBodyBytes = 7;
    long limit =
        BlockForge.body(List.of(first.toRawTx().orElseThrow(), later.toRawTx().orElseThrow()))
                .size()
            + extraBodyBytes;

    BlockPacker.Packed<Mempool.Tx> packed =
        ProducerWiring.packMempoolSnapshotForForge(
            List.of(first, oversized, later), new BlockPacker.Limits(limit, 0, 0), extraBodyBytes);

    assertEquals(List.of(first, later), packed.selected());
    assertEquals(2, packed.rawTxs().size());
    assertArrayEquals(first.rawBody(), packed.rawTxs().get(0).body());
    assertArrayEquals(later.rawBody(), packed.rawTxs().get(1).body());
    assertEquals(limit, packed.bodySize());
    assertEquals(1, packed.droppedForSize());
  }

  @Test
  void fullValidationMempoolCanFeedForge() {
    byte[] input = filled(32, 0x0A);
    Mempool mempool = fullValidationMempoolWith(input);
    java.util.concurrent.atomic.AtomicBoolean warned =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    List<Mempool.Tx> snapshot = ProducerWiring.forgeableMempoolSnapshot(mempool, warned);

    assertEquals(1, snapshot.size(), "full validation preserves the valid forge input path");
    assertFalse(warned.get(), "no relaxed-mode warning on the valid path");
  }

  @Test
  void actualForgeBodySupplierHonoursTheWholeEbReservationLifecycle() {
    Mempool mempool = fullValidationMempoolWith(filled(32, 0x21), filled(32, 0x22));
    List<Mempool.Tx> ordered = mempool.forgeSnapshot();
    LeiosProducerNotifier notifier =
        new LeiosProducerNotifier(mempool, new LeiosProducerStore(), 1 << 20);
    LongFunction<List<com.zw3rk.bean.ledger.conway.RawTx>> supplier =
        ProducerWiring.productionForgeBodySupplier(
            mempool,
            new AtomicBoolean(),
            () -> new BlockPacker.Limits(1 << 20, 0, 0),
            () -> Era.CONWAY.protocolMajorLow(),
            null,
            notifier::isTransactionReserved,
            new AtomicReference<>(List.of()),
            new AtomicReference<>(ForgeTelemetrySink.DIRECT));

    var prepared = notifier.forgeFrom(10, List.of(ordered.get(0)), 12).orElseThrow();
    List<com.zw3rk.bean.ledger.conway.RawTx> reserved = supplier.apply(10);
    assertEquals(1, reserved.size(), "reserved X is excluded from the ordinary RB");
    assertArrayEquals(ordered.get(1).rawBody(), reserved.get(0).body(), "order is preserved");
    assertEquals(2, mempool.size(), "prepare is non-destructive");

    notifier.abort(prepared.id());
    List<com.zw3rk.bean.ledger.conway.RawTx> aborted = supplier.apply(11);
    assertEquals(2, aborted.size(), "abort makes X immediately RB-eligible again");
    assertArrayEquals(ordered.get(0).rawBody(), aborted.get(0).body(), "original order returns");

    var committed = notifier.forgeFrom(11, List.of(ordered.get(0)), 12).orElseThrow();
    notifier.commit(committed.id());
    assertEquals(1, supplier.apply(12).size(), "commit remains excluded through its deadline");
    assertEquals(
        2,
        supplier.apply(13).size(),
        "the slot-aware production read restores X after deadline without taking the notifier");
    assertEquals(2, mempool.size(), "only certified adoption may remove the reserved tx");
  }

  @Test
  void actualForgeBodySupplierStaysLiveWhileMempoolAndTelemetryAreBlocked() throws Exception {
    byte[] input = filled(32, 0x0D);
    Mempool mempool = fullValidationMempoolWith(input);
    LeiosProducerNotifier notifier =
        new LeiosProducerNotifier(mempool, new LeiosProducerStore(), 1 << 20);
    CountDownLatch releaseMempool = new CountDownLatch(1);
    CountDownLatch mempoolHeld = new CountDownLatch(1);
    Thread mempoolMonitorHolder =
        Thread.ofPlatform()
            .start(
                () -> {
                  synchronized (mempool) {
                    mempoolHeld.countDown();
                    await(releaseMempool);
                  }
                });
    assertTrue(mempoolHeld.await(2, TimeUnit.SECONDS));
    CountDownLatch releaseNotifier = new CountDownLatch(1);
    CountDownLatch notifierHeld = new CountDownLatch(1);
    Thread notifierMonitorHolder =
        Thread.ofPlatform()
            .start(
                () -> {
                  synchronized (notifier) {
                    notifierHeld.countDown();
                    await(releaseNotifier);
                  }
                });
    assertTrue(notifierHeld.await(2, TimeUnit.SECONDS));

    CountDownLatch releaseTelemetry = new CountDownLatch(1);
    CountDownLatch telemetryBlocked = new CountDownLatch(1);
    try (AsyncForgeTelemetry telemetry = new AsyncForgeTelemetry(8)) {
      telemetry.submit(
          () -> {
            telemetryBlocked.countDown();
            await(releaseTelemetry);
          });
      assertTrue(telemetryBlocked.await(2, TimeUnit.SECONDS), "the telemetry drain is blocked");
      AtomicReference<ForgeTelemetrySink> telemetryRef = new AtomicReference<>(telemetry);
      AtomicReference<List<com.zw3rk.bean.ledger.conway.RawTx>> result = new AtomicReference<>();
      LongFunction<List<com.zw3rk.bean.ledger.conway.RawTx>> supplier =
          ProducerWiring.productionForgeBodySupplier(
              mempool,
              new AtomicBoolean(),
              () -> new BlockPacker.Limits(1 << 20, 0, 0),
              () -> Era.CONWAY.protocolMajorLow(),
              null,
              notifier::isTransactionReserved,
              new AtomicReference<>(List.of()),
              telemetryRef);
      Thread forge = Thread.ofPlatform().start(() -> result.set(supplier.apply(123)));

      forge.join(1_000);
      assertFalse(
          forge.isAlive(), "the actual forge supplier takes no mempool/notifier/telemetry monitor");
      assertEquals(1, result.get().size(), "the immutable snapshot still supplies the tx body");

      releaseTelemetry.countDown();
    } finally {
      releaseNotifier.countDown();
      releaseMempool.countDown();
      notifierMonitorHolder.join(2_000);
      mempoolMonitorHolder.join(2_000);
    }
  }

  @Test
  void forgeBodyTelemetryIsQueuedAndNeverRunsInline() {
    List<Runnable> queued = new java.util.ArrayList<>();
    AtomicReference<ForgeTelemetrySink> telemetry = new AtomicReference<>(queued::add);
    Mempool mempool = fullValidationMempoolWith(filled(32, 0x0F));
    LongFunction<List<com.zw3rk.bean.ledger.conway.RawTx>> supplier =
        ProducerWiring.productionForgeBodySupplier(
            mempool,
            new AtomicBoolean(),
            () -> new BlockPacker.Limits(1 << 20, 0, 0),
            () -> Era.CONWAY.protocolMajorLow(),
            null,
            null,
            new AtomicReference<>(List.of()),
            telemetry);

    assertEquals(1, supplier.apply(124).size());
    assertFalse(queued.isEmpty(), "the supplier submits telemetry to the async boundary");
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  void dirtySigmaQuarantinesAdmissionUntilACleanRefoldIsPublished() {
    byte[] input = filled(32, 0x0E);
    HashMap<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(input, 0), UtxoEntry.ofCoin(5_000));
    Mempool mempool = new Mempool(utxo, new ProtocolParams(0, 0), -1, 1 << 20);
    AtomicBoolean sigmaReady = new AtomicBoolean(false);
    mempool.setSigmaDependentStateReady(sigmaReady::get);

    assertTrue(mempool.admit(standaloneTx(input, 5_000)) instanceof Mempool.Rejected);
    assertEquals(0, mempool.forgeSnapshot().size(), "quarantine never stores the candidate");

    sigmaReady.set(true); // a deterministic refold published a clean replacement state
    assertTrue(mempool.admit(standaloneTx(input, 5_000)) instanceof Mempool.Accepted);
    assertEquals(1, mempool.forgeSnapshot().size(), "admission resumes after the clean refold");
  }

  @Test
  void dirtySigmaBlocksForgingWhileCleanStateCallsTheExistingGate() {
    LedgerStateTracker tracker = new LedgerStateTracker();
    AtomicInteger calls = new AtomicInteger();
    java.util.function.BooleanSupplier gated =
        ProducerWiring.composeSigmaReadiness(
            () -> {
              calls.incrementAndGet();
              return true;
            },
            tracker);

    assertTrue(gated.getAsBoolean(), "a clean fold preserves the positive forge path");
    assertEquals(1, calls.get());

    tracker.sigmaFoldCensus().recordDropped("negative regression");
    assertFalse(gated.getAsBoolean(), "a known-divergent σ must never drive leadership");
    assertEquals(1, calls.get(), "the existing forge gate is not consulted while quarantined");
  }

  @Test
  void relaxedMempoolCannotFeedForge() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    byte[] missingInput = filled(32, 0x0B);
    assertTrue(mempool.admit(standaloneTx(missingInput, 5000)) instanceof Mempool.Accepted);
    assertEquals(1, mempool.size(), "the relaxed path still accepts a witness-valid tx");
    java.util.concurrent.atomic.AtomicBoolean warned =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    List<Mempool.Tx> snapshot = ProducerWiring.forgeableMempoolSnapshot(mempool, warned);

    assertTrue(snapshot.isEmpty(), "relaxed snapshot-less mempool contents are not forgeable");
    assertTrue(warned.get(), "the fail-closed fallback is loudly reported");
    assertEquals(1, mempool.size(), "the gate does not silently drain or mutate the mempool");
  }

  @Test
  void utxoOnlyMempoolWithoutPparamsCannotFeedForge() {
    byte[] input = filled(32, 0x0C);
    Mempool mempool = utxoOnlyMempoolWith(input);
    java.util.concurrent.atomic.AtomicBoolean warned =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    List<Mempool.Tx> snapshot = ProducerWiring.forgeableMempoolSnapshot(mempool, warned);

    assertTrue(snapshot.isEmpty(), "UTxO-only validation still lacks pparams and is not forgeable");
    assertTrue(warned.get(), "missing pparams must take the fail-closed path");
    assertEquals(1, mempool.size(), "the fail-closed path leaves the mempool untouched");
  }

  @Test
  void extraBodyBytesForForgeOnlyChargesDijkstraCertificateSegments() {
    assertEquals(
        0,
        ProducerWiring.extraBodyBytesForForge(
            Era.CONWAY.protocolMajorLow(), slot -> Optional.empty(), 42));
    byte[] cert = new byte[] {1, 2, 3, 4};
    assertEquals(
        cert.length + DijkstraBlock.absentPerasCertSegment().length,
        ProducerWiring.extraBodyBytesForForge(
            Era.DIJKSTRA.protocolMajorLow(), slot -> Optional.of(cert), 42));
  }

  @Test
  void liveMaxBlockBodySizeIsZeroWhenPparamsAreUnavailable() {
    assertEquals(0, ProducerWiring.liveMaxBlockBodySize(null));
    assertEquals(0, ProducerWiring.liveMaxBlockBodySize(() -> null));
    assertEquals(0, ProducerWiring.liveMaxBlockBodySize(() -> new byte[] {0x01}));
  }

  @Test
  void protocolMajorSupplierTracksLiveServedPparams() {
    AtomicReference<byte[]> livePparams = new AtomicReference<>(pparamsWithProtocolMajor(11));
    java.util.function.IntSupplier supplier =
        ProducerWiring.forgeProtocolMajorSupplier(
            -1, livePparams::get, 10, new java.util.concurrent.atomic.AtomicBoolean(false));

    assertEquals(11, supplier.getAsInt());
    livePparams.set(pparamsWithProtocolMajor(12));
    assertEquals(12, supplier.getAsInt());
  }

  @Test
  void explicitProtocolMajorOverrideStaysFixedAndIgnoresLivePparams() {
    AtomicReference<byte[]> livePparams = new AtomicReference<>(pparamsWithProtocolMajor(11));
    java.util.function.IntSupplier supplier =
        ProducerWiring.forgeProtocolMajorSupplier(
            99, livePparams::get, 10, new java.util.concurrent.atomic.AtomicBoolean(false));

    assertEquals(99, supplier.getAsInt());
    livePparams.set(pparamsWithProtocolMajor(12));
    assertEquals(99, supplier.getAsInt());
  }

  /**
   * Regression (w49 forge era): a from-genesis boot has no served pparams, so the forge major was
   * the frozen genesis major 11 and bean forged Conway blocks after the governance hard fork to 12
   * (peers: HardForkEnvelopeErrWrongEra). It must follow the live enacted major.
   */
  @Test
  void fromGenesisForgeMajorFollowsGovernanceHardForkToDijkstra() {
    java.util.concurrent.atomic.AtomicLong enacted = new java.util.concurrent.atomic.AtomicLong(11);
    java.util.function.IntSupplier supplier =
        ProducerWiring.forgeProtocolMajorSupplier(
            -1,
            null,
            11,
            new java.util.concurrent.atomic.AtomicBoolean(false),
            enacted::get,
            () -> 11);
    assertEquals(11, supplier.getAsInt()); // negative: before the HF the era stays Conway
    assertEquals(
        com.zw3rk.bean.network.protocols.era.Era.CONWAY,
        com.zw3rk.bean.network.protocols.era.Era.forProtocolMajor(supplier.getAsInt())
            .orElseThrow());
    enacted.set(12); // HardForkInitiation enacted at the epoch-9 boundary
    assertEquals(12, supplier.getAsInt());
    assertEquals(
        com.zw3rk.bean.network.protocols.era.Era.DIJKSTRA,
        com.zw3rk.bean.network.protocols.era.Era.forProtocolMajor(supplier.getAsInt())
            .orElseThrow());
    // the frozen 4-argument supplier (the bug) still says 11
    assertEquals(
        11,
        ProducerWiring.forgeProtocolMajorSupplier(
                -1, null, 11, new java.util.concurrent.atomic.AtomicBoolean(false))
            .getAsInt());
  }

  @Test
  void fromGenesisForgeMajorUsesMempoolDijkstraPinAndSurvivesUnreadableEnactedArray() {
    java.util.function.IntSupplier pinned =
        ProducerWiring.forgeProtocolMajorSupplier(
            -1,
            null,
            11,
            new java.util.concurrent.atomic.AtomicBoolean(false),
            () -> {
              throw new IllegalStateException("unreadable");
            },
            () -> 12);
    assertEquals(12, pinned.getAsInt());
    java.util.function.IntSupplier unknown =
        ProducerWiring.forgeProtocolMajorSupplier(
            -1,
            null,
            11,
            new java.util.concurrent.atomic.AtomicBoolean(false),
            () -> {
              throw new IllegalStateException("unreadable");
            },
            () -> 11);
    assertEquals(11, unknown.getAsInt());
  }

  @Test
  void overrideAndServedPparamsIgnoreTheFromGenesisEnactedSource() {
    assertEquals(
        99,
        ProducerWiring.forgeProtocolMajorSupplier(
                99,
                null,
                11,
                new java.util.concurrent.atomic.AtomicBoolean(false),
                () -> 12,
                () -> 12)
            .getAsInt());
    assertEquals(
        11,
        ProducerWiring.forgeProtocolMajorSupplier(
                -1,
                () -> pparamsWithProtocolMajor(11),
                11,
                new java.util.concurrent.atomic.AtomicBoolean(false),
                () -> 12,
                () -> 12)
            .getAsInt());
  }

  /**
   * Wiring level (w49 forge era 2): with {@code --protocol-major 12} the stamp supplier is the
   * override and ignores the live sources, so the era decision must read the LEDGER sources
   * instead: follower enacted major and mempool pin, never the override or startup major.
   */
  @Test
  void ledgerMajorForForgeEraIgnoresOverrideAndFollowsLedgerSources() {
    java.util.concurrent.atomic.AtomicLong enacted = new java.util.concurrent.atomic.AtomicLong(11);
    java.util.function.IntSupplier stamp =
        ProducerWiring.forgeProtocolMajorSupplier(
            12, null, 11, new java.util.concurrent.atomic.AtomicBoolean(false), enacted::get, null);
    assertEquals(12, stamp.getAsInt()); // the override bypasses the from-genesis supplier
    java.util.function.IntSupplier ledger =
        ProducerWiring.ledgerMajorForForgeEra(enacted::get, null);
    assertEquals(11, ledger.getAsInt()); // override 12 is not a ledger fact
    enacted.set(12);
    assertEquals(12, ledger.getAsInt());
    assertEquals(0, ProducerWiring.ledgerMajorForForgeEra(null, null).getAsInt());
    assertEquals(
        0,
        ProducerWiring.ledgerMajorForForgeEra(
                () -> {
                  throw new IllegalStateException("unreadable");
                },
                null)
            .getAsInt());
  }

  private static Mempool.Tx mempoolTx(int id, byte[] body, byte[] witnessSet) {
    return new Mempool.Tx(
        new Transaction(new byte[] {(byte) id}, List.of(), List.of(), 0),
        new WitnessSet(List.of()),
        body,
        witnessSet,
        null,
        new byte[] {(byte) id},
        true,
        body.length + witnessSet.length);
  }

  private static Mempool fullValidationMempoolWith(byte[]... inputIds) {
    java.util.Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] inputId : inputIds) {
      tip.put(new Transaction.Input(inputId, 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] inputId : inputIds) {
      assertTrue(mempool.add(Mempool.Tx.decode(standaloneTx(inputId, 5000))));
    }
    return mempool;
  }

  private static Mempool utxoOnlyMempoolWith(byte[] inputId) {
    java.util.Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(new Transaction.Input(inputId, 0), UtxoEntry.ofCoin(5000));
    Mempool mempool = new Mempool(tip, null, -1, 1 << 20);
    assertTrue(mempool.add(Mempool.Tx.decode(standaloneTx(inputId, 5000))));
    return mempool;
  }

  private static byte[] standaloneTx(byte[] inputId, long coin) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] uintItem(long value) {
    return new CborWriter().writeUInt(value).toByteArray();
  }

  private static byte[] bytesItem(int length) {
    return new CborWriter().writeBytes(new byte[length]).toByteArray();
  }

  private static byte[] emptyWitness() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  private static byte[] pparamsWithProtocolMajor(long major) {
    CborWriter w = new CborWriter().writeArrayHeader(13);
    for (int i = 0; i < 12; i++) {
      w.writeUInt(0);
    }
    return w.writeArrayHeader(2).writeUInt(major).writeUInt(0).toByteArray();
  }

  @org.junit.jupiter.api.Test
  void ebOverflowShareIsTheDisjointRemainderInMempoolOrder() {
    // WP6 packing seam (NodeKernel.hs:885-931 at e013c2003): body = take rbCap, EB = the DISJOINT
    // overflow of the SAME snapshot in mempool order.
    java.util.Map<Transaction.Input, UtxoEntry> tip = new java.util.HashMap<>();
    byte[][] inputs = new byte[4][];
    java.util.List<Mempool.Tx> snapshot = new java.util.ArrayList<>();
    for (int i = 0; i < 4; i++) {
      inputs[i] = new byte[32];
      java.util.Arrays.fill(inputs[i], (byte) (0x10 + i));
      tip.put(new Transaction.Input(inputs[i], 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (int i = 0; i < 4; i++) {
      org.junit.jupiter.api.Assertions.assertTrue(
          mempool.add(Mempool.Tx.decode(standaloneTx(inputs[i], 5000))));
    }
    snapshot = mempool.snapshot();
    // The body took the first two — the EB share is exactly txs 3 and 4, in order.
    java.util.List<Mempool.Tx> overflow =
        ProducerWiring.ebOverflowShare(snapshot, snapshot.subList(0, 2));
    org.junit.jupiter.api.Assertions.assertEquals(2, overflow.size());
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        snapshot.get(2).transaction().txId(), overflow.get(0).transaction().txId());
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        snapshot.get(3).transaction().txId(), overflow.get(1).transaction().txId());
    // Body took everything ⇒ no overflow; body took nothing ⇒ everything overflows.
    org.junit.jupiter.api.Assertions.assertTrue(
        ProducerWiring.ebOverflowShare(snapshot, snapshot).isEmpty());
    org.junit.jupiter.api.Assertions.assertEquals(
        4, ProducerWiring.ebOverflowShare(snapshot, java.util.List.of()).size());
  }

  @org.junit.jupiter.api.AfterEach
  void resetLeiosPrototypeAfterEach() {
    com.zw3rk.bean.ledger.conway.LeiosPrototype.resetForTesting();
  }

  /** The packer budgets the bytes the forge writes: W42 non-segregated only on armed Dijkstra. */
  @Test
  void bodyFormatForForgeFollowsEraAndLeiosPrototype() {
    com.zw3rk.bean.ledger.conway.LeiosPrototype.resetForTesting();
    assertEquals(BlockPacker.BodyFormat.SEGWIT, ProducerWiring.bodyFormatForForge(10));
    assertEquals(
        BlockPacker.BodyFormat.SEGWIT,
        ProducerWiring.bodyFormatForForge(12),
        "Dijkstra with the prototype not armed writes the segwit body");
    com.zw3rk.bean.ledger.conway.LeiosPrototype.arm(
        com.zw3rk.bean.ledger.conway.LeiosPrototype.W42);
    assertEquals(BlockPacker.BodyFormat.NON_SEGREGATED_W42, ProducerWiring.bodyFormatForForge(12));
    assertEquals(
        BlockPacker.BodyFormat.SEGWIT,
        ProducerWiring.bodyFormatForForge(10),
        "a Conway major stays segwit even when W42 is armed");
  }

  /**
   * WB-11 round-3 nit (both reviewers): the packer budgets the forged era, not the forge stamp.
   * Birth wins shape — a Conway birth stamped 12 still forges the Conway arm — so a stamped-12
   * Conway birth packs segwit with no Leios-cert bytes instead of sizing a W42 non-segregated body.
   */
  @Test
  void forgeEraMajorPrefersTheBirthFloor() {
    Mempool.ForgeValidationState floored =
        new Mempool.ForgeValidationState(
            java.util.Map.of(),
            new ProtocolParams(0, 0),
            null,
            false,
            null,
            false,
            -1,
            null,
            null,
            8,
            null,
            null,
            null,
            null,
            0L,
            null,
            0L,
            -1L,
            null,
            null,
            9);
    assertEquals(
        9,
        ProducerWiring.forgeEraMajor(12, floored),
        "a Conway birth stamped 12 forges at the birth floor");
    assertEquals(
        12, ProducerWiring.forgeEraMajor(12, null), "no state: the stamp rules, as before");
    assertEquals(8, ProducerWiring.forgeEraMajor(8, null), "no state: the stamp rules, as before");
    com.zw3rk.bean.ledger.conway.LeiosPrototype.arm(
        com.zw3rk.bean.ledger.conway.LeiosPrototype.W42);
    assertEquals(
        BlockPacker.BodyFormat.SEGWIT,
        ProducerWiring.bodyFormatForForge(ProducerWiring.forgeEraMajor(12, floored)),
        "a stamped-12 Conway birth packs segwit even with W42 armed");
    assertEquals(
        0L,
        ProducerWiring.extraBodyBytesForForge(
            ProducerWiring.forgeEraMajor(12, floored), slot -> java.util.Optional.empty(), 500L),
        "a stamped-12 Conway birth reserves no Leios-cert bytes");
  }

  @Test
  void prevHashHexNeverThrowsAndMarksGenesisChildren() {
    // A genesis child carries a null parent hash (ForgeLoop has no parent tip); the forge seam
    // must emit the locli GenesisHash sentinel, never throw — a throw inside the bookkeeping
    // pass aborts the remaining adoption work and wedges a virgin chain (live incident).
    assertEquals("GenesisHash", ProducerWiring.prevHashHex(null));
    assertEquals("00ff", ProducerWiring.prevHashHex(new byte[] {0x00, (byte) 0xff}));
  }
}
