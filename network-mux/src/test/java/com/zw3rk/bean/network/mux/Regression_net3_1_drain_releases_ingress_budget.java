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
 * Regression (NET3-1, security audit Round 3) — <b>the node-wide {@link MuxIngressBudget} never
 * released bytes when {@code MuxChannel.compact()} drained a channel without a new inbound SDU</b>.
 *
 * <p>The ingress loop reported a connection's backlog to the shared budget only when an SDU frame
 * arrived. A peer that sent one burst, let the local protocol threads drain it fully, and then sat
 * idle kept its peak bytes pinned in the budget forever; across idle connections that exhausted the
 * node-wide budget and tore down healthy active connections. Now draining a channel notifies the
 * mux ({@code MuxChannel.compact()} → {@code Mux.noteDrained()}), so a fully drained connection
 * holds ~0.
 *
 * <p>One connection parks a single ~12 KiB SDU nobody reads (reported in full), then the test
 * thread drains it via {@code receiveItem()} with no further inbound traffic: the budget must fall
 * back to ~0. Pre-fix it stays pinned at the burst size.
 */
final class Regression_net3_1_drain_releases_ingress_budget {

  // BlockFetch: its ~23 MiB per-channel cap admits the 12 KiB burst (KeepAlive's 1,408-byte
  // cap would tear the Bearer [REDACTED] per-channel overrun instead of parking it).
  private static final int BLOCK_FETCH = 3;

  /** One complete CBOR byte-string item filling most of an SDU, so it buffers as-is. */
  private static byte[] cborFillerItem(int size) {
    byte[] out = new byte[size];
    int contentLen = size - 5;
    out[0] = 0x5A;
    out[1] = (byte) (contentLen >>> 24);
    out[2] = (byte) (contentLen >>> 16);
    out[3] = (byte) (contentLen >>> 8);
    out[4] = (byte) contentLen;
    return out;
  }

  /** Serves exactly one SDU, then parks (blocks) until closed. */
  private static final class OneShotBearer implements MuxBearer {
    private final CountDownLatch closed = new CountDownLatch(1);
    private final byte[] data;
    private int pos;

    OneShotBearer(byte[] payload) {
      byte[] header = new SduHeader(0, BLOCK_FETCH, false, payload.length).encode();
      data = new byte[header.length + payload.length];
      System.arraycopy(header, 0, data, 0, header.length);
      System.arraycopy(payload, 0, data, header.length, payload.length);
    }

    @Override
    public void readFully(byte[] dst, int off, int len) {
      if (pos + len > data.length) {
        try {
          closed.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        throw new MuxException("one-shot Bearer [REDACTED] of frames");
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
  @Timeout(60)
  void drainedChannelReleasesItsSharedBudgetShare() throws Exception {
    byte[] payload = cborFillerItem(12_000);
    MuxIngressBudget budget = new MuxIngressBudget(1L << 20);
    OneShotBearer bearer = new OneShotBearer(payload);
    Mux mux = new Mux(bearer, 0, Mux.N2N_PROTOCOLS).sharedIngressBudget(budget);
    try {
      mux.start();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (System.nanoTime() < deadline && budget.totalBytes() < payload.length) {
        Thread.sleep(20);
      }
      assertEquals(
          payload.length,
          budget.totalBytes(),
          "the parked burst must be reported to the shared budget in full");

      // Positive control: the bytes really are parked and drainable — no new SDU arrives.
      MuxChannel channel = mux.responderChannel(BLOCK_FETCH);
      assertEquals(payload.length, channel.bufferedBytes(), "burst must be parked pre-drain");
      byte[] item = channel.receiveItem();
      assertEquals(payload.length, item.length, "drain must return the whole parked item");
      assertEquals(0, channel.bufferedBytes(), "channel must be fully drained");

      // The adversarial case: with no further inbound traffic, the drained bytes must leave
      // the node-wide budget (pre-fix they stay pinned at the burst size indefinitely).
      deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (System.nanoTime() < deadline && budget.totalBytes() != 0) {
        Thread.sleep(20);
      }
      assertEquals(
          0,
          budget.totalBytes(),
          "a fully drained idle connection must hold ~0 in the shared budget");
      assertTrue(!bearer.isClosed(), "releasing budget must never tear the Bearer [REDACTED]");
    } finally {
      mux.close();
    }
    assertEquals(0, budget.totalBytes(), "close must leave no contribution behind");
  }
}
