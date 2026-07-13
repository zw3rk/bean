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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for deep-review finding PERF-12 (2026-07-13): the CBOR decode in {@link
 * MuxChannel#receive} ran <b>under</b> the channel lock, so the single mux-ingress thread's {@code
 * deliver} blocked behind it — while a large body decoded, every other channel on the connection
 * (ChainSync headers!) received nothing. {@code receive} now locates and copies the framed message
 * bytes under the lock and decodes them <b>outside</b> the lock.
 *
 * <p>Uses the package-private {@code MuxChannel(mux, id, responder, cap)} constructor and {@code
 * lockHeldByCurrentThreadForTest()} seam; {@code deliver}/{@code receive} only touch the reassembly
 * buffer, so a null mux is fine here.
 */
final class Regression_perf12_decode_off_lock {

  /** The decoder must observe that the channel lock is NOT held while it runs (PERF-12). */
  @Test
  void decodeRunsOutsideTheChannelLock() {
    MuxChannel ch = new MuxChannel(null, 3, true, MuxChannel.ingressCapFor(3));
    byte[] msg = new CborWriter().writeUInt(7).toByteArray();
    ch.deliver(msg, 0, msg.length);

    boolean[] lockHeldDuringDecode = {true};
    long value =
        ch.receive(
            reader -> {
              lockHeldDuringDecode[0] = ch.lockHeldByCurrentThreadForTest();
              return reader.readUInt();
            });

    assertEquals(7L, value, "the message decodes correctly off the lock");
    assertFalse(lockHeldDuringDecode[0], "CBOR decode must run outside the channel lock (PERF-12)");
  }

  /**
   * A slow decode in progress on one channel must not block an ingress {@code deliver} to that same
   * channel — proving decode no longer holds the lock. (With the pre-fix code the decoder ran under
   * the lock, so deliver would block until the decode finished; the single mux-ingress thread would
   * stall, starving every other channel.)
   */
  @Test
  @Timeout(15)
  void deliveryProceedsWhileALargeBodyDecodesOnTheSameChannel() throws Exception {
    MuxChannel ch = new MuxChannel(null, 3, true, MuxChannel.ingressCapFor(3));
    ch.deliver(uint(1), 0, uint(1).length);

    CountDownLatch decodeEntered = new CountDownLatch(1);
    CountDownLatch releaseDecode = new CountDownLatch(1);
    CountDownLatch delivered = new CountDownLatch(1);

    Thread protocol =
        new Thread(
            () ->
                ch.receive(
                    reader -> {
                      long v = reader.readUInt();
                      decodeEntered.countDown();
                      try {
                        releaseDecode.await(); // simulate a long-running decode
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                      }
                      return v;
                    }),
            "test-protocol");
    protocol.setDaemon(true);

    Thread ingress =
        new Thread(
            () -> {
              byte[] second = uint(2);
              ch.deliver(second, 0, second.length);
              delivered.countDown();
            },
            "test-ingress");
    ingress.setDaemon(true);

    try {
      protocol.start();
      assertTrue(decodeEntered.await(5, TimeUnit.SECONDS), "the decoder started");
      // The decode is now parked mid-flight. A delivery to the same channel must proceed
      // regardless.
      ingress.start();
      assertTrue(
          delivered.await(5, TimeUnit.SECONDS),
          "deliver must not block behind an in-progress decode (PERF-12)");
    } finally {
      releaseDecode.countDown();
      protocol.join(TimeUnit.SECONDS.toMillis(5));
      ingress.join(TimeUnit.SECONDS.toMillis(5));
    }
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }
}
