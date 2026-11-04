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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The G7 producer's nonce maintenance: forging across an epoch boundary must evolve η exactly as a
 * follower would derive it from the same blocks. The forge step + slot source are injected, so the
 * maintenance is exercised without real KES/VRF crypto.
 */
final class BlockProducerTest {

  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final Ratio F = Ratio.of(1, 20);
  private static final long WINDOW = 2; // candidate freezes at slot ≥ 8 each 10-slot epoch
  private static final Clock CLOCK = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC); // unused by stubs

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)), // epoch
        new Nonce(filled(32, 0x02)), // evolving
        new Nonce(filled(32, 0x03)), // candidate
        new Nonce(filled(32, 0x04)), // lab
        new Nonce(filled(32, 0x05))); // lastEpochBlock
  }

  // Deterministic forged-block inputs for a slot: vrf output keyed by slot; prev-hash = the prior
  // forged slot's hash (empty for the first), so the chain is linked the way the fold expects.
  private static byte[] vrfFor(long slot) {
    return filled(64, (int) slot);
  }

  private static byte[] prevFor(long slot, long firstSlot) {
    return slot == firstSlot ? new byte[0] : filled(32, (int) (slot - 1));
  }

  @Test
  void maintainsNoncesAcrossAnEpochBoundaryWhileForging() {
    long[] currentSlot = {0};
    // A forge that always "leads": returns a Forged at the current slot with deterministic inputs.
    BlockProducer.ForgeFn forge =
        (clock, epochNonce, sigma, f) -> {
          long s = currentSlot[0];
          return Optional.of(
              new ForgeLoop.Forged(
                  s,
                  s,
                  filled(32, (int) s),
                  new byte[] {1},
                  new byte[] {2},
                  vrfFor(s),
                  prevFor(s, 5)));
        };
    BlockProducer producer =
        new BlockProducer(
            forge,
            clock -> currentSlot[0],
            TEN_SLOT_EPOCHS,
            WINDOW,
            F,
            seed(),
            0L,
            epoch -> Ratio.of(1, 1)); // always enough stake to lead (the stub forge ignores it)

    // Reference: fold the SAME blocks through PraosNonces directly (tick at the boundary,
    // applyBlock).
    PraosNonces ref = seed();
    long refEpoch = 0;

    for (long s :
        new long[] {5, 7, 8, 15}) { // epoch 0: 5,7,8 (8 in the freeze window); epoch 1: 15
      currentSlot[0] = s;
      producer.produce(CLOCK);

      while (refEpoch < TEN_SLOT_EPOCHS.epochOf(s)) {
        ref = ref.tickEpoch();
        refEpoch++;
      }
      byte[] prev = prevFor(s, 5);
      Nonce lab = prev.length == 0 ? Nonce.NEUTRAL : new Nonce(prev);
      ref = ref.applyBlock(vrfFor(s), lab, s, TEN_SLOT_EPOCHS.firstSlotOf(refEpoch + 1), WINDOW);
    }

    assertEquals(1L, producer.currentEpoch(), "the producer crossed into epoch 1");
    assertArrayEquals(
        ref.epoch().value(),
        producer.nonces().epoch().value(),
        "the maintained epoch nonce η equals a follower's fold of the same forged blocks");
    assertArrayEquals(
        ref.candidate().value(),
        producer.nonces().candidate().value(),
        "the candidate (frozen at the stability window) matches");
    assertArrayEquals(ref.evolving().value(), producer.nonces().evolving().value());
  }

  @Test
  void externalModeForgesWithTheFollowsEpochNonceAndSkipsWhenItIsAbsent() {
    // The G7 correctness fix: with a FollowEpochNonce source (the live follow η), the producer
    // forges
    // with the network's η — not a self-evolved one — and skips a slot whose epoch the follow has
    // not reached yet (avoiding a stale-η block the network would reject).
    long[] currentSlot = {0};
    byte[][] etaSeenByForge = {null};
    BlockProducer.ForgeFn forge =
        (clock, epochNonce, sigma, f) -> {
          etaSeenByForge[0] = epochNonce;
          long s = currentSlot[0];
          return Optional.of(
              new ForgeLoop.Forged(
                  s, s, filled(32, 1), new byte[] {1}, new byte[] {2}, filled(64, 1), new byte[0]));
        };
    byte[] followEta = filled(32, 0xAB);
    BlockProducer.FollowEpochNonce follow = epoch -> epoch == 1L ? followEta : null; // follow at e1
    BlockProducer producer =
        new BlockProducer(
            forge,
            clock -> currentSlot[0],
            TEN_SLOT_EPOCHS,
            WINDOW,
            F,
            seed(),
            0L,
            epoch -> Ratio.of(1, 1),
            follow);

    currentSlot[0] = 5; // epoch 0 — the follow has no η for it
    assertEquals(
        Optional.empty(),
        producer.produce(CLOCK),
        "skips a slot whose epoch the follow has not reached (no stale-η forge)");

    currentSlot[0] = 15; // epoch 1 — the follow has η
    assertEquals(15L, producer.produce(CLOCK).orElseThrow().slot());
    assertArrayEquals(
        followEta,
        etaSeenByForge[0],
        "forges with the follow's epoch nonce (the network's η), not a self-evolved one");
  }

  @Test
  void zeroStakeRequiresConfirmedMembershipAndFOne() {
    int[] forgeCalls = {0};
    BlockProducer.ForgeFn forge =
        (clock, eta, sigma, f) -> {
          forgeCalls[0]++;
          return Optional.of(
              new ForgeLoop.Forged(
                  5, 5, filled(32, 1), new byte[] {1}, new byte[] {2}, filled(64, 1), new byte[0]));
        };
    BlockProducer producer =
        new BlockProducer(
            forge, clock -> 5, TEN_SLOT_EPOCHS, WINDOW, Ratio.ONE, seed(), 0L, epoch -> Ratio.ZERO);

    assertTrue(
        producer.produce(CLOCK).isEmpty(), "default fail-closed guard treats zero as absent");
    assertEquals(0, forgeCalls[0], "absent or unavailable zero stake never reaches the forge");

    producer.setZeroStakeMemberForEpoch(epoch -> epoch == 0);
    assertTrue(producer.produce(CLOCK).isPresent(), "confirmed zero-stake member may lead at f=1");
    assertEquals(1, forgeCalls[0]);

    long[] lowerFCalls = {0};
    BlockProducer belowOne =
        new BlockProducer(
            (clock, eta, sigma, f) -> {
              lowerFCalls[0]++;
              return Optional.empty();
            },
            clock -> 5,
            TEN_SLOT_EPOCHS,
            WINDOW,
            F,
            seed(),
            0L,
            epoch -> Ratio.ZERO);
    belowOne.setZeroStakeMemberForEpoch(epoch -> true);
    assertTrue(belowOne.produce(CLOCK).isEmpty(), "zero stake still cannot lead when f<1");
    assertEquals(0, lowerFCalls[0]);
  }
}
