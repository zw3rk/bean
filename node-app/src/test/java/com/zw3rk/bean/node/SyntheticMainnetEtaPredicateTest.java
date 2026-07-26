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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * <b>Offline synthesis of the HE-E5 mainnet header-enforce accept predicate</b> — the "synthesize
 * the soak first" companion (CLAUDE.md §"Synthesize soaks") to {@link
 * SyntheticMainnetEnforceSoakIT}.
 *
 * <p>The full production {@link HeaderMonitor} in enforce mode cannot be driven with synthetic
 * headers: {@code check} verifies real KES/VRF/opcert crypto, so a fabricated header simply throws.
 * That crypto is the <em>non-synthesizable</em> residue that {@link SyntheticMainnetEnforceSoakIT}
 * covers over a real mainnet ImmutableDB (operator-gated). What <em>is</em> synthesizable — and
 * what actually flips headers 100 % at a boundary (the G1 class) — is the <b>epoch-nonce
 * evolution</b>: the {@link PraosNonces} fold, the idempotency guard, and the epoch-boundary tick.
 * This test drives the <b>real production {@code PraosNonces} math</b> at <b>mainnet parameters</b>
 * (f = 1/20, 432000-slot Shelley epochs, k = 2160, the 208-Byron-epoch prefix) over chains whose
 * resulting η is <b>known by construction</b>, and asserts the accept predicate the enforce soak
 * rests on.
 *
 * <p>The two engines below fold through the identical production {@code PraosNonces} primitive;
 * they differ only in the one variable HE-E5 must pin — <b>rollback handling</b>:
 *
 * <ul>
 *   <li>{@link ForwardOnlyEta} mirrors {@link HeaderMonitor} exactly: a forward-only {@code
 *       lastFoldedSlot} guard ({@code HeaderMonitor.java:290}) and <b>no rollback</b> (the monitor
 *       has no {@code rollbackTo}). This is the #198 same-class exposure the RCA flags for the
 *       single-peer/snapshot header path ({@code
 *       lode/reports/2026-07-18-leios-ep17-eta-divergence-rca.md} §"Same-class exposure").
 *   <li>{@link RollbackCorrectEta} keeps the bounded undo-log that fixed #198 for the producer's
 *       {@code FromGenesisEpochNonce} / {@code GenesisVrfReplay.State} — capture-before-apply,
 *       restore-on-rollback — so a branch switch unwinds the losing fold.
 * </ul>
 *
 * <p><b>Findings (asserted below):</b>
 *
 * <ol>
 *   <li>Duplicate and out-of-order re-delivery of canonical headers is <b>η-idempotent</b> under
 *       the forward-only guard — the accept side. A live follower re-feeds blocks (catch-up↔live
 *       overlap, batch re-fetch); the guard must neutralise it so η stays byte-identical to the
 *       straight-line fold, and every later VRF-cert check therefore uses the same η the network
 *       does ⇒ 0 false-rejects. Holds at mainnet k = 2160.
 *   <li>A <b>candidate-window reorg with a divergent sibling branch corrupts the next epoch's η
 *       under the forward-only guard</b> — the #198 mechanism, reproduced at mainnet parameters.
 *       This is the REAL FINDING: on mainnet the corrupted η would false-reject <b>every</b>
 *       enforce-mode header from the next boundary (a boundary-exact wipeout), so {@link
 *       HeaderMonitor} needs the {@code GenesisVrfReplay.State} undo-log ported (or mainnet header
 *       enforce must run only on the rollback-correct multi-peer {@code PeerHeaderValidator} path)
 *       <b>before HE-E6</b>. The undo-log engine, folding the same reorg, keeps η correct.
 * </ol>
 */
final class SyntheticMainnetEtaPredicateTest {

  private static final long MAINNET_MAGIC = 764_824_073L;
  private static final long K = HeaderMonitor.securityParam(MAINNET_MAGIC); // 2160
  private static final long RSW = HeaderMonitor.randomnessStabilisationWindow(K); // 80·k = 172800
  private static final EpochSchedule EPOCHS = EpochSchedule.forMagic(MAINNET_MAGIC);

  // A Shelley+ (Praos) epoch well past mainnet's Byron prefix, so the schedule's non-uniform
  // slot↔epoch mapping is exercised exactly as the follow path sees it.
  private static final long START_EPOCH = 210;
  private static final long EPOCH_LEN = 432_000;

