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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * BEAN-AR2-20260818-12/-13/-14 — the tx-ingest <b>conviction machinery, over a real bearer</b>.
 *
 * <ul>
 *   <li><b>-12</b> The conviction counter added by BEAN-AR-20260818-17 was write-only: both
 *       production sites increment it and nothing read it, so a conviction — which permanently
 *       removes an ingest source on an inbound link, because the stock peer that dialled us never
 *       re-initiates its provider role — was indistinguishable from an ordinary hangup in every
 *       operator surface.
 *   <li><b>-13</b> The peer-relative conviction arm had no process-wide rate limit, so one peer
 *       trickling valid transactions kept {@code anotherSessionFedWithin} true and every
 *       quiet-but-honest session that had ever been fed was convicted inside one poll slice.
 *   <li><b>-14</b> {@code OwnerCallbackFailure} was caught with a comment and nothing else. A
 *       persistent owner-side fault (the mempool bug class) then ended ingest on every peer in turn
 *       with zero attribution — the "nothing on the node said so" shape of the 50.5 h incident.
 * </ul>
 *
 * <p>The assertions are on counters, log content and thread liveness — never on how long anything
 * took.
 */
final class Regression_ar2_txsub2_conviction_attribution {

  private static final long MS = 1_000_000L;

  /**
   * Peer-relative window (and therefore the conviction cooldown) of 5 s against a 25 ms poll slice.
   * Pre-fix every eligible session was convicted within one slice of the first; the assertion below
   * waits far less than one cooldown, so it holds with a wide margin under scheduling noise.
   */
  private static final TxSubmission2Server.IdlePolicy PEER_RELATIVE =
      new TxSubmission2Server.IdlePolicy(60_000 * MS, 5_000 * MS, 0L, 25 * MS);

  private final List<Link> links = new ArrayList<>();

  @AfterEach
  void tearDown() {
    for (Link link : links) {
      link.close();
    }
  }

  // -- AR2-12 + AR2-13 -------------------------------------------------------------------------

  @Test
  @Timeout(120)
  void oneTricklingPeerCannotStripEveryQuietIngestSourceAndTheLossIsCounted() throws Exception {
    TxIngestActivity activity = new TxIngestActivity(System::nanoTime);
    AtomicBoolean feeding = new AtomicBoolean(true);

    // The malicious (or merely busy) peer: it keeps delivering, which is the whole evidence the
    // peer-relative arm consults about every OTHER session.
    Link feederLink = link("feeder", holdEverything(), activity, PEER_RELATIVE, () -> {});
    Thread feeder = feeder(feederLink.provider, feeding);

    // Four honest peers whose mempools have simply had nothing for us since their one answer.
    int quiet = 4;
    List<Link> silent = new ArrayList<>();
    for (int i = 0; i < quiet; i++) {
      silent.add(fedThenSilent("quiet-" + i, activity, PEER_RELATIVE, activity::recordConviction));
    }

    try {
      assertTrue(
          await(() -> activity.convictedSessions() >= 1, 60_000), "a verdict is still passed");

      // Well inside one cooldown window: pre-fix every one of the four was already gone by here.
      Thread.sleep(1_500);

      assertTrue(
          activity.convictedSessions() < quiet,
          "one peer trickling transactions must not strip every quiet ingest source; "
              + activity.convictedSessions()
              + " of "
              + quiet
              + " were convicted");
      assertTrue(
          activity.convictedSessions() <= activity.totals().closedSessions(),
          "a conviction always ends its session, so convictions can never outrun terminations");
      assertTrue(
          activity.describe().contains("convicted="),
          "the loss must be attributable in the operator line, not read as ordinary churn: "
              + activity.describe());
      assertTrue(
          silent.stream().anyMatch(l -> l.server.isAlive()),
          "…and at least one quiet peer still has its ingest responder");
    } finally {
      feeding.set(false);
      feeder.join(5_000);
    }
  }

  // -- AR2-14 ----------------------------------------------------------------------------------

  @Test
  @Timeout(60)
  void aFailingOwnerCallbackIsNamedInTheLogAndStillNotBlamedOnThePeer() throws Exception {
    // The owner capability (the mempool) throws. Ending this responder is correct — we cannot admit
    // transactions — but it must not be silent: the same fault ends ingest on EVERY peer in turn,
    // and pre-fix the only trace was the session count quietly dropping.
    ProtocolViolationLog violations = ProtocolViolationLog.counting(ignored -> {});
    TxConsumer failingOwner =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            throw new IllegalStateException("mempool index unavailable");
          }

