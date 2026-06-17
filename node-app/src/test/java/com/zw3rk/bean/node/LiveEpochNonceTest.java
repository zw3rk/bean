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
    holder.set(1331, eta);

    assertArrayEquals(eta, holder.forEpoch(1331), "η for the published epoch");
    assertNull(holder.forEpoch(1330), "null for an earlier epoch");
    assertNull(holder.forEpoch(1332), "null for a not-yet-reached epoch");
  }

  @Test
  void lastPublishWins() {
    LiveEpochNonce holder = new LiveEpochNonce();
    holder.set(1331, filled(32, 0x01));
    holder.set(1332, filled(32, 0x02));

    assertNull(holder.forEpoch(1331), "the previous epoch's η is no longer served");
    assertArrayEquals(filled(32, 0x02), holder.forEpoch(1332));
  }

  @Test
  void setDefensivelyCopiesSoLaterMutationOfTheCallerArrayDoesNotLeak() {
    LiveEpochNonce holder = new LiveEpochNonce();
    byte[] eta = filled(32, 0x07);
    holder.set(1331, eta);
    java.util.Arrays.fill(eta, (byte) 0x00); // mutate the caller's array after publishing

    assertArrayEquals(
        filled(32, 0x07), holder.forEpoch(1331), "stored η is insulated from the caller");
  }

  @Test
  void forEpochReturnsTheInternalReference() {
    // Matches HeaderMonitor.liveEpochNonce()'s contract: the producer reads the bytes read-only, so
    // forEpoch hands back the stored array rather than copying on every per-slot read.
    LiveEpochNonce holder = new LiveEpochNonce();
    byte[] eta = filled(32, 0x09);
    holder.set(1331, eta);
    assertSame(holder.forEpoch(1331), holder.forEpoch(1331));
  }
}
