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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD224 follow-up: the connection-closing tx-diffuse failure (kept, upstream RethrowPolicy) is
 * counted by cause for {@code bean_n2n_tx_diffuse_failures_total{cause}} and its WARNING with the
 * stack is rate limited per peer, so a deterministic provider bug that flaps the egress is loud
 * once per window and visible as a rate on the counter.
 */
final class Regression_zd224_followup_tx_diffuse_failures_are_counted_by_cause {

  private ServerSocket listener;
  private Mux ourMux;
  private Mux peerMux;

  @AfterEach
  void tearDown() throws IOException {
    if (ourMux != null) {
      ourMux.close();
    }
    if (peerMux != null) {
      peerMux.close();
    }
    if (listener != null) {
      listener.close();
    }
  }

  private static void await(BooleanSupplier cond, String what) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within 10 s: " + what);
      }
      Thread.sleep(20);
    }
  }

  /** (-) A provider IllegalStateException is counted under its class on the real thread. */
  @Test
  @Timeout(30)
  void aProviderFaultIsCountedUnderItsCause() throws Exception {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    Socket ours = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    Socket theirs = listener.accept();
    ourMux = new Mux(new StreamBearer(ours.getInputStream(), ours.getOutputStream()));
    peerMux = new Mux(new StreamBearer(theirs.getInputStream(), theirs.getOutputStream()));
    ourMux.peerLabel("zd224-fu-peer");
    ourMux.start();
    peerMux.start();
    long before = TxDiffuseFailures.shared().failures("IllegalStateException");
    TxProvider throwing =
        (fromIndex, max) -> {
          throw new IllegalStateException("injected in the tx-diffuse provider");
        };
    N2nDuplex.startProvider(ourMux, new N2nDuplex.TxSide(throwing, null), () -> 6, () -> false);
    var txsub = peerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
    assertInstanceOf(TxSubmission2Message.Init.class, txsub.receive(TxSubmission2::decode));
    txsub.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 0, 3)));
    await(
        () -> TxDiffuseFailures.shared().failures("IllegalStateException") == before + 1,
        "the failure is counted by cause");
    await(ourMux::isClosed, "the connection is closed");
  }

  /** Every failure is counted; only the first per peer per window logs. */
  @Test
  void everyFailureIsCountedButTheStackIsLoggedOncePerPeerPerWindow() {
    var failures = new TxDiffuseFailures();
    var logged = new java.util.concurrent.atomic.AtomicInteger();
    java.util.logging.Logger jul =
        java.util.logging.Logger.getLogger(TxDiffuseFailures.class.getName());
    java.util.logging.Handler h =
        new java.util.logging.Handler() {
          @Override
          public void publish(java.util.logging.LogRecord r) {
            logged.incrementAndGet();
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    jul.addHandler(h);
    try {
      long t0 = 1_000_000_000_000L;
      var boom = new IllegalStateException("boom");
      failures.record("peer-a", boom, t0);
      failures.record("peer-a", boom, t0 + 1_000_000_000L);
      failures.record("peer-a", new IllegalArgumentException("x"), t0 + 2_000_000_000L);
      failures.record("peer-b", boom, t0 + 3_000_000_000L);
      assertEquals(3, failures.failures("IllegalStateException"));
      assertEquals(1, failures.failures("IllegalArgumentException"));
      assertEquals(2, logged.get(), "peer-a once and peer-b once inside the window");
      failures.record("peer-a", boom, t0 + TxDiffuseFailures.LOG_WINDOW_NANOS + 1);
      assertEquals(3, logged.get(), "peer-a logs again after the window");
    } finally {
      jul.removeHandler(h);
    }
  }
}
