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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (BEAN-ADR-20260817-22): a tx-ingest metric series must not be minted per accepted TCP
 * connection.
 *
 * <p>{@code RelayServer.serve} labels an inbound peer {@code "inbound:" +
 * socket.getRemoteSocketAddress()}, which carries the peer's <b>ephemeral source port</b>. That is
 * exactly right for the operator log and for violation attribution — it is what distinguishes two
 * concurrent connections from one host — and exactly wrong for a metric label. Used as a label it
 * makes each of the three {@code bean_txsub2_ingest_*} families mint a fresh, short-lived time
 * series on every redial: unbounded cardinality on a public relay, and no series that spans the
 * reconnect, so the very churn an operator needs to see is invisible in the one place they look.
 *
 * <p>The session therefore carries both: {@link TxIngestActivity.Session#peer()} keeps the full
 * connection identity, and {@link TxIngestActivity.Session#label()} — what the exporter labels by —
 * is stable across the redial.
 */
final class Regression_txsub2_ingest_metric_label {

  private static final long MS = 1_000_000L;

  /**
   * Every deadline disabled but the poll slice: the peer in this test never speaks, and we want the
   * session to stay parked-and-registered so the registry can be inspected.
   */
  private static final TxSubmission2Server.IdlePolicy NO_DEADLINE =
      new TxSubmission2Server.IdlePolicy(0L, 0L, 0L, 25 * MS);

  private final List<Link> links = new ArrayList<>();

  @AfterEach
  void tearDown() {
    for (Link link : links) {
      link.close();
    }
  }

  @Test
  @Timeout(30)
  void everyRedialFromOnePeerReportsUnderOneMetricSeries() throws Exception {
    TxIngestActivity activity = new TxIngestActivity(System::nanoTime);

    // Two connections from the same host, as a relay sees them: same IP, different ephemeral port.
    Link first = link("inbound:/20.0.0.11:51234", activity);
    TxIngestActivity.Sample one = awaitOneSession(activity);
    first.close();
    awaitNoSession(activity);

    Link second = link("inbound:/20.0.0.11:51999", activity);
    TxIngestActivity.Sample two = awaitOneSession(activity);

    assertNotEquals(
        one.peer(),
        two.peer(),
        "the full connection identity must still separate the two connections");
    assertEquals(
        "inbound:/20.0.0.11",
        one.label(),
        "the exported series must be labelled by something the redial shares — not by the port");
    assertEquals(one.label(), two.label(), "a redial must land on the SAME series, not a new one");
    assertTrue(second.serverAlive(), "the session is still live; nothing above ended it");
  }

  /**
   * The per-connection detail the label gives up is not lost: it stays in the operator log line,
   * which is where "which of this host's two connections is the wedged one" belongs.
   */
  @Test
  @Timeout(30)
  void thePerConnectionDetailSurvivesInTheOperatorLogLine() throws Exception {
    TxIngestActivity activity = new TxIngestActivity(System::nanoTime);
    link("inbound:/20.0.0.11:51234", activity);
    awaitOneSession(activity);

    String described = activity.describe();
    assertTrue(described.contains("inbound:/20.0.0.11:51234"), described);
    assertTrue(described.contains("1 sessions"), described);
  }

  // -- harness ---------------------------------------------------------------------------------

  private TxIngestActivity.Sample awaitOneSession(TxIngestActivity activity) {
    long deadline = System.nanoTime() + 10_000L * MS;
    while (System.nanoTime() < deadline) {
      List<TxIngestActivity.Sample> samples = activity.samples();
      if (samples.size() == 1) {
        return samples.get(0);
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("no tx-ingest session registered within 10 s");
  }

  private void awaitNoSession(TxIngestActivity activity) {
    long deadline = System.nanoTime() + 10_000L * MS;
    while (System.nanoTime() < deadline) {
      if (activity.samples().isEmpty()) {
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("the closed session never deregistered");
  }

  private record Link(Mux clientMux, Mux serverMux, Thread server) {
    void close() {
      clientMux.close();
      serverMux.close();
    }

    boolean serverAlive() {
      return server.isAlive();
    }
  }

  /** A TxSubmission2 responder on a piped bearer whose peer never speaks. */
  private Link link(String peer, TxIngestActivity activity) throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread server =
        Thread.ofVirtual()
            .name("serve-txsub-" + peer)
            .start(
                new TxSubmission2Server(
                        serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                        neverAsked(),
                        peer,
                        ProtocolViolationLog.shared(),
                        activity,
                        NO_DEADLINE)
                    ::run);
    Link link = new Link(clientMux, serverMux, server);
    links.add(link);
    return link;
  }

  private static TxConsumer neverAsked() {
    return new TxConsumer() {
      @Override
      public boolean hasTx(byte[] txId) {
        throw new AssertionError("the peer never speaks in this test");
      }

      @Override
      public void receive(byte[] tx) {
        throw new AssertionError("the peer never speaks in this test");
      }
    };
  }
}
