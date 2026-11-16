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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC58: a channel whose mini-protocol is over — a non-fatal responder that returned, or a stream a
 * framing error ended — kept buffering every SDU the peer still sent, because {@code deliver}
 * ignored {@code closed}. The bytes were never read: they held the bearer's aggregate (and the
 * node-wide) ingress budget for the connection's life, until the channel's cap tore the whole
 * bearer down. They are now dropped and counted against the same cap.
 */
final class Regression_hc58_closed_channel_stops_buffering {

  private static final int TX_SUB = 4;

  private static byte[] filler(int n) {
    return new byte[n];
  }

  /** (−) After a framing error closes the channel, later SDUs are not buffered. */
  @Test
  void aChannelClosedByAFramingErrorBuffersNothingMore() {
    MuxChannel ch = new MuxChannel(null, TX_SUB, true, MuxChannel.ingressCapFor(TX_SUB));
    byte[] reserved = {0x1c}; // major 0, additional-info 28: unframeable
    ch.deliver(reserved, 0, 1);
    assertThrows(MuxException.class, () -> ch.receive(r -> r.readUInt()));
    assertTrue(ch.isClosed());

    ch.deliver(filler(10_000), 0, 10_000);
    assertEquals(0, ch.bufferedBytes(), "a closed channel holds no ingress");
  }

  /** (−) A retired channel drops what still arrives, releasing what it held. */
  @Test
  void aRetiredChannelReleasesAndDrops() {
    MuxChannel ch = new MuxChannel(null, TX_SUB, true, MuxChannel.ingressCapFor(TX_SUB));
    byte[] half = new CborWriter().writeBytes(new byte[5_000]).toByteArray();
    ch.deliver(half, 0, 3_000); // an incomplete message parked in the buffer
    assertEquals(3_000, ch.bufferedBytes());

    ch.retire();
    assertEquals(0, ch.bufferedBytes(), "retiring releases the parked bytes");
    ch.deliver(filler(4_000), 0, 4_000);
    assertEquals(0, ch.bufferedBytes());
    assertEquals(4_000, ch.droppedAfterCloseForTest());
  }

  /** (+) A peer that keeps writing to a dead channel still trips the cap (upstream's overrun). */
  @Test
  void writingPastTheCapIntoADeadChannelStillEndsTheBearer() {
    int cap = 64 * 1024;
    MuxChannel ch = new MuxChannel(null, TX_SUB, true, cap);
    ch.retire();
    ch.deliver(filler(cap), 0, cap); // up to the cap: dropped, counted
    assertThrows(MuxException.class, () -> ch.deliver(filler(1), 0, 1));
  }

  /** (+) A reader blocked on the channel is woken when it is retired. */
  @Test
  @Timeout(10)
  void retiringWakesABlockedReader() throws Exception {
    MuxChannel ch = new MuxChannel(null, TX_SUB, true, MuxChannel.ingressCapFor(TX_SUB));
    CompletableFuture<Object> reader =
        CompletableFuture.supplyAsync(
            () -> ch.receive(r -> r.readUInt()), task -> Thread.ofVirtual().start(task));
    Thread.sleep(100);
    ch.retire();
    ExecutionException woke =
        assertThrows(ExecutionException.class, () -> reader.get(5, TimeUnit.SECONDS));
    assertTrue(woke.getCause() instanceof MuxException);
  }
}
