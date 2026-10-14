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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * C32: an Acquire of a point the handler does not serve is answered with {@code MsgFailure}, never
 * {@code MsgAcquired} followed by answers from another state. Rule: ouroboros-network {@code
 * Ouroboros.Network.Protocol.LocalStateQuery.Type} (MsgFailure is the reply to MsgAcquire /
 * MsgReAcquire, {@code AcquireFailurePointTooOld} = 0, {@code AcquireFailurePointNotOnChain} = 1)
 * and ouroboros-consensus {@code LocalStateQuery/Server.hs} (acquire fails when the point is not in
 * the volatile window). Not in the cardano-ledger pins: the rule lives in the consensus layer.
 */
final class LocalStateQueryAcquirePointTest {

  private static final int LOCAL_STATE_QUERY = 7;

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) clientMux.close();
    if (serverMux != null) serverMux.close();
  }

  private static byte[] point(long slot) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(slot)
        .writeBytes(new byte[32])
        .toByteArray();
  }

  /** Serves only slot 100; the answer is a fixed marker so a wrong-state answer is visible. */
  private MuxChannel start() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    LocalStateQueryHandler handler =
        new LocalStateQueryHandler() {
          @Override
          public byte[] answer(byte[] queryCbor) {
            return new CborWriter().writeUInt(100).toByteArray();
          }

          @Override
          public AcquireOutcome acquire(byte[] pointCbor) {
            if (java.util.Arrays.equals(pointCbor, point(100))) return AcquireOutcome.ACQUIRED;
            return java.util.Arrays.equals(pointCbor, point(5))
                ? AcquireOutcome.POINT_TOO_OLD
                : AcquireOutcome.POINT_NOT_ON_CHAIN;
          }
        };
    Thread.ofVirtual()
        .start(
            new LocalStateQueryServer(serverMux.responderChannel(LOCAL_STATE_QUERY), handler)::run);
    return clientMux.channel(LOCAL_STATE_QUERY);
  }

  @Test
  @Timeout(20)
  void anAcquireOfAnOtherPointIsRefusedWithTheFailureReason() throws IOException {
    MuxChannel ch = start();
    ch.send(LocalStateQuery.acquire(point(5)));
    assertEquals(
        0,
        assertInstanceOf(LocalStateQueryMessage.Failure.class, ch.receive(LocalStateQuery::decode))
            .code());
    ch.send(LocalStateQuery.acquire(point(7)));
    assertEquals(
        1,
        assertInstanceOf(LocalStateQueryMessage.Failure.class, ch.receive(LocalStateQuery::decode))
            .code());
    // After a failure the client is Idle: a Query is a protocol violation, the connection ends.
  }

  @Test
  @Timeout(20)
  void aFailedReAcquireReleasesTheEarlierAcquisition() throws IOException {
    MuxChannel ch = start();
    ch.send(LocalStateQuery.acquire(point(100)));
    assertInstanceOf(LocalStateQueryMessage.Acquired.class, ch.receive(LocalStateQuery::decode));
    ch.send(LocalStateQuery.reAcquire(point(7)));
    assertInstanceOf(LocalStateQueryMessage.Failure.class, ch.receive(LocalStateQuery::decode));
    ch.send(LocalStateQuery.acquire(point(100)));
    assertInstanceOf(LocalStateQueryMessage.Acquired.class, ch.receive(LocalStateQuery::decode));
  }

  @Test
  @Timeout(20)
  void theServedPointAndTheVolatileTipStillAcquireAndAnswer() throws IOException {
    MuxChannel ch = start();
    ch.send(LocalStateQuery.acquire(point(100)));
    assertInstanceOf(LocalStateQueryMessage.Acquired.class, ch.receive(LocalStateQuery::decode));
    ch.send(LocalStateQuery.query(new CborWriter().writeUInt(1).toByteArray()));
    assertArrayEquals(
        new CborWriter().writeUInt(100).toByteArray(),
        assertInstanceOf(LocalStateQueryMessage.Result.class, ch.receive(LocalStateQuery::decode))
            .resultCbor());
    ch.send(LocalStateQuery.release());
    ch.send(LocalStateQuery.acquireVolatileTip());
    assertInstanceOf(LocalStateQueryMessage.Acquired.class, ch.receive(LocalStateQuery::decode));
  }
}
