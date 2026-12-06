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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET-9: the provider ends loudly on consumer-agency messages. Without the fix the provider treated
 * a peer-sent {@code Init}/{@code ReplyTxIds}/{@code ReplyTxs} like a clean {@code Done}, silently
 * dropping transaction diffusion without logging or penalizing the violator.
 */
final class Regression_net9_txsubmission2_provider_agency {

  private Mux providerMux;
  private Mux consumerMux;
  private PipedOutputStream providerOut;
  private PipedOutputStream consumerOut;

  @AfterEach
  void tearDown() {
    if (providerMux != null) {
      providerMux.close();
    }
    if (consumerMux != null) {
      consumerMux.close();
    }
    // A PipedInputStream read ignores thread interrupts, so JUnit's timeout cannot unblock it:
    // closing the connected outputs releases any thread still parked in receive().
    closeQuietly(providerOut);
    providerOut = null;
    closeQuietly(consumerOut);
    consumerOut = null;
  }

  private static void closeQuietly(PipedOutputStream out) {
    if (out != null) {
      try {
        out.close();
      } catch (IOException ignored) {
        // Already closed by the mux: the unblock already happened.
      }
    }
  }

  /** Run the provider against a scripted peer, capturing how its run loop ends. */
  private Throwable runProviderAgainst(byte[] peerMessage) throws Exception {
    PipedInputStream providerIn = new PipedInputStream(1 << 16);
    PipedInputStream consumerIn = new PipedInputStream(1 << 16);
    providerOut = new PipedOutputStream(consumerIn);
    consumerOut = new PipedOutputStream(providerIn);
    providerMux = new Mux(new StreamBearer(providerIn, providerOut));
    consumerMux = new Mux(new StreamBearer(consumerIn, consumerOut));
    providerMux.start();
    consumerMux.start();

    TxProvider empty = (fromIndex, max) -> List.of();
    AtomicReference<Throwable> end = new AtomicReference<>();
    Thread providerThread =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    new TxSubmission2Client(
                            providerMux.channel(MiniProtocolId.TX_SUBMISSION2), empty)
                        .run();
                  } catch (Throwable t) {
                    end.set(t);
                  }
                });

    // The scripted peer is the consumer: responder (M=1), receiving the provider's M=0 Init.
    MuxChannel consumer = consumerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
    // The provider opens with Init; answer with the scripted agency violation.
    assertInstanceOf(TxSubmission2Message.Init.class, consumer.receive(TxSubmission2::decode));
    consumer.send(peerMessage);
    providerThread.join(5_000);
    return end.get();
  }

  @Test
  @Timeout(20)
  void providerRejectsPeerSentReplyTxIds() throws Exception {
    byte[] replyTxIds = TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(List.of()));
    Throwable end = runProviderAgainst(replyTxIds);
    assertNotNull(end, "a peer-sent ReplyTxIds must not end the provider loop cleanly");
    assertInstanceOf(
        ProtocolException.class, end, "consumer-agency ReplyTxIds is a protocol violation");
  }

  @Test
  @Timeout(20)
  void providerRejectsPeerSentInit() throws Exception {
    byte[] init = TxSubmission2.encode(new TxSubmission2Message.Init());
    Throwable end = runProviderAgainst(init);
    assertNotNull(end, "a peer-sent Init must not end the provider loop cleanly");
    assertInstanceOf(ProtocolException.class, end, "consumer-agency Init is a protocol violation");
  }

  /**
   * CN13 (replaces {@code consumerDoneStillEndsTheLoopCleanly}, which pinned the defect): input
   * {@code 81 04} in StIdle is a codec failure in the reference ({@code Codec.hs:437-438}), so the
   * provider must fail the session, not return cleanly and keep the bearer up.
   */
  @Test
  @Timeout(20)
  void consumerDoneInStIdleIsAProtocolViolation() throws Exception {
    byte[] done = TxSubmission2.encode(new TxSubmission2Message.Done());
    Throwable end = runProviderAgainst(done);
    assertNotNull(end, "MsgDone in StIdle must not end the provider loop cleanly");
    assertInstanceOf(ProtocolException.class, end, "MsgDone in StIdle is a protocol violation");
  }
}