  @Test
  void mainnetScheduleAndStabilisationWindowByConstruction() {
    // k, the stabilisation window (⌈4k/f⌉ = 80k with f = 1/20), and the active-slot coefficient are
    // the mainnet constants HeaderMonitor is seeded with; wrong values would mis-place the
    // candidate
    // freeze and diverge η a boundary later.
    assertEquals(2160, K, "mainnet security parameter k");
    assertEquals(172_800, RSW, "mainnet randomness-stabilisation window ⌈4k/f⌉ = 80k");
    assertEquals(1, HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF.numerator().intValueExact());
    assertEquals(20, HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF.denominator().intValueExact());

    // The Byron-prefix schedule: 208 Byron epochs, then 432000-slot Shelley epochs from slot
    // 4492800 = epoch 208 (the mainnet Shelley hard-fork anchor).
    assertTrue(EPOCHS.hasByronPrefix(), "mainnet has a Byron prefix");
    assertEquals(208, EPOCHS.epochOf(4_492_800), "Shelley starts at epoch 208 (slot 4492800)");
    assertEquals(4_492_800, EPOCHS.firstSlotOf(208), "firstSlotOf inverts epochOf at the boundary");
    assertEquals(207, EPOCHS.epochOf(4_492_800 - 1), "the last Byron slot is epoch 207");
    assertEquals(
        START_EPOCH, EPOCHS.epochOf(firstSlot(START_EPOCH)), "a Shelley+ slot maps to its epoch");
    assertEquals(
        firstSlot(START_EPOCH) + EPOCH_LEN,
        firstSlot(START_EPOCH + 1),
        "Shelley epochs are 432000 slots");
  }

  @Test
  void duplicateAndOutOfOrderRedeliveryIsEtaIdempotentAcrossMainnetBoundaries() {
    // A canonical chain of ~5 headers/epoch crossing 4 mainnet epoch boundaries (210→214).
    List<Hdr> canonical = canonicalChain(START_EPOCH, 4, 5);

    // Ground truth: the straight-line fold, no re-delivery.
    ForwardOnlyEta clean = seededEngine();
    for (Hdr h : canonical) {
      clean.apply(h);
    }

    // The same chain with the adversarial live-delivery patterns a real follower produces:
    //  (a) duplicate re-delivery (re-feed the same header),
    //  (b) out-of-order re-delivery (re-feed an already-folded earlier header).
    // The forward-only guard (slot ≤ lastFoldedSlot) must drop every one, leaving η untouched.
    ForwardOnlyEta injected = seededEngine();
    Hdr previous = null;
    int dupes = 0;
    for (Hdr h : canonical) {
      injected.apply(h);
      injected.apply(h); // (a) duplicate — dropped (slot == lastFoldedSlot)
      dupes++;
      if (previous != null) {
        injected.apply(previous); // (b) out-of-order — dropped (slot < lastFoldedSlot)
        dupes++;
      }
      previous = h;
    }

    assertTrue(dupes > 0, "exercised the duplicate/out-of-order idempotency guard");
    assertTrue(clean.currentEpoch >= START_EPOCH + 3, "crossed ≥3 mainnet epoch boundaries");
    assertEquals(clean.currentEpoch, injected.currentEpoch, "both engines end in the same epoch");
    assertNoncesEqual(
        clean.nonces,
        injected.nonces,
        "duplicate + out-of-order re-delivery must leave η byte-identical (G1 idempotency)");
  }

