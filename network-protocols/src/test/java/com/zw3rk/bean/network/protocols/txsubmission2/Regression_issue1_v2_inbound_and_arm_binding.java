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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.testkit.HistoricalEraFixtures;
import com.zw3rk.bean.testkit.HistoricalEraFixtures.ChainTx;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * issue#1 review N1 and N2.
 *
 * <ul>
 *   <li>N1: the tx-submission <b>V2</b> inbound carries a body's HardFork arm to the consumer, as
 *       V1 does, so a historical-era tx reaches the mempool's match under its own era.
 *   <li>N2: the body binding checks the arm as well as the hash. Upstream's inbound keys requested
 *       ids by the era-tagged {@code GenTxId} (an {@code NS} over the eras; {@code
 *       HardFork/Combinator/Mempool.hs:527-545} at ouroboros-consensus {@code 0ce94ef21}), so a
 *       body served under another arm than the one requested is a tx that was not requested.
 * </ul>
 */
final class Regression_issue1_v2_inbound_and_arm_binding {

  private static final long MS = 1_000_000L;

  private final List<Mux> muxes = new ArrayList<>();

  @AfterEach
  void tearDown() {
    muxes.forEach(Mux::close);
  }

  private record Received(byte[] tx, int arm) {}

  private static final class Pool implements TxConsumer {
    final List<Received> admitted = new CopyOnWriteArrayList<>();

    @Override
    public boolean hasTx(byte[] id) {
      return false;
    }

    @Override
    public void receive(byte[] tx) {
      admit(tx, Integer.MIN_VALUE);
    }

    @Override
    public void receive(byte[] tx, int arm) {
      admit(tx, arm);
    }

    @Override
    public Verdict admit(byte[] tx) {
      return admit(tx, Integer.MIN_VALUE);
    }

    @Override
    public Verdict admit(byte[] tx, int arm) {
      admitted.add(new Received(tx, arm));
      return Verdict.ACCEPTED;
    }
  }

  private record Session(MuxChannel provider, Thread server, List<ProtocolViolation> flagged) {}

  private Session start(TxInboundLogic logic, Pool pool) throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux client = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux server = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    muxes.add(client);
    muxes.add(server);
    client.start();
    server.start();
    List<ProtocolViolation> flagged = new CopyOnWriteArrayList<>();
    TxSubmission2Server responder =
        new TxSubmission2Server(
            server.responderChannel(MiniProtocolId.TX_SUBMISSION2),
            pool,
            "in 1.1.1.1:1",
            ProtocolViolationLog.counting(flagged::add),
            new TxIngestActivity(System::nanoTime),
            TxSubmission2Server.IdlePolicy.defaults(),
            () -> {},
            false,
            logic);
    Thread t = Thread.ofVirtual().start(responder::run);
    MuxChannel provider = client.channel(MiniProtocolId.TX_SUBMISSION2);
    provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    return new Session(provider, t, flagged);
  }

  private static TxInboundLogic v1() {
    return TxInboundLogic.installed();
  }

  private static TxInboundLogic v2() {
    TxInboundV2Policy d = TxInboundV2Policy.defaults();
    TxInboundV2Policy policy =
        new TxInboundV2Policy(
            10,
            d.maxUnacknowledgedTxIds(),
            d.txsSizeInflightPerPeer(),
            2,
            d.bufferedTxsMinLifetimeNanos(),
            d.scoreRate(),
            d.scoreMax(),
            d.scoreAcceptDecrement(),
            d.interTxSpaceNanos(),
            d.inflightTimeoutNanos(),
            d.maxPeerClaimDelayNanos(),
            20,
            500 * MS,
            0.2,
            d.txTierRotationNanos(),
            d.txSourceRate(),
            d.txSourceWindowNanos(),
            0);
    return new TxInboundLogic(
        TxSubmissionLogicVersion.V2,
        new TxInboundV2Registry(policy, System::nanoTime, 99, l -> false),
        policy.initDelayNanos());
  }

  private static TxSubmission2Message next(MuxChannel provider) {
    return provider.receive(TxSubmission2::decode, 10_000 * MS);
  }

  /** {@code [3, [_ [arm, #6.24(tx)] ]]}. */
  private static byte[] replyTxs(int arm, byte[] tx) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(3)
        .beginIndefiniteArray()
        .writeArrayHeader(2)
        .writeUInt(arm)
        .writeCborInCbor(tx)
        .writeBreak()
        .toByteArray();
  }

  /** Announce {@code t} under {@code announcedArm}, then serve it under {@code servedArm}. */
  private static void offerAndServe(Session s, ChainTx t, int announcedArm, int servedArm) {
    assertInstanceOf(TxSubmission2Message.RequestTxIds.class, next(s.provider()));
    s.provider()
        .send(
            TxSubmission2.encode(
                new TxSubmission2Message.ReplyTxIds(
                    List.of(
                        new TxSubmission2Message.TxIdAndSize(
                            t.txId(),
                            TxSubmission2.advertisedTxSize(t.tx().length),
                            announcedArm)))));
    TxSubmission2Message.RequestTxs request =
        assertInstanceOf(TxSubmission2Message.RequestTxs.class, next(s.provider()));
    assertArrayEquals(t.txId(), request.txIds().get(0));
    assertEquals(announcedArm, request.eraOf(0), "requested back under the announced arm");
    s.provider().send(replyTxs(servedArm, t.tx()));
  }

  private static void awaitAdmitted(Pool pool) throws InterruptedException {
    for (int i = 0; i < 300 && pool.admitted.isEmpty(); i++) {
      Thread.sleep(20);
    }
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) N1: the V2 inbound hands a historical body to the mempool with its arm")
  void v2CarriesTheArm() throws Exception {
    ChainTx t = HistoricalEraFixtures.chainTx("babbage-spender");
    Pool pool = new Pool();
    Session s = start(v2(), pool);
    offerAndServe(s, t, 5, 5);
    awaitAdmitted(pool);
    assertEquals(1, pool.admitted.size(), "the body is submitted: " + s.flagged());
    assertArrayEquals(t.tx(), pool.admitted.get(0).tx());
    assertEquals(5, pool.admitted.get(0).arm(), "under the Babbage arm, not -1");
    assertTrue(s.flagged().isEmpty(), s.flagged().toString());
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) N2, V1: a body served under another arm than requested was not requested")
  void v1RefusesAnArmSwap() throws Exception {
    ChainTx t = HistoricalEraFixtures.chainTx("babbage-spender");
    Pool pool = new Pool();
    Session s = start(v1(), pool);
    offerAndServe(s, t, 5, 4);
    s.server().join(TimeUnit.SECONDS.toMillis(10));
    assertFalse(s.server().isAlive(), "the responder ends");
    assertEquals(1, s.flagged().size(), s.flagged().toString());
    assertTrue(pool.admitted.isEmpty(), "and the body is not delivered");
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) N2, V2: a body served under another arm than requested is TxNotRequested")
  void v2RefusesAnArmSwap() throws Exception {
    ChainTx t = HistoricalEraFixtures.chainTx("babbage-spender");
    Pool pool = new Pool();
    Session s = start(v2(), pool);
    offerAndServe(s, t, 5, 4);
    s.server().join(TimeUnit.SECONDS.toMillis(10));
    assertFalse(s.server().isAlive(), "the responder ends");
    assertEquals(1, s.flagged().size(), s.flagged().toString());
    assertTrue(s.flagged().get(0).detail().contains("not requested"), s.flagged().get(0).detail());
    assertTrue(pool.admitted.isEmpty(), "and the body is not delivered");
  }
}
