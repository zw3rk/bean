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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Gap #103 regression: {@link MuxChannel#receive(com.zw3rk.bean.cbor.CborDecoder, long)} must
 * be bounded by a response deadline. Before this, the only {@code receive} blocked indefinitely
 * ({@code awaitUninterruptibly}) so a peer that accepted our message but never replied wedged the
 * waiting thread forever — there was no per-message response-time limit (the ouroboros-network
 * {@code ProtocolTimeLimits} a peer holding agency is bound by). This pins the primitive directly,
 * with no live mux: a deliver that never completes a message must throw a {@link MuxException}
 * naming the timeout shortly after the deadline, while a message that arrives in time still
 * decodes.
 */
final class Regression_mux_receive_response_timeout {

  @Test
  @Timeout(15)
  void receiveWithDeadlineThrowsWhenNoMessageArrives() {
    MuxChannel ch = new MuxChannel(null, 8, false, MuxChannel.ingressCapFor(8));
    long deadlineNanos = TimeUnit.MILLISECONDS.toNanos(200);
    // No bytes are ever delivered: the bounded receive must give up at the deadline, not block.
    assertTimeoutPreemptively(
        Duration.ofSeconds(3),
        () -> {
          MuxException timedOut =
              assertThrows(
                  MuxException.class,
                  () -> ch.receive(CborReader::readUInt, deadlineNanos),
                  "a bounded receive with no inbound must throw at the deadline");
          assertTrue(
              timedOut.getMessage().contains("timed out"),
              "the failure names the response timeout: " + timedOut.getMessage());
        });
  }

  @Test
  @Timeout(15)
  void receiveWithDeadlineReturnsWhenAMessageArrivesInTime() {
    MuxChannel ch = new MuxChannel(null, 8, false, MuxChannel.ingressCapFor(8));
    // A complete CBOR uint (0x07) is already buffered, so it decodes well within a generous
    // deadline.
    ch.deliver(new byte[] {0x07}, 0, 1);
    long value = ch.receive(CborReader::readUInt, TimeUnit.SECONDS.toNanos(5));
    assertEquals(7L, value, "a message present before the deadline decodes normally");
  }

  @Test
  @Timeout(15)
  void nonPositiveDeadlineDelegatesToTheBlockingReceive() {
    MuxChannel ch = new MuxChannel(null, 8, false, MuxChannel.ingressCapFor(8));
    ch.deliver(new byte[] {0x09}, 0, 1);
    // A non-positive deadline means "no deadline" — it must behave like the blocking receive.
    assertEquals(9L, ch.receive(CborReader::readUInt, 0L), "a zero deadline disables the bound");
  }
}
