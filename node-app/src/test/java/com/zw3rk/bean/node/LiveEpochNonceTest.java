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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

/**
 * {@link LiveEpochNonce} is the holder the multi-peer follow publishes the selected chain's η to
 * and the block producer reads. Its contract: η is returned only for the exact epoch last published
 * (epoch-gated ⇒ the producer skips slots of an epoch the chain has not reached), it is empty until
 * the first publish, and {@code set} defensively copies the bytes.
 */
final class LiveEpochNonceTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void returnsNullForEveryEpochUntilFirstPublish() {
    LiveEpochNonce holder = new LiveEpochNonce();
    assertNull(holder.forEpoch(0));
    assertNull(holder.forEpoch(1331));
  }

  @Test
  void returnsTheNonceOnlyForThePublishedEpoch() {
    LiveEpochNonce holder = new LiveEpochNonce();
    byte[] eta = filled(32, 0xAB);
    byte[] next = filled(32, 0xCD);
    holder.set(1331, eta, next, /* nextNonceFrozen= */ true);

    assertArrayEquals(eta, holder.forEpoch(1331), "η for the published epoch");
    assertNull(holder.forEpoch(1330), "null for an earlier epoch");
    // FOLLOW-6: the IMMEDIATE next epoch is served from nextNonce (its η is finalized before the
    // boundary), so the producer does not forfeit the first slots of E+1; two epochs ahead is still
    // genuinely unreached ⇒ null.
    assertArrayEquals(next, holder.forEpoch(1332), "nextNonce for the immediate next epoch");
    assertNull(holder.forEpoch(1333), "null two epochs ahead — that η is not yet knowable");
    assertEquals(1331, holder.currentEpoch(), "the published current epoch");
    assertArrayEquals(
        next, holder.nextEpochNonce(), "the next epoch's η (for the schedule emitter)");
  }

  @Test
  void lastPublishWins() {
    LiveEpochNonce holder = new LiveEpochNonce();
    holder.set(1331, filled(32, 0x01), filled(32, 0x11), /* nextNonceFrozen= */ true);
    holder.set(1332, filled(32, 0x02), filled(32, 0x22), /* nextNonceFrozen= */ true);

    assertNull(holder.forEpoch(1331), "the previous epoch's η is no longer served");
    assertArrayEquals(filled(32, 0x02), holder.forEpoch(1332));
    assertArrayEquals(filled(32, 0x22), holder.nextEpochNonce(), "next-epoch η also updates");
  }

  @Test
  void setDefensivelyCopiesSoLaterMutationOfTheCallerArrayDoesNotLeak() {
    LiveEpochNonce holder = new LiveEpochNonce();
    byte[] eta = filled(32, 0x07);
    byte[] next = filled(32, 0x70);
    holder.set(1331, eta, next, /* nextNonceFrozen= */ true);
    java.util.Arrays.fill(eta, (byte) 0x00); // mutate the caller's arrays after publishing
    java.util.Arrays.fill(next, (byte) 0x00);

    assertArrayEquals(
        filled(32, 0x07), holder.forEpoch(1331), "stored η is insulated from the caller");
    assertArrayEquals(filled(32, 0x70), holder.nextEpochNonce(), "stored next-η is insulated too");
  }

  @Test
  void forEpochReturnsTheInternalReference() {
    // Matches HeaderMonitor.liveEpochNonce()'s contract: the producer reads the bytes read-only, so
    // forEpoch hands back the stored array rather than copying on every per-slot read.
    LiveEpochNonce holder = new LiveEpochNonce();
    byte[] eta = filled(32, 0x09);
    holder.set(1331, eta, filled(32, 0x90), /* nextNonceFrozen= */ true);
    assertSame(holder.forEpoch(1331), holder.forEpoch(1331));
  }

  @Test
  void networkTipIsARunningMaxAcrossPeers() {
    LiveEpochNonce holder = new LiveEpochNonce();
    assertEquals(Long.MIN_VALUE, holder.networkTipSlot(), "unknown until the first announcement");
    holder.observeNetworkTip(100);
    holder.observeNetworkTip(50); // a lagging peer must not lower the running max
    holder.observeNetworkTip(200);
    assertEquals(200, holder.networkTipSlot(), "the best (highest) announced tip wins");
  }

  @Test
  void observeStampsTheObservationTimeForTheLivenessGate() {
    // #68: the gate tells a frozen running-max tip (stalled follow) from a live one by the wall-clock
    // age of the last observation. Before any observe it is unknown; an observe stamps "now".
    LiveEpochNonce holder = new LiveEpochNonce();
    assertEquals(
        Long.MIN_VALUE, holder.networkTipObservedAtMillis(), "no observation yet ⇒ unknown");
    long before = System.currentTimeMillis();
    holder.observeNetworkTip(123);
    long after = System.currentTimeMillis();
    long stamped = holder.networkTipObservedAtMillis();
    assertEquals(before, Math.min(before, stamped), "stamp is at or after the call started");
    assertEquals(after, Math.max(after, stamped), "stamp is at or before the call returned");
    // Even a lower (lagging) tip refreshes the liveness stamp — the follow is still delivering.
    long t1 = holder.networkTipObservedAtMillis();
    holder.observeNetworkTip(1);
    org.junit.jupiter.api.Assertions.assertTrue(
        holder.networkTipObservedAtMillis() >= t1, "any announcement refreshes the liveness stamp");
  }
}
