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
 * C27: after a large message is consumed, a short un-decoded tail must not keep the grown
 * reassembly array alive while the bearer's aggregate ingress budget (which sums {@code
 * bufferedBytes}, the tail length) reads near zero. Mux reassembly belongs to ouroboros-network,
 * not cardano-ledger: there is no rule at upstream-pin a8202cd7f3 or in the relays tree (NA); this
 * is a resource-accounting invariant of the bean mux.
 */
final class Regression_c27_tail_releases_reassembly_array {

  private static final int SHRINK_THRESHOLD = 1024 * 1024;

  private static byte[] largeMessage() {
    byte[] payload = new byte[2 * 1024 * 1024];
    Arrays.fill(payload, (byte) 0x5a);
    return new CborWriter().writeBytes(payload).toByteArray();
  }

  @Test
  void aOneByteTailDoesNotRetainTheGrownArray() {
    MuxChannel ch = new MuxChannel(null, 3, true, MuxChannel.ingressCapFor(3));
    byte[] big = largeMessage();
    byte[] small = new CborWriter().writeBytes(new byte[100]).toByteArray();

    ch.deliver(big, 0, big.length);
    ch.deliver(small, 0, 1); // withheld remainder: a single tail byte
    assertTrue(ch.reassemblyCapacityForTest() > SHRINK_THRESHOLD);

    byte[] got = ch.receive(r -> r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(2 * 1024 * 1024, got.length);
    assertEquals(1, ch.bufferedBytes());
    assertTrue(
        ch.reassemblyCapacityForTest() <= SHRINK_THRESHOLD,
        "a one-byte tail must not keep the multi-MiB array: " + ch.reassemblyCapacityForTest());
  }

  @Test
  void theTailStillCompletesIntactAfterTheShrink() {
    MuxChannel ch = new MuxChannel(null, 3, true, MuxChannel.ingressCapFor(3));
    byte[] big = largeMessage();
    byte[] small = new CborWriter().writeBytes(new byte[100]).toByteArray();

    ch.deliver(big, 0, big.length);
    ch.deliver(small, 0, 1);
    ch.receive(r -> r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    ch.deliver(small, 1, small.length - 1);
    byte[] tail = ch.receive(r -> r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(100, tail.length);
    assertEquals(4096, ch.reassemblyCapacityForTest());
  }
}
