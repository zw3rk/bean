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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The 2026-08-24 {@link ForgeLoop#forgeSlot} restructure (DEF-6b follow-up): the forgeable-gate
 * consult — which in ENFORCE mode may block up to {@code forgeLateSpinMillis} (the producer's
 * {@code LateForgeSpinner.awaitForgeableTip}) — must run with the ForgeLoop monitor
 * <b>released</b>, between a synchronized leadership/KES phase (A) and a synchronized
 * re-check/evolve/sign/append phase (C).
 *
 * <p>The red observables against the pre-split (fully {@code synchronized}) forgeSlot:
 *
 * <ul>
 *   <li><b>monitor free during the gate</b> — while a gate blocks inside {@code forgeSlot},
 *       {@link ForgeLoop#warmKesKey} (the only other synchronized entry) must proceed; pre-split it
 *       parked behind the gate's whole spin, so the bounded await here timed out;
 *   <li><b>a veto no longer evolves</b> — KES evolution moved into phase C (needed only before
 *       SIGNING), so a gate-vetoed slot leaves the key untouched; pre-split the key had already
 *       been evolved before the gate was even consulted;
 *   <li><b>the phase-C window re-check</b> — a warm that crosses a KES-period boundary while the
 *       gate waits leaves the key PAST the forge slot's period; the forge must refuse the slot
 *       ({@code KES_EXPIRED}), never sign with a wrong-period key (forward security: the spent
 *       period's material is gone).
 * </ul>
 *
 * <p>All waits are bounded and every latch is released in {@code finally}, so a regression fails
 * fast instead of hanging the suite.
 */
final class ForgeLoopGateConcurrencyTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  private static final Ratio ONE = Ratio.of(1, 1); // f = σ = 1 ⇒ every slot leads
  private static final byte[] NONCE = bytes(4, 32);

  // Generous-but-bounded waits. "Should happen" awaits are long enough never to flake on a loaded
  // box; the PROCEED await is the red/green discriminator (pre-split it can only time out).
  private static final long ENTER_GATE_SECONDS = 30;
  private static final long PROCEED_SECONDS = 10;
  private static final long JOIN_MILLIS = 30_000;

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** A fresh forge loop over an empty ChainDB with deterministic pool keys (Conway major 10). */
  private static ForgeLoop freshLoop(Path dir) throws IOException {
    Files.createDirectories(dir);
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 10, 0);
  }

  /** Await a latch inside a gate lambda (whose signature cannot throw), failing loudly. */
  private static void awaitInGate(CountDownLatch latch, String what) {
    try {
      if (!latch.await(ENTER_GATE_SECONDS, TimeUnit.SECONDS)) {
        throw new AssertionError("latch never released: " + what);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted awaiting: " + what, e);
    }
  }

  /**
   * (−) THE red observable of the split: while the forgeable gate blocks inside {@code
   * forgeSlot}, {@code warmKesKey} must complete — the ForgeLoop monitor is not held across the
   * gate consult.
   * Pre-split, {@code forgeSlot} was synchronized end-to-end and the warm parked behind the gate's
   * whole spin, so the bounded await below timed out. Releasing the gate must then yield the SAME
   * outcome as a never-blocked run: byte-identical forged block, appended as the tip.
   */
  @Test
  void warmKesKeyProceedsWhileTheForgeableGateBlocks(@TempDir Path dir) throws Exception {
    ForgeLoop loop = freshLoop(dir.resolve("loop"));
    CountDownLatch gateEntered = new CountDownLatch(1);
    CountDownLatch gateRelease = new CountDownLatch(1);
    loop.setForgeableGate(
        (slot, tip) -> {
          gateEntered.countDown();
          awaitInGate(gateRelease, "the test releases the gate in finally");
          return ForgeLoop.Verdict.forgeOn(tip);
        });

    AtomicReference<Optional<ForgeLoop.Forged>> result = new AtomicReference<>(Optional.empty());
    Thread forger =
        new Thread(() -> result.set(loop.forgeSlot(100, NONCE, ONE, ONE)), "gate-blocked-forger");
    CountDownLatch warmDone = new CountDownLatch(1);
    Thread warmer =
        new Thread(
            () -> {
              // Same wall slot as the forge — period 0, so the warm evolves nothing: it is a pure
              // "can another synchronized entry acquire the monitor right now?" probe.
              loop.warmKesKey(100);
              warmDone.countDown();
            },
            "kes-warmer");
    try {
      forger.start();
      assertTrue(
          gateEntered.await(ENTER_GATE_SECONDS, TimeUnit.SECONDS),
          "forgeSlot reached the forgeable gate");
      warmer.start();
      assertTrue(
          warmDone.await(PROCEED_SECONDS, TimeUnit.SECONDS),
          "warmKesKey must proceed while the gate blocks — forgeSlot must not hold the ForgeLoop"
              + " monitor across the forgeable-gate consult");
    } finally {
      gateRelease.countDown(); // unblock the forge whatever was asserted above
      forger.join(JOIN_MILLIS);
      warmer.join(JOIN_MILLIS);
    }
    assertFalse(forger.isAlive(), "the forge completed once the gate released");
    assertFalse(warmer.isAlive(), "the warm completed");

    // Same outcome as an unblocked run: identical deterministic keys + inputs over an identical
    // (empty) chain forge byte-identical blocks.
    ForgeLoop.Forged viaBlockedGate = result.get().orElseThrow();
    ForgeLoop.Forged unblocked =
        freshLoop(dir.resolve("control")).forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    assertEquals(unblocked.blockNo(), viaBlockedGate.blockNo(), "same chain position");
    assertEquals(unblocked.slot(), viaBlockedGate.slot(), "same slot");
    assertArrayEquals(unblocked.header(), viaBlockedGate.header(), "byte-identical header");
    assertArrayEquals(unblocked.block(), viaBlockedGate.block(), "byte-identical block");
    assertArrayEquals(
        viaBlockedGate.hash(),
        loop.chainDb().tip().orElseThrow().hash(),
        "the forged block was appended as the tip");
    assertEquals(
        ForgeLoop.OutcomeReason.FORGED,
        loop.lastDecision().reason(),
        "the decision bookkeeping matches an unblocked forge");
  }

  /**
   * (−) The evolveTo move: KES evolution is needed only before SIGNING, so it runs in phase C —
   * after the gate. A gate-vetoed slot therefore leaves the key exactly where it was. Pre-split,
   * forgeSlot evolved BEFORE consulting the gate, so a veto in a later period had already advanced
   * the key (this read kesKeyPeriod = 2).
   */
  @Test
  void aGateVetoDoesNotEvolveTheKesKey(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    loop.setForgeableGate((slot, tip) -> ForgeLoop.Verdict.skip());
    long slot = 2 * SLOTS_PER_KES_PERIOD + 5; // relative KES period 2
    assertTrue(loop.forgeSlot(slot, NONCE, ONE, ONE).isEmpty(), "the gate vetoes the slot");
    assertEquals(
        ForgeLoop.OutcomeReason.FORGE_VETO,
        loop.lastDecision().reason(),
        "the veto outcome is unchanged");
    assertEquals(0, loop.kesKeyPeriod(), "a vetoed slot leaves the KES key un-evolved");
    assertEquals(0L, loop.kesEvolutions(), "zero forward steps were spent on the veto");
    assertTrue(loop.chainDb().tip().isEmpty(), "no block appended");
  }

  /**
   * (+) The companion guardrail to the evolveTo move: on the FORGE path evolution still happens —
   * in phase C, after the gate and before signing — so the header is signed at exactly the slot's
   * period and verifies.
   */
  @Test
  void aForgedSlotStillEvolvesToItsPeriodBeforeSigning(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    long slot = 2 * SLOTS_PER_KES_PERIOD + 5; // relative KES period 2
    ForgeLoop.Forged forged = loop.forgeSlot(slot, NONCE, ONE, ONE).orElseThrow();
    assertEquals(2, loop.kesKeyPeriod(), "evolved to the slot's period before signing");
    assertEquals(2L, loop.kesEvolutions(), "exactly two forward steps, spent on the forge path");
    assertTrue(
        HeaderValidator.verify(forged.header(), NONCE, ONE, ONE, SLOTS_PER_KES_PERIOD),
        "the forged header verifies — the KES signature is bound to the slot's period");
  }

  /**
   * (−) The phase-C window RE-check: the gate wait now admits {@code warmKesKey}, and a warm that
   * crosses a KES-period boundary (wall clock already in period 1 while the gated forge targets
   * period 0) evolves the key PAST the forge slot's period. Signing anyway would stamp a
   * wrong-period signature the network rejects — and forward security forbids re-deriving the
   * spent period-0 key. The forge must refuse the slot with the same {@code KES_EXPIRED} outcome
   * the phase-A window check produces, leaving the chain untouched.
   */
  @Test
  void aWarmPastTheForgeSlotsPeriodDuringTheGateIsRefusedNotMisSigned(@TempDir Path dir)
      throws Exception {
    ForgeLoop loop = freshLoop(dir);
    CountDownLatch gateEntered = new CountDownLatch(1);
    CountDownLatch gateRelease = new CountDownLatch(1);
    loop.setForgeableGate(
        (slot, tip) -> {
          gateEntered.countDown();
          awaitInGate(gateRelease, "the test releases the gate in finally");
          return ForgeLoop.Verdict.forgeOn(tip);
        });

    AtomicReference<Optional<ForgeLoop.Forged>> result = new AtomicReference<>(Optional.empty());
    Thread forger =
        new Thread(() -> result.set(loop.forgeSlot(100, NONCE, ONE, ONE)), "period0-forger");
    CountDownLatch warmDone = new CountDownLatch(1);
    Thread warmer =
        new Thread(
            () -> {
              loop.warmKesKey(SLOTS_PER_KES_PERIOD + 700); // wall clock in period 1
              warmDone.countDown();
            },
            "boundary-warmer");
    try {
      forger.start();
      assertTrue(
          gateEntered.await(ENTER_GATE_SECONDS, TimeUnit.SECONDS),
          "forgeSlot reached the forgeable gate");
      warmer.start();
      assertTrue(
          warmDone.await(PROCEED_SECONDS, TimeUnit.SECONDS),
          "the boundary-crossing warm proceeds during the gate wait (the split)");
      assertEquals(1, loop.kesKeyPeriod(), "the warm evolved the key to period 1");
    } finally {
      gateRelease.countDown();
      forger.join(JOIN_MILLIS);
      warmer.join(JOIN_MILLIS);
    }
    assertFalse(forger.isAlive(), "the forge completed once the gate released");

    assertTrue(
        result.get().isEmpty(),
        "a slot whose KES period was spent during the gate wait is refused, never signed with a"
            + " wrong-period key");
    assertEquals(
        ForgeLoop.OutcomeReason.KES_EXPIRED,
        loop.lastDecision().reason(),
        "refused with the same outcome the phase-A window check produces");
    assertEquals(
        1, loop.kesKeyPeriod(), "the key stands at the warmed period — never stepped back");
    assertTrue(loop.chainDb().tip().isEmpty(), "the chain is untouched");
  }
}
