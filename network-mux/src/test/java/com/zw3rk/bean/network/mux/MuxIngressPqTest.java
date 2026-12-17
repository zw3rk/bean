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

import org.junit.jupiter.api.Test;

/**
 * ChainSync N2N ingress sizing behind the post-quantum gate: with PQ enabled (from
 * the Shelley genesis), the initiator-direction cap rises to a full pipeline of PQ
 * headers (100 × 32 KiB + 10%), mirroring gouroboros {@code
 * PostQuantumMaxPendingMessageBytes}; the responder cap and every other protocol's
 * cap are unchanged, and with PQ off the classical table applies exactly.
 */
final class MuxIngressPqTest {

  /** A Bearer [REDACTED] is never read: channels are driven by direct {@code deliver} calls. */
  private static final class ParkedBearer implements MuxBearer {
    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("parked Bearer [REDACTED] never be read");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {}
  }

  @Test
  void pqInitiatorCapHoldsFullPipelineOfPqHeaders() {
    // 100 pipelined requests × ~27_600-byte PQ headers (gouroboros pqHeaderBytes).
    assertTrue(
        MuxChannel.PQ_CHAINSYNC_MAX_PENDING_BYTES >= 100L * 27_600,
        "the PQ budget must hold a full pipeline of PQ headers");
    assertEquals(
        3_604_480, MuxChannel.PQ_CHAINSYNC_MAX_PENDING_BYTES, "100 * 32 KiB * 1.1");
    assertEquals(
        MuxChannel.PQ_CHAINSYNC_MAX_PENDING_BYTES,
        MuxChannel.ingressCapFor(2, false, true),
        "ChainSync initiator rises behind the PQ gate");
    // The classical 462_000 budget cannot hold that pipeline — the reason for the raise.
    assertTrue(462_000 < 100L * 27_600);
  }

  @Test
  void pqOffIsExactlyTheClassicalTable() {
    for (int id : new int[] {0, 2, 3, 4, 8, 10}) {
      assertEquals(
          MuxChannel.ingressCapFor(id, false),
          MuxChannel.ingressCapFor(id, false, false),
          "initiator id " + id);
      assertEquals(
          MuxChannel.ingressCapFor(id, true),
          MuxChannel.ingressCapFor(id, true, false),
          "responder id " + id);
    }
  }

  @Test
  void pqOnLeavesResponderAndOtherProtocolsUnchanged() {
    assertEquals(73_728, MuxChannel.ingressCapFor(2, true, true), "ChainSync responder stays ~72 KiB");
    assertEquals(73_728, MuxChannel.ingressCapFor(2, true, false));
    for (int id : new int[] {0, 3, 4, 8, 10}) {
      assertEquals(
          MuxChannel.ingressCapFor(id, false),
          MuxChannel.ingressCapFor(id, false, true),
          "initiator id " + id + " unchanged by PQ");
      assertEquals(
          MuxChannel.ingressCapFor(id, true),
          MuxChannel.ingressCapFor(id, true, true),
          "responder id " + id + " unchanged by PQ");
    }
    assertEquals(
        MuxChannel.MAX_MESSAGE_BYTES,
        MuxChannel.ingressCapFor(7, false, true),
        "N2C ids keep the blanket cap");
  }

  @Test
  void channelCapFollowsTheMuxPqIngressFlag() {
    Mux classical = new Mux(new ParkedBearer(), 0, Mux.N2N_PROTOCOLS);
    try {
      MuxChannel initiator = classical.channel(2);
      assertThrows(
          MuxException.class,
          () -> initiator.deliver(new byte[462_001], 0, 462_001),
          "classical ChainSync initiator tears down above 462_000");
    } finally {
      classical.close();
    }

    Mux pq = new Mux(new ParkedBearer(), 0, Mux.N2N_PROTOCOLS);
    try {
      pq.setPostQuantumIngress(true);
      MuxChannel initiator = pq.channel(2);
      initiator.deliver(new byte[3_000_000], 0, 3_000_000);
      assertTrue(initiator.bufferedBytes() >= 3_000_000, "one PQ pipeline fits");
      assertThrows(
          MuxException.class,
          () -> pq.responderChannel(2).deliver(new byte[73_729], 0, 73_729),
          "the responder cap does not rise with PQ");
    } finally {
      pq.close();
    }
  }
}
