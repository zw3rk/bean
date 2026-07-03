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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.BlockProducer;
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
    java.util.function.LongPredicate skip = s -> s != 7; // "skip slot 7"
    java.util.function.LongPredicate veto = s -> s != 9; // "veto slot 9"
    assertSame(
        veto, ProducerWiring.composeForgeableGate(null, veto), "no skip ⇒ the veto verbatim");
    assertSame(
        skip, ProducerWiring.composeForgeableGate(skip, null), "no veto ⇒ the skip verbatim");
  }

  @Test
  void composeForgeableGate_both_isSkipAndVeto_shortCircuit() {
    // The composed gate forges only when BOTH allow it; a SKIP (single-peer defer) short-circuits
    // so
    // the veto is never consulted (there is nothing to forge on our losing fork).
    java.util.concurrent.atomic.AtomicBoolean vetoConsulted =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    java.util.function.LongPredicate skip = s -> s != 7; // false (skip) only for slot 7
    java.util.function.LongPredicate veto =
        s -> {
          vetoConsulted.set(true);
          return s != 9; // false (veto) only for slot 9
        };
    java.util.function.LongPredicate gate = ProducerWiring.composeForgeableGate(skip, veto);

    // Slot 7: single-peer says SKIP ⇒ gate false, and the veto is NOT consulted (short-circuit).
    vetoConsulted.set(false);
    assertFalse(gate.test(7), "skip ⇒ do not forge");
    assertFalse(vetoConsulted.get(), "a skip must short-circuit before the veto");

    // Slot 9: single-peer allows, veto says SKIP ⇒ gate false (veto consulted).
    vetoConsulted.set(false);
    assertFalse(gate.test(9), "veto ⇒ do not forge");
    assertTrue(vetoConsulted.get(), "the veto is consulted when the single-peer gate allows");

    // Slot 5: both allow ⇒ forge.
    assertTrue(gate.test(5), "both allow ⇒ forge");
  }
}
