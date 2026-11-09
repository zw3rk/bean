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
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;


/**
 * ZD224: a {@code RuntimeException} out of the tx-diffuse provider used to be swallowed without a
 * count, a log line or closing the bearer, so tx diffusion to that peer died silently on a live
 * connection. It now ends the connection and is counted under {@code tx-diffuse}, like an Error
 * (WS78) and like the follow session's tx-forward thread (T127).
 */
final class Regression_zd224_tx_diffuse_runtime_exception_is_reported {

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

  private void wire() throws IOException {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    Socket ours = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    Socket theirs = listener.accept();
    ourMux = new Mux(new StreamBearer(ours.getInputStream(), ours.getOutputStream()));
    peerMux = new Mux(new StreamBearer(theirs.getInputStream(), theirs.getOutputStream()));
    ourMux.peerLabel("zd224-peer");
    ourMux.start();
    peerMux.start();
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

  /** (-) A provider RuntimeException ends the connection and is counted exactly once. */
  @Test
  @Timeout(30)
  void aProviderRuntimeExceptionEndsTheConnectionAndIsCounted() throws Exception {
    wire();
    long before = PeerThreadFailures.shared().failures("tx-diffuse");
    TxProvider throwing =
        (fromIndex, max) -> {
          throw new IllegalStateException("injected in the tx-diffuse provider");
        };
    N2nDuplex.startProvider(ourMux, new N2nDuplex.TxSide(throwing, null), () -> 6, () -> false);
    var txsub = peerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
    assertInstanceOf(TxSubmission2Message.Init.class, txsub.receive(TxSubmission2::decode));
    txsub.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 0, 3)));
    await(ourMux::isClosed, "the connection is closed");
    await(
        () -> PeerThreadFailures.shared().failures("tx-diffuse") == before + 1,
        "the tx-diffuse failure is counted");
  }

  /** (+) A peer that simply goes away ends diffusion quietly: no failure is counted. */
  @Test
  @Timeout(30)
  void aPeerThatGoesAwayIsNotCountedAsAFailure() throws Exception {
    wire();
    long before = PeerThreadFailures.shared().failures("tx-diffuse");
    TxProvider empty = (fromIndex, max) -> List.of();
    N2nDuplex.startProvider(ourMux, new N2nDuplex.TxSide(empty, null), () -> 6, () -> false);
    var txsub = peerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
    assertInstanceOf(TxSubmission2Message.Init.class, txsub.receive(TxSubmission2::decode));
    peerMux.close();
    await(ourMux::isClosed, "our side notices the peer is gone");
    Thread.sleep(300);
    assertEquals(before, PeerThreadFailures.shared().failures("tx-diffuse"));
  }
}