  @Test
  void candidateWindowReorgCorruptsEtaUnderForwardOnlyGuardButNotUnderUndoLog() {
    // The candidate nonce — which freezes ⌈4k/f⌉ before the boundary and then becomes the NEXT
    // epoch's η — only absorbs VRF from blocks BEFORE the freeze slot. So the #198 reorg must land
    // inside that pre-freeze window to corrupt η(next); a reorg after the freeze is harmless (the
    // candidate is already fixed). Place the fork entirely before the freeze.
    long freeze = firstSlot(START_EPOCH + 1) - RSW; // 5616000: candidate freezes here
    // Common prefix in epoch 210; anchor A is the last common block; the losing branch L and the
    // winning suffix W share the slots (A, tip] but carry different VRF/prev-hash — the #198 shape.
    long a = 5_500_000; // < freeze
    List<Hdr> prefix = new ArrayList<>();
    prefix.add(hdr(firstSlot(START_EPOCH) + 40_000, 1));
    prefix.add(hdr(firstSlot(START_EPOCH) + 100_000, 2));
    prefix.add(hdr(a, 3)); // A — the fork point

    // Overlapping slots, distinct content, ALL before the freeze. The losing tip is the highest L
    // slot; the winning suffix diverges over the same slots and then folds one block past the
    // freeze
    // so the candidate freezes with W's evolved value (nextEpochNonce() then final).
    long[] forkSlots = {a + 40_000, a + 80_000, a + 110_000}; // 5540000,5580000,5610000 (< freeze)
    List<Hdr> losing = new ArrayList<>();
    List<Hdr> winning = new ArrayList<>();
    for (int i = 0; i < forkSlots.length; i++) {
      losing.add(hdr(forkSlots[i], 100 + i)); // L: content 100,101,102
      winning.add(hdr(forkSlots[i], 200 + i)); // W: content 200,201,202 — different fold
    }
    winning.add(hdr(freeze + 4_000, 210)); // ≥ freeze → freezes the candidate with W's fold

    // Ground truth η(next): the winning chain folded straight-line (prefix ++ W), no losing branch.
    ForwardOnlyEta truth = seededEngine();
    for (Hdr h : prefix) {
      truth.apply(h);
    }
    for (Hdr h : winning) {
      truth.apply(h);
    }
    byte[] etaNextTruth = truth.nonces.nextEpochNonce().value();

    // The live reorg sequence a follower produces: fold prefix, fold the losing branch (seen
    // first), roll back to A, then fold the winning branch.
    ForwardOnlyEta forwardOnly = seededEngine();
    RollbackCorrectEta undoLog = seededEngine2();
    for (Hdr h : prefix) {
      forwardOnly.apply(h);
      undoLog.apply(h);
    }
    for (Hdr h : losing) {
      forwardOnly.apply(h);
      undoLog.apply(h);
    }
    forwardOnly.rollbackTo(a); // HeaderMonitor: NO-OP (no rollbackTo) — the losing fold stays
    undoLog.rollbackTo(a); // undo-log: restores the state as of A — the losing fold is unwound
    for (Hdr h : winning) {
      forwardOnly.apply(h); // slots ≤ losing tip are DROPPED by the guard ⇒ W lost in that range
      undoLog.apply(h); // re-applies W cleanly onto the restored state
    }

    byte[] etaNextForwardOnly = forwardOnly.nonces.nextEpochNonce().value();
    byte[] etaNextUndoLog = undoLog.nonces.nextEpochNonce().value();

    // THE FINDING: the forward-only guard (HeaderMonitor) yields the WRONG next-epoch η — on
    // mainnet this false-rejects every enforce-mode header from the next boundary.
    assertFalse(
        Arrays.equals(etaNextTruth, etaNextForwardOnly),
        "FINDING: HeaderMonitor's forward-only guard corrupts η(next) under a candidate-window"
            + " reorg (the #198 class) — this WOULD false-reject the canonical chain a boundary"
            + " later in enforce mode; the undo-log must be ported before HE-E6");
    // THE FIX: the #198 undo-log (GenesisVrfReplay.State pattern) keeps η(next) correct.
    assertTrue(
        Arrays.equals(etaNextTruth, etaNextUndoLog),
        "the rollback-correct undo-log reproduces the winning chain's η(next) exactly");

    System.out.printf(
        "[mainnet-eta] candidate-window reorg @ mainnet params (k=%d, RSW=%d): forward-only guard "
            + "η(next)=CORRUPT, undo-log η(next)=CORRECT — HeaderMonitor needs the #198 undo-log "
            + "before HE-E6%n",
        K, RSW);
  }

  // ---- construction helpers (known-answer synthetic mainnet-shaped chain) -----------------------

  private static long firstSlot(long epoch) {
    return EPOCHS.firstSlotOf(epoch);
  }

  /** A canonical chain of {@code blocksPerEpoch} headers across {@code boundaries} epochs. */
  private static List<Hdr> canonicalChain(long startEpoch, int boundaries, int blocksPerEpoch) {
    List<Hdr> chain = new ArrayList<>();
    int content = 1;
    for (int e = 0; e <= boundaries; e++) {
      long base = firstSlot(startEpoch + e);
      long step = EPOCH_LEN / (blocksPerEpoch + 1);
      for (int b = 1; b <= blocksPerEpoch; b++) {
        chain.add(hdr(base + b * step, content++));
      }
    }
    return chain;
  }

  private static Hdr hdr(long slot, int content) {
    return new Hdr(slot, bytes32((byte) 0xA0, content), bytes32((byte) 0xB0, content));
  }

  private static byte[] bytes32(byte tag, int content) {
    byte[] b = new byte[32];
    Arrays.fill(b, tag);
    b[0] = (byte) content;
    b[1] = (byte) (content >> 8);
    return b;
  }

  private static ForwardOnlyEta seededEngine() {
    return new ForwardOnlyEta(seed(), START_EPOCH);
  }

  private static RollbackCorrectEta seededEngine2() {
    return new RollbackCorrectEta(seed(), START_EPOCH);
  }

