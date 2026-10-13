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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression for deep-review finding PERF-9 (2026-07-13): {@code MuxChannel.buf} ratcheted to the
 * largest-ever message and never shrank, so a single catch-up burst left a multi-MB backing array
 * pinned for the connection's lifetime — G1 humongous allocations (old-gen fragmentation, mixed-GC
 * pressure) on the shared -Xmx3g box. {@link MuxChannel#compact()} now releases the oversized array
 * back to the baseline capacity once the buffer has fully drained; since C27 a remaining partial
 * tail is copied into a right-sized array rather than pinning the grown one.
 *
 * <p>Uses the package-private {@code MuxChannel(mux, id, responder, cap)} constructor and {@code
 * reassemblyCapacityForTest()} seam; {@code deliver}/{@code receive} only touch the reassembly
 * buffer, so a null mux is fine here.
 */
final class Regression_perf9_buffer_shrinks_to_baseline {

  // Mirror of MuxChannel's private PERF-9 constants (asserted by construction here).
  private static final int BASELINE_BUF_BYTES = 4096;
  private static final int SHRINK_THRESHOLD = 1024 * 1024;

  /** A complete CBOR byte-string message whose encoding exceeds the shrink threshold. */
  private static byte[] largeMessage() {
    byte[] payload = new byte[2 * 1024 * 1024]; // 2 MiB — grows buf past SHRINK_THRESHOLD (1 MiB)
    Arrays.fill(payload, (byte) 0x5a);
    return new CborWriter().writeBytes(payload).toByteArray();
  }

  @Test
  void bufferShrinksBackToBaselineAfterALargeMessageFullyDrains() {
    // BlockFetch channel (cap 23 MB), the protocol that legitimately ratchets multi-MB.
    MuxChannel ch = new MuxChannel(null, 3, true, MuxChannel.ingressCapFor(3));
    byte[] msg = largeMessage();

    ch.deliver(msg, 0, msg.length);
    assertTrue(
        ch.reassemblyCapacityForTest() > SHRINK_THRESHOLD,
        "a 2 MiB message must have grown the reassembly buffer past the shrink threshold");

    byte[] got = ch.receive(r -> r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(2 * 1024 * 1024, got.length, "the large body decodes intact");
    assertEquals(
        BASELINE_BUF_BYTES,
        ch.reassemblyCapacityForTest(),
        "once fully drained, the oversized buffer must shrink back to the baseline (PERF-9)");
  }

  @Test
  void bufferReleasesGrownArrayWhileAPartialMessageIsBuffered() {
    MuxChannel ch = new MuxChannel(null, 3, true, MuxChannel.ingressCapFor(3));
    byte[] big = largeMessage();
    // A small trailing message (102 bytes) delivered only partially after the large one.
    byte[] small = new CborWriter().writeBytes(new byte[100]).toByteArray();
    int split = 50;

    ch.deliver(big, 0, big.length);
    ch.deliver(small, 0, split); // partial: header + some payload of the trailing message
    int grown = ch.reassemblyCapacityForTest();
    assertTrue(grown > SHRINK_THRESHOLD, "buffer grew past the threshold on the large message");

    // Draining the large message leaves a partial tail: the grown array is released (C27).
    byte[] got = ch.receive(r -> r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(2 * 1024 * 1024, got.length);
    assertTrue(
        ch.reassemblyCapacityForTest() <= SHRINK_THRESHOLD,
        "C27: a buffered tail must not retain the grown array; it is copied to a right-sized one");

    // Deliver the remainder, drain it: now empty, so the buffer shrinks to baseline.
    ch.deliver(small, split, small.length - split);
    byte[] tail = ch.receive(r -> r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(100, tail.length, "the trailing message decodes intact once completed");
    assertEquals(
        BASELINE_BUF_BYTES,
        ch.reassemblyCapacityForTest(),
        "only once fully drained does the buffer shrink back to baseline (PERF-9)");
  }
}