          @Override
          public void receive(byte[] tx) {}
        };

    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    PrintStream original = System.err;
    Link link;
    try {
      System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
      link =
          link(
              "in/198.51.100.9:3001",
              failingOwner,
              new TxIngestActivity(System::nanoTime),
              PEER_RELATIVE,
              violations,
              () -> {});
      link.provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
      assertInstanceOf(
          TxSubmission2Message.RequestTxIds.class, link.provider.receive(TxSubmission2::decode));
      link.provider.send(
          TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(tx(5))))));

      link.server.join(20_000);
    } finally {
      System.setErr(original);
    }

    assertFalse(link.server.isAlive(), "the responder still ends — it cannot admit anything");
    String log = captured.toString(StandardCharsets.UTF_8);
    assertTrue(
        log.contains("tx-submission2") && log.contains("mempool index unavailable"),
        "a persistent owner-side fault must name itself in the log instead of ending ingest on"
            + " every peer silently; stderr was: "
            + log);
    assertEquals(
        0, violations.total(), "…and it is still explicitly NOT attributed to the peer (unchanged)");
  }

  // -- harness ---------------------------------------------------------------------------------

  private static boolean await(java.util.function.BooleanSupplier condition, long millis)
      throws InterruptedException {
    long deadline = System.nanoTime() + millis * MS;
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return true;
      }
      Thread.sleep(10);
    }
    return condition.getAsBoolean();
  }

  /** A consumer that admits nothing and never blocks — the ingest sink is not what is under test. */
  private static TxConsumer holdEverything() {
    List<byte[]> sink = new CopyOnWriteArrayList<>();
    return new TxConsumer() {
      @Override
      public boolean hasTx(byte[] txId) {
        return false;
      }

      @Override
      public void receive(byte[] tx) {
        sink.add(tx);
      }
    };
  }

  /** A peer that answers every RequestTxIds promptly, i.e. a demonstrably live tx-ingest session. */
  private static Thread feeder(MuxChannel provider, AtomicBoolean running) {
    return Thread.ofVirtual()
        .start(
            () -> {
              try {
                provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
                int n = 0;
                while (running.get()) {
                  provider.receive(TxSubmission2::decode); // RequestTxIds
                  provider.send(
                      TxSubmission2.encode(
                          new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(tx(++n))))));
                  provider.receive(TxSubmission2::decode); // RequestTxs
                  provider.send(
                      TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx(n)))));
                  Thread.sleep(20);
                }
              } catch (RuntimeException | InterruptedException ended) {
                // the test finished and closed the bearer
              }
            });
  }

  /** A peer that opens the protocol, answers exactly one request, and then goes silent. */
  private Link fedThenSilent(
      String peer, TxIngestActivity activity, TxSubmission2Server.IdlePolicy policy, Runnable onDead)
      throws IOException {
    Link link = link(peer, holdEverything(), activity, policy, onDead);
    link.provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, link.provider.receive(TxSubmission2::decode));
    link.provider.send(
        TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of(idAndSize(tx(1))))));
    assertInstanceOf(
        TxSubmission2Message.RequestTxs.class, link.provider.receive(TxSubmission2::decode));
    link.provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx(1)))));
    assertInstanceOf(
        TxSubmission2Message.RequestTxIds.class, link.provider.receive(TxSubmission2::decode));
    return link;
  }

  private record Link(Mux clientMux, Mux serverMux, MuxChannel provider, Thread server) {
    void close() {
      clientMux.close();
      serverMux.close();
    }
  }

  private Link link(
      String peer,
      TxConsumer consumer,
      TxIngestActivity activity,
      TxSubmission2Server.IdlePolicy policy,
      Runnable onDead)
      throws IOException {
    return link(peer, consumer, activity, policy, ProtocolViolationLog.shared(), onDead);
  }

  private Link link(
      String peer,
      TxConsumer consumer,
      TxIngestActivity activity,
      TxSubmission2Server.IdlePolicy policy,
      ProtocolViolationLog violations,
      Runnable onDead)
      throws IOException {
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
                        consumer,
                        peer,
                        violations,
                        activity,
                        policy,
                        onDead)
                    ::run);
    Link link =
        new Link(clientMux, serverMux, clientMux.channel(MiniProtocolId.TX_SUBMISSION2), server);
    links.add(link);
    return link;
  }

  private static byte[] tx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static TxSubmission2Message.TxIdAndSize idAndSize(byte[] tx) {
    CborReader reader = new CborReader(MemorySegment.ofArray(tx));
    reader.readArrayHeader();
    byte[] txId = Blake2b.hash256(reader.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    return new TxSubmission2Message.TxIdAndSize(txId, TxSubmission2.txWireSize(tx.length));
  }
}
