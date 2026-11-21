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
package com.zw3rk.bean.network.protocols.txsubmission2.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.era.GenTxWire;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import com.zw3rk.bean.testkit.HistoricalEraFixtures;
import com.zw3rk.bean.testkit.HistoricalEraFixtures.ChainTx;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * issue#1: a peer that announces and serves a historical-era transaction no longer ends bean's
 * TxSubmission2 responder. The txid is requested back under its own arm (byte-exact, Byron's nested
 * form included), the body reaches the consumer with that arm, and no violation is charged —
 * upstream decodes both and lets the mempool judge the tx ({@code NodeKernel.hs:932-954} at {@code
 * 0ce94ef21}).
 */
final class Regression_issue1_historical_arm_reaches_the_consumer {

  private final List<Mux> muxes = new ArrayList<>();

  @AfterEach
  void tearDown() {
    muxes.forEach(Mux::close);
  }

  private record Received(byte[] tx, int arm) {}

  private record Session(
      MuxChannel provider,
      Thread thread,
      List<Received> received,
      List<ProtocolViolation> charged) {}

  private Session start() throws IOException {
    List<Received> received = new CopyOnWriteArrayList<>();
    List<ProtocolViolation> charged = new CopyOnWriteArrayList<>();
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] tx) {
            received.add(new Received(tx, Integer.MIN_VALUE));
          }

          @Override
          public void receive(byte[] tx, int arm) {
            received.add(new Received(tx, arm));
          }
        };
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    muxes.add(clientMux);
    muxes.add(serverMux);
    clientMux.start();
    serverMux.start();
    TxSubmission2Server server =
        new TxSubmission2Server(
            serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
            consumer,
            "historical-peer",
            ProtocolViolationLog.counting(charged::add));
    Thread t = Thread.ofVirtual().start(server::run);
    return new Session(clientMux.channel(MiniProtocolId.TX_SUBMISSION2), t, received, charged);
  }

  private static byte[] replyTxsOf(ChainTx t) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    byte[] head = HexFormat.of().parseHex("82039f");
    o.write(head, 0, head.length);
    byte[] genTx =
        t.era() == 0
            ? concat(HexFormat.of().parseHex("82008200"), t.tx())
            : new com.zw3rk.bean.cbor.CborWriter()
                .writeArrayHeader(2)
                .writeUInt(t.era())
                .writeCborInCbor(t.tx())
                .toByteArray();
    o.write(genTx, 0, genTx.length);
    o.write(0xff);
    return o.toByteArray();
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  @Test
  @Timeout(60)
  @DisplayName(
      "(+) a Byron, a Babbage and a Shelley tx are requested under their arm and delivered")
  void historicalArmsAreRequestedAndDelivered() throws Exception {
    for (String label : List.of("byron-tx", "babbage-spender", "shelley-payment")) {
      ChainTx t = HistoricalEraFixtures.chainTx(label);
      Session s = start();
      byte[] payload = t.era() == 0 ? concat(HexFormat.of().parseHex("8200"), t.tx()) : t.tx();
      int arm = t.era() == 0 ? GenTxWire.byronArm(0) : t.era();
      s.provider().send(TxSubmission2.encode(new TxSubmission2Message.Init()));
      assertInstanceOf(
          TxSubmission2Message.RequestTxIds.class, s.provider().receive(TxSubmission2::decode));
      s.provider()
          .send(
              TxSubmission2.encode(
                  new TxSubmission2Message.ReplyTxIds(
                      List.of(
                          new TxSubmission2Message.TxIdAndSize(
                              t.txId(), TxSubmission2.advertisedTxSize(payload.length), arm)))));
      TxSubmission2Message.RequestTxs request =
          assertInstanceOf(
              TxSubmission2Message.RequestTxs.class, s.provider().receive(TxSubmission2::decode));
      assertArrayEquals(
          t.txId(), request.txIds().get(0), label + ": the advertised id is requested");
      assertEquals(arm, request.eraOf(0), label + ": under its own arm");
      s.provider().send(replyTxsOf(t));
      for (int i = 0; i < 300 && s.received().isEmpty(); i++) {
        Thread.sleep(20);
      }
      assertEquals(1, s.received().size(), label + ": the body is delivered");
      assertArrayEquals(payload, s.received().get(0).tx(), label + ": verbatim");
      assertEquals(arm, s.received().get(0).arm(), label + ": with its arm");
      assertTrue(s.charged().isEmpty(), label + ": and no violation is charged: " + s.charged());
      assertTrue(s.thread().isAlive(), label + ": the responder keeps running");
    }
  }
}
