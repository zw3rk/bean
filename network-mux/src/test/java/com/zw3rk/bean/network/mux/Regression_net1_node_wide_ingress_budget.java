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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (NET-1, security audit 2026-10) — <b>no node-wide mux ingress byte budget</b>.
 *
 * <p>Each {@link Mux} bounded unread reassembly only per connection (32 MiB, the N-SINK aggregate):
 * {@code 256} parked inbound connections — or {@code poolCount × 32} on a scaled producer — summed
 * to 8–20 GiB of incomplete CBOR against a 3 GiB heap while every connection stayed under its own
 * cap. Now every connection reports to a listener-wide {@link MuxIngressBudget}, and the connection
 * that pushes the node-wide total over the cap is torn down.
 *
 * <p>Two connections each park ~720 KiB (far under every per-connection and per-channel cap) on a
 * shared 1 MiB budget: one of them must be torn down. Pre-fix neither ever is.
 */
final class Regression_net1_node_wide_ingress_budget {

  private static final int SDU_PAYLOAD = 12288;
  private static final int SDUS_PER_BEARER = 60;

  /** One CBOR byte-string item filling the SDU, so the payload is channel-bufferable as-is. */
  private static byte[] cborFillerItem() {
    byte[] out = new byte[SDU_PAYLOAD];
    int contentLen = SDU_PAYLOAD - 5;
    out[0] = 0x5A;
    out[1] = (byte) (contentLen >>> 24);
    out[2] = (byte) (contentLen >>> 16);
    out[3] = (byte) (contentLen >>> 8);
    out[4] = (byte) contentLen;
    return out;
  }

  /** Serves a fixed number of BlockFetch SDUs nobody reads, then blocks until closed. */
  private static final class ParkingBearer implements MuxBearer {
    private final CountDownLatch closed = new CountDownLatch(1);
    private final byte[] data;
    private int pos;

    ParkingBearer() {
      byte[] payload = cborFillerItem();
      // W50: M=1 — the peer's BlockFetch RESPONDER sends bodies to our initiator channel (23 MiB
      // cap). The responder direction (M=0 requests, 80 KiB cap) could not park this burst; the
      // parked-reply shape is the legitimate large-backlog case the shared budget exists for.
      byte[] header = new SduHeader(0, 3, true, payload.length).encode();
      data = new byte[(header.length + payload.length) * SDUS_PER_BEARER];
      for (int i = 0; i < SDUS_PER_BEARER; i++) {
        int off = i * (header.length + payload.length);
        System.arraycopy(header, 0, data, off, header.length);
        System.arraycopy(payload, 0, data, off + header.length, payload.length);
      }
    }

    @Override
    public void readFully(byte[] dst, int off, int len) {
      if (pos + len > data.length) {
        try {
          closed.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        throw new MuxException("parked bearer out of frames");
      }
      System.arraycopy(data, pos, dst, off, len);
      pos += len;
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {
      closed.countDown();
    }

    boolean isClosed() {
      return closed.getCount() == 0;
    }
  }

  @Test
  void budgetScalesWithTheConnectionCap() {
    // W50: through the heap seam, so the values do not depend on the test JVM's -Xmx. A 3 GiB
    // heap's quarter (768 MiB) does not bind the 256-connection desire (512 MiB); a 1 GiB heap's
    // quarter (256 MiB) clamps it.
    assertEquals(512L << 20, MuxIngressBudget.defaultForConnections(256, 3L << 30));
    assertEquals(256L << 20, MuxIngressBudget.defaultForConnections(256, 1L << 30));
    assertEquals(64L << 20, MuxIngressBudget.defaultForConnections(1, 1L << 30));
    assertEquals(64L << 20, MuxIngressBudget.defaultForConnections(0, 1L << 30));
    // The public default is the same computation against the live heap: never above its quarter
    // (unless the 16 MiB floor binds on a tiny heap), never below the floor.
    long live = MuxIngressBudget.defaultForConnections(256);
    long quarter = Math.max(16L << 20, Runtime.getRuntime().maxMemory() / 4);
    assertTrue(
        live <= quarter && live >= (16L << 20),
        "live default must respect the heap clamp (live=" + live + ", quarter=" + quarter + ")");
  }

  @Test
  @Timeout(60)
  void twoParkedBearersTripTheSharedBudget() throws Exception {
    MuxIngressBudget budget = new MuxIngressBudget(1L << 20);
    long parkedEach = (long) SDUS_PER_BEARER * SDU_PAYLOAD;
    ParkingBearer bearerA = new ParkingBearer();
    ParkingBearer bearerB = new ParkingBearer();
    Mux muxA = new Mux(bearerA, 0, Mux.N2N_PROTOCOLS).sharedIngressBudget(budget);
    Mux muxB = new Mux(bearerB, 0, Mux.N2N_PROTOCOLS).sharedIngressBudget(budget);
    try {
      // Sequence the floods: A parks its full ~720 KiB first (under every cap, reported in
      // full), THEN B starts. The crossing report is then necessarily one of B's, so exactly B
      // is torn down — no cross-connection race between a report and a concurrent withdraw.
      muxA.start();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (System.nanoTime() < deadline && budget.totalBytes() < parkedEach) {
        Thread.sleep(20);
      }
      assertEquals(
          parkedEach,
          budget.totalBytes(),
          "A must have parked (and reported) its full backlog before B starts");
      muxB.start();

      deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (System.nanoTime() < deadline && !bearerB.isClosed()) {
        Thread.sleep(20);
      }
      Thread.sleep(2_000); // grace: a cascading second teardown would be a bug too
      assertTrue(
          bearerB.isClosed(),
          "B must be torn down once the node-wide total passes the cap (total="
              + budget.totalBytes()
              + " cap="
              + budget.capBytes()
              + ")");
      assertTrue(
          !bearerA.isClosed(),
          "only the connection pushing the total over the cap may go (A was fully parked"
              + " under every cap)");
      // The crossing connection reaped itself and retracted its share, so the remainder is
      // the survivor's backlog alone — back under the cap. (Crossing required the survivor to
      // have delivered > cap − 720 KiB, so the total is also nonzero without any timing guess.)
      long trippedTotal = budget.totalBytes();
      assertTrue(
          trippedTotal > 0 && trippedTotal <= budget.capBytes(),
          "after the reap only the survivor counts, back under the cap (total="
              + trippedTotal
              + " cap="
              + budget.capBytes()
              + ")");
    } finally {
      muxA.close();
      muxB.close();
    }
    assertEquals(
        0, budget.totalBytes(), "closed connections retract their contribution from the budget");
  }
}
