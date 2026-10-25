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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T11: {@code Mux.noteDrained()} must not re-register a contribution after {@code close()} zeroed
 * it. Three parked items are buffered (12 KiB in the shared budget); one is drained pre-close
 * (budget drops to 8 KiB), then the mux closes (budget drops to 0). Draining a second item after
 * the close must leave the budget at 0: the residual bytes are unconsumed, not a new contribution.
 * Pre-fix the post-close drain re-adds 4 KiB via {@code report(0, 4000)}.
 */
final class Regression_t11_mux_close_drain_does_not_readd_budget {

  private static final int BLOCK_FETCH = 3;

  /** One complete CBOR byte-string item of exactly {@code size} bytes. */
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

  /** Serves one SDU carrying the concatenated items, then parks (blocks) until closed. */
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
  }

  @Test
  @Timeout(60)
  void drainingAfterCloseDoesNotReAddResidualBytes() throws Exception {
    byte[] payload = new byte[12_000];
    System.arraycopy(cborFillerItem(4_000), 0, payload, 0, 4_000);
    System.arraycopy(cborFillerItem(4_000), 0, payload, 4_000, 4_000);
    System.arraycopy(cborFillerItem(4_000), 0, payload, 8_000, 4_000);
    MuxIngressBudget budget = new MuxIngressBudget(1L << 20);
    OneShotBearer shot = new OneShotBearer(payload);
    Mux mux = new Mux(shot, 0, Mux.N2N_PROTOCOLS).sharedIngressBudget(budget);
    try {
      mux.start();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (System.nanoTime() < deadline && budget.totalBytes() < payload.length) {
        Thread.sleep(20);
      }
      assertEquals(payload.length, budget.totalBytes(), "all three items must park in the budget");

      MuxChannel channel = mux.responderChannel(BLOCK_FETCH);
      assertEquals(4_000, channel.receiveItem().length, "first item drains pre-close");
      deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (System.nanoTime() < deadline && budget.totalBytes() != 8_000) {
        Thread.sleep(20);
      }
      assertEquals(8_000, budget.totalBytes(), "pre-close drain releases its share");

      mux.close();
      assertEquals(0, budget.totalBytes(), "close withdraws the whole contribution");

      assertEquals(4_000, channel.receiveItem().length, "second item still drains post-close");
      assertEquals(
          0, budget.totalBytes(), "the post-close drain must not re-register the residual 4 KiB");
    } finally {
      mux.close();
    }
  }
}
