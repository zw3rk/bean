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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC58 follow-up: upstream's inbound governor restarts a responder after the peer ends its
 * mini-protocol cleanly ({@code MiniProtocolTerminated … Right _ -> runResponder},
 * ouroboros-network 1.2.0.0 {@code InboundGovernor.hs:409-440}) — what a peer that demotes us
 * hot→warm (MsgDone on ChainSync/BlockFetch/TxSubmission2) and later re-promotes us relies on. bean
 * started each responder once per connection: a ChainSync MsgDone collapsed the whole bearer
 * (MUX-W2), and a TxSubmission2 MsgDone left tx ingest from that peer dead for good.
 */
final class Regression_hc58_responder_restarts_after_clean_termination {

  private static final long MAGIC = 2L;
  private static final long READ_NANOS = 5_000_000_000L;

  private static ChainReader emptyReader() {
    Tip tip = new Tip(Point.ORIGIN, 0);
    return new ChainReader() {
      @Override
      public Tip tip() {
        return tip;
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static final TxConsumer CONSUMER =
      new TxConsumer() {
        @Override
        public boolean hasTx(byte[] txId) {
          return false;
        }

        @Override
        public void receive(byte[] tx) {}
      };

  private static Mux connect(RelayServer relay, Socket socket) throws Exception {
    socket.connect(LoopbackBind.address(relay.port()), 5_000);
    Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
    mux.start();
    assertInstanceOf(
        HandshakeResult.Accepted.class,
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
    return mux;
  }

  /** (−) ChainSync: MsgDone, then a fresh FindIntersect on the same connection is answered. */
  @Test
  @Timeout(30)
  void chainSyncIsServedAgainAfterTheClientsDone() throws Exception {
    try (RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader())) {
      relay.start();
      try (Socket socket = new Socket()) {
        Mux mux = connect(relay, socket);
        MuxChannel cs = mux.channel(MiniProtocolId.CHAIN_SYNC);
        cs.send(ChainSync.findIntersect(List.of(Point.ORIGIN)));
        assertInstanceOf(
            ChainSyncMessage.IntersectNotFound.class, cs.receive(ChainSync::decode, READ_NANOS));
        cs.send(ChainSync.done()); // the peer demotes us: its ChainSync client stops
        Thread.sleep(300);
        cs.send(ChainSync.findIntersect(List.of(Point.ORIGIN))); // … and re-promotes us
        assertInstanceOf(
            ChainSyncMessage.IntersectNotFound.class,
            cs.receive(ChainSync::decode, READ_NANOS),
            "the restarted responder answers on the same connection");
        assertFalse(mux.isClosed(), "a clean MsgDone no longer collapses the bearer");
        mux.close();
      }
    }
  }

  /** (−) TxSubmission2: MsgDone, then a new MsgInit gets a new MsgRequestTxIds. */
  @Test
  @Timeout(30)
  void txSubmissionIsPulledAgainAfterTheProvidersDone() throws Exception {
    try (RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader(), CONSUMER)) {
      relay.start();
      try (Socket socket = new Socket()) {
        Mux mux = connect(relay, socket);
        MuxChannel tx = mux.channel(MiniProtocolId.TX_SUBMISSION2);
        tx.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
        assertInstanceOf(
            TxSubmission2Message.RequestTxIds.class, tx.receive(TxSubmission2::decode, READ_NANOS));
        tx.send(TxSubmission2.encode(new TxSubmission2Message.Done())); // answers the blocking req
        Thread.sleep(300);
        tx.send(TxSubmission2.encode(new TxSubmission2Message.Init())); // the provider returns
        assertInstanceOf(
            TxSubmission2Message.RequestTxIds.class,
            tx.receive(TxSubmission2::decode, READ_NANOS),
            "tx ingest from this peer resumes");
        mux.close();
      }
    }
  }

  /** (+) A protocol violation still ends the connection (MUX-W2), with no restart. */
  @Test
  @Timeout(30)
  void aViolationStillCollapsesTheBearer() throws Exception {
    try (RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader())) {
      relay.start();
      try (Socket socket = new Socket()) {
        Mux mux = connect(relay, socket);
        MuxChannel cs = mux.channel(MiniProtocolId.CHAIN_SYNC);
        cs.send(ChainSync.rollBackward(Point.ORIGIN, new Tip(Point.ORIGIN, 0))); // server-only msg
        assertThrows(MuxException.class, () -> cs.receive(ChainSync::decode, READ_NANOS));
        for (int i = 0; i < 50 && !mux.isClosed(); i++) {
          Thread.sleep(100);
        }
        assertTrue(mux.isClosed(), "the relay tore the connection down");
      }
    }
  }
}
