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
package com.zw3rk.bean.network.protocols.localstatequery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code NET10-1}: N2C v16+ ({@code LocalStateQuery_V2}) {@code MsgAcquire
 * ImmutableTip} ({@code [10]}) and {@code MsgReAcquire ImmutableTip} ({@code [11]}) were rejected
 * as unknown tags.
 */
final class Regression_net10_1_local_state_query_immutable_tip {

  private static LocalStateQueryMessage decode(byte[] wire) {
    return LocalStateQuery.decode(new CborReader(MemorySegment.ofArray(wire)));
  }

  @Test
  void decodeAcceptsImmutableTipTags() {
    // (-) pre-fix both threw "unknown LocalStateQuery message tag"; (+) they decode with the
    // immutable-tip flag set and no point.
    LocalStateQueryMessage acquire = decode(LocalStateQuery.acquireImmutableTip());
    assertInstanceOf(LocalStateQueryMessage.Acquire.class, acquire);
    assertNull(((LocalStateQueryMessage.Acquire) acquire).pointCbor());
    assertTrue(((LocalStateQueryMessage.Acquire) acquire).immutableTip());

    LocalStateQueryMessage reAcquire = decode(LocalStateQuery.reAcquireImmutableTip());
    assertInstanceOf(LocalStateQueryMessage.ReAcquire.class, reAcquire);
    assertNull(((LocalStateQueryMessage.ReAcquire) reAcquire).pointCbor());
    assertTrue(((LocalStateQueryMessage.ReAcquire) reAcquire).immutableTip());
  }

  @Test
  void immutableTipTagsRejectWrongArity() {
    byte[] badAcquire =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(2)
            .writeUInt(10)
            .writeUInt(0)
            .toByteArray();
    assertThrows(ProtocolException.class, () -> decode(badAcquire));
    byte[] badReAcquire =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(2)
            .writeUInt(11)
            .writeUInt(0)
            .toByteArray();
    assertThrows(ProtocolException.class, () -> decode(badReAcquire));
  }

  @Test
  void pointAndImmutableTipAreMutuallyExclusive() {
    byte[] point = new com.zw3rk.bean.cbor.CborWriter().writeArrayHeader(0).toByteArray();
    assertThrows(
        IllegalArgumentException.class, () -> new LocalStateQueryMessage.Acquire(point, true));
    assertThrows(
        IllegalArgumentException.class, () -> new LocalStateQueryMessage.ReAcquire(point, true));
    // (+) the pre-existing 1-arg forms keep meaning "a point (or the volatile tip when null)".
    assertFalse(new LocalStateQueryMessage.Acquire(point).immutableTip());
    assertFalse(new LocalStateQueryMessage.ReAcquire(null).immutableTip());
  }

  @Test
  void defaultHandlerAcceptsTheImmutableTip() {
    LocalStateQueryHandler handler = queryCbor -> queryCbor;
    assertEquals(LocalStateQueryHandler.AcquireOutcome.ACQUIRED, handler.acquireImmutableTip());
  }

  @Test
  @org.junit.jupiter.api.Timeout(20)
  void serverRoutesImmutableTipAcquireToTheHandler() throws Exception {
    // (+) end to end: [10] reaches handler.acquireImmutableTip; a refusal answers MsgFailure(0),
    // an acceptance answers MsgAcquired. Both outcomes were unreachable pre-fix (decode threw).
    assertAcquiredWhenHandlerAccepts(true);
    assertAcquiredWhenHandlerAccepts(false);
  }

  private static void assertAcquiredWhenHandlerAccepts(boolean accept) throws Exception {
    LocalStateQueryHandler handler =
        new LocalStateQueryHandler() {
          @Override
          public byte[] answer(byte[] queryCbor) {
            return queryCbor;
          }

          @Override
          public AcquireOutcome acquireImmutableTip() {
            return accept ? AcquireOutcome.ACQUIRED : AcquireOutcome.POINT_TOO_OLD;
          }
        };
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    try {
      Thread server =
          Thread.ofVirtual()
              .start(new LocalStateQueryServer(serverMux.responderChannel(7), handler)::run);
      MuxChannel channel = clientMux.channel(7);
      channel.send(LocalStateQuery.acquireImmutableTip());
      LocalStateQueryMessage reply = channel.receive(LocalStateQuery::decode);
      if (accept) {
        assertInstanceOf(LocalStateQueryMessage.Acquired.class, reply);
        channel.send(LocalStateQuery.reAcquireImmutableTip());
        assertInstanceOf(
            LocalStateQueryMessage.Acquired.class, channel.receive(LocalStateQuery::decode));
        channel.send(LocalStateQuery.release()); // StAcquired -> StIdle
      } else {
        LocalStateQueryMessage.Failure failure =
            assertInstanceOf(LocalStateQueryMessage.Failure.class, reply);
        assertEquals(0, failure.code());
      }
      // A refused acquire leaves the protocol in StIdle, where MsgRelease is a protocol violation
      // the server answers by closing the mux (racing the next write: "Pipe closed"). Both
      // branches therefore reach StIdle and only then send MsgDone.
      channel.send(LocalStateQuery.done());
      server.interrupt();
    } finally {
      clientMux.close();
      serverMux.close();
    }
  }

  // CN177 (+): at v16+ the version-aware encoders emit [10] / [11].
  @Test
  void cn177_versionAwareEncodersEmitTheImmutableTipMessagesFromV16() {
    assertTrue(
        java.util.Arrays.equals(
            LocalStateQuery.acquireImmutableTip(), LocalStateQuery.acquireImmutableTip(16)));
    assertTrue(
        java.util.Arrays.equals(
            LocalStateQuery.reAcquireImmutableTip(), LocalStateQuery.reAcquireImmutableTip(23)));
  }

  // CN177 (-) and regression: below LocalStateQuery_V2 the reference encoder errors.
  @Test
  void cn177_belowV16TheEncodersRefuse() {
    assertThrows(IllegalArgumentException.class, () -> LocalStateQuery.acquireImmutableTip(15));
    assertThrows(IllegalArgumentException.class, () -> LocalStateQuery.reAcquireImmutableTip(9));
  }
}