  /**
   * A fixed epoch-start seed: at an epoch start candidate tracks evolving, so both are the same
   * value; lab/lastEpochBlock/epoch are arbitrary fixed nonces. The synthetic η is defined relative
   * to this seed, so any fixed seed is a valid ground truth.
   */
  private static PraosNonces seed() {
    Nonce n0 = new Nonce(bytes32((byte) 0x11, 1));
    return new PraosNonces(
        new Nonce(bytes32((byte) 0x22, 2)), // epoch (unused by candidate evolution)
        n0, // evolving
        n0, // candidate (== evolving at epoch start)
        new Nonce(bytes32((byte) 0x33, 3)), // lab
        new Nonce(bytes32((byte) 0x44, 4))); // lastEpochBlock
  }

  private static void assertNoncesEqual(PraosNonces a, PraosNonces b, String msg) {
    assertTrue(Arrays.equals(a.epoch().value(), b.epoch().value()), msg + " [epoch]");
    assertTrue(Arrays.equals(a.evolving().value(), b.evolving().value()), msg + " [evolving]");
    assertTrue(Arrays.equals(a.candidate().value(), b.candidate().value()), msg + " [candidate]");
    assertTrue(Arrays.equals(a.lab().value(), b.lab().value()), msg + " [lab]");
    assertTrue(
        Arrays.equals(a.lastEpochBlock().value(), b.lastEpochBlock().value()),
        msg + " [lastEpochBlock]");
  }

  /**
   * A synthetic header: absolute slot + a VRF output + a prev-hash (all that the nonce fold reads).
   */
  private record Hdr(long slot, byte[] vrfOutput, byte[] prevHash) {}

  /**
   * The nonce fold as {@link HeaderMonitor} does it: tick across boundaries, fold each header's VRF
   * into the evolving/candidate nonce, guarded by a <b>forward-only</b> {@code lastFoldedSlot} —
   * and with a {@code rollbackTo} that is a <b>no-op</b>, exactly as HeaderMonitor has none. Uses
   * the real production {@link PraosNonces} primitive.
   */
  private static final class ForwardOnlyEta {
    PraosNonces nonces;
    long currentEpoch;
    long lastFoldedSlot = Long.MIN_VALUE;

    ForwardOnlyEta(PraosNonces seed, long startEpoch) {
      this.nonces = seed;
      this.currentEpoch = startEpoch;
    }

    void apply(Hdr h) {
      if (h.slot() <= lastFoldedSlot) {
        return; // HeaderMonitor.java:290 — the forward-only idempotency guard
      }
      long epoch = EPOCHS.epochOf(h.slot());
      while (currentEpoch < epoch) {
        nonces = nonces.tickEpoch();
        currentEpoch++;
      }
      Nonce lab = h.prevHash() == null ? Nonce.NEUTRAL : new Nonce(h.prevHash());
      nonces = nonces.applyBlock(h.vrfOutput(), lab, h.slot(), firstSlot(currentEpoch + 1), RSW);
      lastFoldedSlot = h.slot();
    }

    @SuppressWarnings("unused")
    void rollbackTo(long anchorSlot) {
      // HeaderMonitor has no rollbackTo — the losing branch's fold is never unwound (#198).
    }
  }

  /**
   * The same fold made <b>rollback-correct</b> with the bounded undo-log that fixed #198 for the
   * producer (the {@code GenesisVrfReplay.State} pattern): capture the state before applying each
   * block, and on a rollback restore the state as of the anchor before re-applying the winner.
   */
  private static final class RollbackCorrectEta {
    PraosNonces nonces;
    long currentEpoch;
    long lastFoldedSlot = Long.MIN_VALUE;
    private final Deque<Step> undo = new ArrayDeque<>();

    private record Step(long slot, PraosNonces nonces, long epoch) {}

    RollbackCorrectEta(PraosNonces seed, long startEpoch) {
      this.nonces = seed;
      this.currentEpoch = startEpoch;
    }

    void apply(Hdr h) {
      if (h.slot() <= lastFoldedSlot) {
        return;
      }
      undo.push(new Step(h.slot(), nonces, currentEpoch)); // capture BEFORE applying
      long epoch = EPOCHS.epochOf(h.slot());
      while (currentEpoch < epoch) {
        nonces = nonces.tickEpoch();
        currentEpoch++;
      }
      Nonce lab = h.prevHash() == null ? Nonce.NEUTRAL : new Nonce(h.prevHash());
      nonces = nonces.applyBlock(h.vrfOutput(), lab, h.slot(), firstSlot(currentEpoch + 1), RSW);
      lastFoldedSlot = h.slot();
    }

    void rollbackTo(long anchorSlot) {
      Step restore = null;
      while (!undo.isEmpty() && undo.peek().slot() > anchorSlot) {
        restore = undo.pop(); // the earliest state captured above the anchor
      }
      if (restore != null) {
        nonces = restore.nonces();
        currentEpoch = restore.epoch();
      }
      lastFoldedSlot = anchorSlot;
    }
  }
}
