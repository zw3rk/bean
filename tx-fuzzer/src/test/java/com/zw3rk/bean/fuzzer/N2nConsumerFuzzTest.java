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
package com.zw3rk.bean.fuzzer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message.ReplyTxIds;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message.ReplyTxs;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message.RequestTxIds;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message.RequestTxs;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message.TxIdAndSize;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N2N protocol-mechanics fuzzing of bean's TxSubmission2 <em>consumer</em> ({@link
 * TxSubmission2Server}) — the side that pulls a peer's mempool into ours. We act as a <b>malicious
 * provider</b> over a loopback mux and assert the consumer's invariants against an adversarial
 * peer, which the in-process {@link MempoolOracleTest} (a direct {@code admit} call) cannot reach:
 *
 * <ul>
 *   <li>it never admits a fundamentally-invalid transaction the peer delivers;
 *   <li>it never hangs or crashes the JVM — a protocol violation (over-window flood, over-reply,
 *       wrong message) ends the consumer with a clean {@link
 *       com.zw3rk.bean.network.protocols.ProtocolException}, tearing the connection down.
 * </ul>
 */
final class N2nConsumerFuzzTest {

  private Mux beanMux;
  private Mux peerMux;

  @AfterEach
  void tearDown() {
    if (beanMux != null) {
      beanMux.close();
    }
    if (peerMux != null) {
      peerMux.close();
    }
  }

  /**
   * A loopback harness: bean's consumer on one mux, our adversarial provider channel on the other.
   */
  private final class Harness {
    final Mempool mempool = Mempool.witnessesValid(8L << 20);
    final MuxChannel provider; // our (malicious) initiator channel
    final AtomicReference<Throwable> consumerError = new AtomicReference<>();
    final CountDownLatch consumerDone = new CountDownLatch(1);

