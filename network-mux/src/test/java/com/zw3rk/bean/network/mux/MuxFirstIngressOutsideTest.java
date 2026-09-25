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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N-PROMO: {@link Mux#firstIngressOutside} is the producer's evidence that the relay promoted the
 * bearer — it completes with the id of the first delivered SDU outside the excluded (pre-auth) set,
 * never for an excluded id, and fails at once when the bearer tears down first.
 */
final class MuxFirstIngressOutsideTest {

  private static final Set<Integer> PRE_AUTH =
      Set.of(MiniProtocolId.HANDSHAKE.number(), MiniProtocolId.CHAIN_SYNC.number());

  private Mux near;
  private Mux far;

  private void connect() throws IOException {
    PipedInputStream nearIn = new PipedInputStream(1 << 16);
    PipedInputStream farIn = new PipedInputStream(1 << 16);
    PipedOutputStream nearOut = new PipedOutputStream(farIn);
    PipedOutputStream farOut = new PipedOutputStream(nearIn);
    near = new Mux(new StreamBearer(nearIn, nearOut));
    far = new Mux(new StreamBearer(farIn, farOut));
    near.start();
    far.start();
  }

  @AfterEach
  void tearDown() {
    if (near != null) {
      near.close();
    }
    if (far != null) {
      far.close();
    }
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  @Test
  @Timeout(15)
  void excludedIdsDoNotCompleteItTheFirstOutsideIdDoes() throws Exception {
    connect();
    CompletableFuture<Integer> promoted = near.firstIngressOutside(PRE_AUTH);
    // An excluded id first: delivered and read, but no promotion evidence.
    far.channel(MiniProtocolId.CHAIN_SYNC).send(uint(1));
    assertEquals(
        1L, near.responderChannel(MiniProtocolId.CHAIN_SYNC).receive(CborReader::readUInt));
    assertFalse(promoted.isDone(), "an excluded (pre-auth) id is not promotion evidence");
    // The first id outside the set completes it with that id.
    far.channel(MiniProtocolId.KEEP_ALIVE).send(uint(2));
    assertEquals(MiniProtocolId.KEEP_ALIVE.number(), promoted.get(10, TimeUnit.SECONDS));
    // The SDU itself is still delivered to its channel.
    assertEquals(
        2L, near.responderChannel(MiniProtocolId.KEEP_ALIVE).receive(CborReader::readUInt));
  }

  @Test
  @Timeout(15)
  void aBearerThatTearsDownFirstFailsTheWaitAtOnce() throws Exception {
    connect();
    CompletableFuture<Integer> promoted = near.firstIngressOutside(PRE_AUTH);
    far.close();
    ExecutionException failed =
        assertThrows(ExecutionException.class, () -> promoted.get(10, TimeUnit.SECONDS));
    assertInstanceOf(MuxException.class, failed.getCause());
  }

  @Test
  @Timeout(15)
  void registeringOnAClosedMuxFailsImmediately() throws Exception {
    connect();
    near.close();
    CompletableFuture<Integer> promoted = near.firstIngressOutside(PRE_AUTH);
    ExecutionException failed =
        assertThrows(ExecutionException.class, () -> promoted.get(10, TimeUnit.SECONDS));
    assertInstanceOf(MuxException.class, failed.getCause());
  }
}
