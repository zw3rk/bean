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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.LiveEpochNonce;
import com.zw3rk.bean.node.forge.BlockProducer;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * FOLLOW-6 — a producer must not forfeit the first leader slot(s) of every epoch.
 *
 * <p>The multi-peer follow publishes the selected chain's η to {@link LiveEpochNonce} only on the
 * <b>adoption</b> of a block in that epoch. At an epoch boundary no E+1 block is adopted yet (bean
 * itself may lead the first slot), so {@code forEpoch(E+1)} returned {@code null} and the producer
 * skipped the slot with {@code NO_ETA} — forfeiting roughly {@code 20·f·σ} leader slots per epoch —
 * even though the holder already carried the finalized η(E+1) in {@code nextNonce} (η(E+1) =
 * candidate ⭒ lastEpochBlock is frozen a randomness-stability window before the boundary).
 *
 * <p>Fix: {@link LiveEpochNonce#forEpoch} serves {@code nextNonce} for the immediate next epoch. The
 * producer's independent caught-up gate ({@code ForgeSyncGate}) remains the "tip is caught up to the
 * last pre-boundary block" guard, so a lagging follow still never forges a stale η.
 */
final class Regression_follow6_next_epoch_nonce_served_at_boundary {

  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final Ratio F = Ratio.of(1, 20);
  private static final long WINDOW = 2;
  private static final Clock CLOCK = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  @Test
  void producerForgesFirstSlotOfNextEpochWithTheFinalizedNextNonce() {
    // The follow has adopted only epoch 0's blocks, so it has published η(0) plus the finalized
    // η(1) projection (nextNonce) — but NOT yet an epoch-1 adoption (no epoch-1 block exists at the
    // very first slot of the epoch).
    LiveEpochNonce follow = new LiveEpochNonce();
    byte[] etaEpoch0 = filled(32, 0xAA);
    byte[] etaEpoch1 = filled(32, 0xBB);
    follow.set(0L, etaEpoch0, etaEpoch1, /* nextNonceFrozen= */ true);

    byte[][] etaSeenByForge = {null};
    long[] currentSlot = {0};
    BlockProducer.ForgeFn forge =
        (clock, epochNonce, sigma, f) -> {
          etaSeenByForge[0] = epochNonce;
          long s = currentSlot[0];
          return Optional.of(
              new ForgeLoop.Forged(
                  s, s, filled(32, 1), new byte[] {1}, new byte[] {2}, filled(64, 1), new byte[0]));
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
            epoch -> Ratio.of(1, 1),
            follow);

    // Slot 10 is the FIRST slot of epoch 1 — the boundary case. Before the fix forEpoch(1) is null
    // ⇒ NO_ETA ⇒ the slot is forfeited.
    currentSlot[0] = 10;
    Optional<ForgeLoop.Forged> forged = producer.produce(CLOCK);

    assertTrue(
        forged.isPresent(),
        "the first slot of the new epoch must forge, not skip with NO_ETA (outcome="
            + producer.lastOutcomeReason()
            + ")");
    assertEquals(BlockProducer.OutcomeReason.FORGED, producer.lastOutcomeReason());
    assertArrayEquals(
        etaEpoch1,
        etaSeenByForge[0],
        "forges the boundary slot with the finalized η(E+1) carried in nextNonce");
  }

  @Test
  void servesTheNextEpochNonceButNotEpochsBeyondIt() {
    // The holder serves η for the published epoch and its IMMEDIATE successor; an epoch two ahead is
    // still genuinely unreached (its η is not yet knowable), so it stays null.
    LiveEpochNonce holder = new LiveEpochNonce();
    holder.set(5L, filled(32, 0x11), filled(32, 0x22), /* nextNonceFrozen= */ true);
    assertArrayEquals(filled(32, 0x11), holder.forEpoch(5L), "η for the published epoch");
    assertArrayEquals(filled(32, 0x22), holder.forEpoch(6L), "nextNonce for the immediate successor");
    org.junit.jupiter.api.Assertions.assertNull(
        holder.forEpoch(7L), "null two epochs ahead — that η is not yet knowable");
    org.junit.jupiter.api.Assertions.assertNull(
        holder.forEpoch(4L), "null for an earlier epoch");
  }
}