    Harness() throws Exception {
      PipedInputStream beanIn = new PipedInputStream(1 << 16);
      PipedInputStream peerIn = new PipedInputStream(1 << 16);
      beanMux = new Mux(new StreamBearer(beanIn, new PipedOutputStream(peerIn)));
      peerMux = new Mux(new StreamBearer(peerIn, new PipedOutputStream(beanIn)));
      beanMux.start();
      peerMux.start();

      TxConsumer consumer =
          new TxConsumer() {
            @Override
            public boolean hasTx(byte[] txId) {
              return mempool.hasTx(txId);
            }

            @Override
            public void receive(byte[] tx) {
              mempool.admit(tx); // the real strict admission path
            }
          };
      var server =
          new TxSubmission2Server(
              beanMux.responderChannel(MiniProtocolId.TX_SUBMISSION2), consumer);
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  server.run();
                } catch (Throwable t) {
                  consumerError.set(t);
                } finally {
                  consumerDone.countDown();
                }
              });
      provider = peerMux.channel(MiniProtocolId.TX_SUBMISSION2);
    }

    void send(TxSubmission2Message m) {
      provider.send(TxSubmission2.encode(m));
    }

    TxSubmission2Message recv() {
      return provider.receive(TxSubmission2::decode);
    }

    /** Wait for the consumer thread to terminate (a clean teardown, not a hang). */
    boolean consumerTerminated() throws InterruptedException {
      return consumerDone.await(10, TimeUnit.SECONDS);
    }
  }

  private static byte[] randomTxId(Random rng) {
    byte[] id = new byte[32];
    rng.nextBytes(id);
    return id;
  }

  private record BoundBody(byte[] txId, byte[] cbor) {}

  private static BoundBody bindableBody(byte[] standaloneTx) {
    try {
      CborReader reader = new CborReader(MemorySegment.ofArray(standaloneTx));
      long arity = reader.readArrayHeader();
      if (arity != 3 && arity != 4) {
        return null;
      }
      byte[] body = reader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      return new BoundBody(Blake2b.hash256(body), standaloneTx);
    } catch (RuntimeException malformed) {
      return null;
    }
  }

  // ---- Scenario A: a provider that floods more txids than the requested window is torn down. ----
  @Test
  @Timeout(30)
  void overWindowTxIdFloodIsTornDownNotProcessed() throws Exception {
    Harness h = new Harness();
    h.send(new TxSubmission2Message.Init());
    assertTrue(h.recv() instanceof RequestTxIds, "consumer opens with RequestTxIds");

    Random rng = new Random(1);
    List<TxIdAndSize> flood = new ArrayList<>();
    for (int i = 0; i < 200; i++) { // far over MAX_UNACKED (10)
      flood.add(new TxIdAndSize(randomTxId(rng), 100));
    }
    h.send(new ReplyTxIds(flood));

    assertTrue(
        h.consumerTerminated(), "the consumer must tear down on an over-window flood, not hang");
    assertEquals(0, h.mempool.size(), "nothing from a rejected flood reaches the mempool");
  }

  // ---- Scenario B: adversarial (invalid) txs delivered within a valid protocol window are
  // admit-rejected — never admitted — and the consumer keeps serving. ----
  @Test
  @Timeout(30)
  void bindableAdversarialTxsDeliveredInWindowAreNeverAdmitted() throws Exception {
    Harness h = new Harness();
    List<BoundBody> invalidTxs = new ArrayList<>();
    for (AdversarialTx t : ConwayTxFuzzer.corpus()) {
      if (t.expect() == AdversarialTx.Expect.REJECT_ANY) {
        BoundBody body = bindableBody(t.cbor());
        if (body != null) {
          invalidTxs.add(body);
        }
      }
    }

    h.send(new TxSubmission2Message.Init());
    // Deliver the invalid txs in windows of MAX_UNACKED (10).
    int i = 0;
    while (i < invalidTxs.size()) {
      assertTrue(h.recv() instanceof RequestTxIds, "expected RequestTxIds");
      int batch = Math.min(10, invalidTxs.size() - i);
      List<TxIdAndSize> announce = new ArrayList<>();
      for (int j = 0; j < batch; j++) {
        BoundBody body = invalidTxs.get(i + j);
        announce.add(new TxIdAndSize(body.txId(), TxSubmission2.txWireSize(body.cbor().length)));
      }
      h.send(new ReplyTxIds(announce));
      // The consumer doesn't already hold these (fresh ids) so it requests them all.
      RequestTxs req = (RequestTxs) h.recv();
      List<byte[]> reply = new ArrayList<>();
      for (int j = 0; j < req.txIds().size(); j++) {
        reply.add(invalidTxs.get(i + j).cbor());
      }
      h.send(new ReplyTxs(reply));
      i += batch;
    }
    assertTrue(h.recv() instanceof RequestTxIds, "expected the next RequestTxIds");
    h.send(new TxSubmission2Message.Done());

    assertTrue(h.consumerTerminated(), "the consumer ends cleanly on Done");
    assertEquals(
        0, h.mempool.size(), "no fundamentally-invalid tx pulled over N2N is ever admitted");
  }

  @Test
  @Timeout(30)
  void undecodableTxBodyIsTornDownAndNeverAdmitted() throws Exception {
    byte[] malformed =
        ConwayTxFuzzer.corpus().stream()
            .filter(tx -> tx.expect() == AdversarialTx.Expect.REJECT_ANY)
            .map(AdversarialTx::cbor)
            .filter(tx -> bindableBody(tx) == null)
            .findFirst()
            .orElseThrow();
    Harness h = new Harness();

    h.send(new TxSubmission2Message.Init());
    assertTrue(h.recv() instanceof RequestTxIds, "expected RequestTxIds");
    h.send(new ReplyTxIds(List.of(new TxIdAndSize(randomTxId(new Random(2)), malformed.length))));
    assertTrue(h.recv() instanceof RequestTxs, "expected RequestTxs");
    h.send(new ReplyTxs(List.of(malformed)));

    assertTrue(
        h.consumerTerminated(), "an undecodable body is a peer violation, not an admission result");
    assertEquals(0, h.mempool.size(), "the malformed body never reaches the mempool");
  }

  // ---- Scenario C: replying with more transactions than requested is torn down. ----
  @Test
  @Timeout(30)
  void overReplyMoreTxsThanRequestedIsTornDown() throws Exception {
    Harness h = new Harness();
    Random rng = new Random(3);
    h.send(new TxSubmission2Message.Init());
    assertTrue(h.recv() instanceof RequestTxIds);
    h.send(new ReplyTxIds(List.of(new TxIdAndSize(randomTxId(rng), 10))));
    RequestTxs req = (RequestTxs) h.recv();
    // We were asked for req.txIds().size() (1); reply with 3.
    h.send(
        new ReplyTxs(
            List.of(
                TxTemplates.validBaseline(TxTemplates.GOOD_FEE),
                TxTemplates.validBaseline(TxTemplates.GOOD_FEE),
                TxTemplates.validBaseline(TxTemplates.GOOD_FEE))));
    assertTrue(req.txIds().size() < 3, "set up an over-reply");
    assertTrue(h.consumerTerminated(), "the consumer tears down on an over-reply, not hangs");
  }

  // ---- Scenario D: a malformed message where a reply is expected is torn down (not
  // mis-processed).
  @Test
  @Timeout(30)
  void wrongMessageTypeWhereReplyExpectedIsTornDown() throws Exception {
    Harness h = new Harness();
    h.send(new TxSubmission2Message.Init());
    assertTrue(h.recv() instanceof RequestTxIds);
    // The consumer expects ReplyTxIds; send RequestTxs (a request, not a reply) instead.
    h.send(new RequestTxs(List.of(new byte[32])));
    assertTrue(h.consumerTerminated(), "an unexpected message tears the consumer down, not hangs");
    assertEquals(0, h.mempool.size());
  }
}
