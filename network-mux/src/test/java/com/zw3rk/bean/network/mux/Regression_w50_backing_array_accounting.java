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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * W50: (a) {@code Mux.channelFor} wires the DIRECTION into the channel cap — a responder channel
 * tears down at the request-sized cap, the initiator channel at the reply-sized one; (b) the
 * reported ingress bytes charge the PINNED BACKING ARRAY once {@code buf} grows past the shrink
 * threshold, so parking 8 MiB + 1 B (a 16 MiB doubling array) cannot report only the logical
 * bytes; and drain/retire retract exactly the reported amount.
 */
final class Regression_w50_backing_array_accounting {

  /** A bearer that is never read: channels are driven by direct {@code deliver} calls. */
  private static final class ParkedBearer implements MuxBearer {
    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("parked bearer must never be read");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {}
  }

  @Test
  void channelForAppliesTheDirectionalCap() {
    Mux mux = new Mux(new ParkedBearer(), 0, Mux.N2N_PROTOCOLS);
    try {
      // BlockFetch responder: requests only — 81_920, not the initiator's 23 MiB.
      MuxChannel responder = mux.responderChannel(3);
      assertThrows(
          MuxException.class,
          () -> responder.deliver(new byte[81_921], 0, 81_921),
          "a responder BlockFetch channel must tear down above its request cap");

      MuxChannel initiator = mux.channel(3);
      initiator.deliver(new byte[400_000], 0, 400_000);
      assertEquals(400_000, initiator.bufferedBytes(), "the initiator cap admits reply bodies");

      // LeiosNotify responder: 64 KiB. Fetch responder: 512 KiB.
      assertThrows(
          MuxException.class,
          () -> mux.responderChannel(18).deliver(new byte[65_537], 0, 65_537),
          "DemoLeiosNotify responder cap is 64 KiB");
      mux.responderChannel(19).deliver(new byte[500_000], 0, 500_000);
    } finally {
      mux.close();
    }
  }

  @Test
  void parkedBytesReportThePinnedBackingArrayAndDrainRetractsItExactly() {
    MuxChannel ch = new MuxChannel(null, 3, false, MuxChannel.ingressCapFor(3, false));
    byte[] payload = new byte[8 * 1024 * 1024 + 1];
    Arrays.fill(payload, (byte) 0x5a);
    byte[] msg = new CborWriter().writeBytes(payload).toByteArray();

    ch.deliver(msg, 0, msg.length);
    int array = ch.reassemblyCapacityForTest();
    assertTrue(array > 8 * 1024 * 1024, "doubling must overshoot the logical bytes: " + array);
    assertEquals(
        array,
        ch.bufferedBytes(),
        "reported bytes must charge the whole pinned backing array, not just the logical bytes");

    byte[] got = ch.receive(r -> r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(payload.length, got.length);
    assertEquals(0, ch.bufferedBytes(), "a full drain retracts the whole reported amount");
    assertEquals(4096, ch.reassemblyCapacityForTest(), "the array shrinks back to baseline");
  }

  @Test
  void retireRetractsTheReportedBackingAmountFromTheBearerAggregate() {
    MuxIngressBudget budget = new MuxIngressBudget(1L << 20);
    Mux mux = new Mux(new ParkedBearer(), 0, Mux.N2N_PROTOCOLS).sharedIngressBudget(budget);
    try {
      MuxChannel ch = mux.channel(3); // initiator: 23 MiB cap admits the burst
      byte[] burst = new byte[2 * 1024 * 1024 + 12_345];
      ch.deliver(burst, 0, burst.length);
      int reported = ch.bufferedBytes();
      assertEquals(
          ch.reassemblyCapacityForTest(),
          reported,
          "over the shrink threshold the whole array is reported");
      assertEquals(reported, mux.bufferedIngressBytes(), "the bearer aggregate carries it");

      mux.noteDrained();
      assertEquals(reported, budget.totalBytes(), "the shared budget carries it");

      ch.retire();
      assertEquals(0, ch.bufferedBytes(), "retire drops the channel's reported bytes");
      assertEquals(0, mux.bufferedIngressBytes(), "retire retracts exactly what was reported");
      mux.noteDrained();
      assertEquals(0, budget.totalBytes(), "the shared budget is fully retracted, never negative");
    } finally {
      mux.close();
    }
    assertEquals(0, budget.totalBytes(), "close withdraws nothing twice");
  }

  @Test
  void heapClampFloorsAndBindsAsSpecified() {
    // 1 GiB heap / 256 connections: desire 512 MiB, quarter-heap clamp 256 MiB binds.
    assertEquals(256L << 20, MuxIngressBudget.defaultForConnections(256, 1L << 30));
    // 3 GiB heap: quarter (768 MiB) does not bind 512 MiB.
    assertEquals(512L << 20, MuxIngressBudget.defaultForConnections(256, 3L << 30));
    // Quarter at/above the 64 MiB floor: the floor stands.
    assertEquals(64L << 20, MuxIngressBudget.defaultForConnections(1, 1L << 30));
    assertEquals(64L << 20, MuxIngressBudget.defaultForConnections(1, 256L << 20));
    // Tiny heap: the 16 MiB clamp floor, never degenerate.
    assertEquals(16L << 20, MuxIngressBudget.defaultForConnections(256, 32L << 20));
    assertEquals(16L << 20, MuxIngressBudget.defaultForConnections(256, 0));
    // Between floor and MIN: the quarter itself.
    assertEquals(32L << 20, MuxIngressBudget.defaultForConnections(1, 128L << 20));
  }
}
