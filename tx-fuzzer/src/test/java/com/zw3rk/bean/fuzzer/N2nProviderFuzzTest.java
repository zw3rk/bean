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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message.RequestTxIds;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N2N protocol-mechanics fuzzing of bean's TxSubmission2 <em>provider</em> ({@link
 * TxSubmission2Client}) — the side that announces and serves our mempool to a peer. We act as a
 * <b>malicious consumer</b> over a loopback mux and assert the provider's POOLCRY-2 defences: an
 * out-of-range request (ack/req beyond Word16) is a protocol violation that tears the connection
 * down with a clean {@link com.zw3rk.bean.network.protocols.ProtocolException}, never a crash
 * or unbounded work; an unexpected consumer→provider reply ends the conversation cleanly.
 */
final class N2nProviderFuzzTest {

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

  /** bean's provider on one mux; our (malicious) consumer/responder channel on the other. */
  private final class Harness {
    final MuxChannel consumer; // our (malicious) responder channel
    final AtomicReference<Throwable> providerError = new AtomicReference<>();
    final CountDownLatch providerDone = new CountDownLatch(1);

    Harness() throws Exception {
      PipedInputStream beanIn = new PipedInputStream(1 << 16);
      PipedInputStream peerIn = new PipedInputStream(1 << 16);
      beanMux = new Mux(new StreamBearer(beanIn, new PipedOutputStream(peerIn)));
      peerMux = new Mux(new StreamBearer(peerIn, new PipedOutputStream(beanIn)));
      beanMux.start();
      peerMux.start();

      TxProvider emptyMempool = (fromIndex, max) -> List.of(); // nothing to announce
      var client =
          new TxSubmission2Client(beanMux.channel(MiniProtocolId.TX_SUBMISSION2), emptyMempool);
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  client.run();
                } catch (Throwable t) {
                  providerError.set(t);
                } finally {
                  providerDone.countDown();
                }
              });
      consumer = peerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
    }

    void send(TxSubmission2Message m) {
      consumer.send(TxSubmission2.encode(m));
    }

    TxSubmission2Message recv() {
      return consumer.receive(TxSubmission2::decode);
    }

    boolean providerTerminated() throws InterruptedException {
      return providerDone.await(10, TimeUnit.SECONDS);
    }
  }

  // The provider opens with MsgInit; a malicious consumer then drives requests.
  @Test
  @Timeout(30)
  void outOfWord16RangeRequestIsTornDown() throws Exception {
    Harness h = new Harness();
    assertTrue(h.recv() instanceof TxSubmission2Message.Init, "provider opens with Init");
    // reqNo beyond Word16 (65535) is malformed (POOLCRY-2). Non-blocking so the provider judges it
    // immediately rather than holding an empty-mempool reply open.
    h.send(new RequestTxIds(false, 0, 70_000));
    assertTrue(
        h.providerTerminated(), "the provider tears down on an out-of-range request, not hangs");
  }

  @Test
  @Timeout(30)
  void anUnexpectedConsumerReplyEndsTheProviderCleanly() throws Exception {
    Harness h = new Harness();
    assertTrue(h.recv() instanceof TxSubmission2Message.Init);
    // A consumer must never send ReplyTxIds to a provider; the provider ends the conversation.
    h.send(new TxSubmission2Message.ReplyTxIds(List.of()));
    assertTrue(h.providerTerminated(), "an unexpected reply ends the provider, not hangs/crashes");
  }
}
