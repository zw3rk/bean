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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD224 (review): a tx-diffuse failure is already logged once per peer per window as a WARNING by
 * {@link TxDiffuseFailures}; the connection-failure path must not also write an ERROR with a stack
 * for every failure. The per-role peer-thread count and the connection close are kept.
 */
final class Regression_zd224_review_tx_diffuse_failure_logs_no_error {

  /** (-) A provider fault closes the connection, counts, and logs no peer-thread ERROR. */
  @Test
  @Timeout(30)
  void aProviderFaultLogsNoPerFailureError() throws Exception {
    Logger jul = Logger.getLogger(PeerThreadFailures.class.getName());
    List<LogRecord> errors = new CopyOnWriteArrayList<>();
    Handler capture =
        new Handler() {
          @Override
          public void publish(LogRecord r) {
            if (r.getLevel().intValue() >= Level.SEVERE.intValue()) {
              errors.add(r);
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    jul.addHandler(capture);
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Socket ours = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
      Socket theirs = listener.accept();
      Mux ourMux = new Mux(new StreamBearer(ours.getInputStream(), ours.getOutputStream()));
      Mux peerMux = new Mux(new StreamBearer(theirs.getInputStream(), theirs.getOutputStream()));
      try {
        ourMux.peerLabel("zd224-review-peer");
        ourMux.start();
        peerMux.start();
        long before = PeerThreadFailures.shared().counts().getOrDefault("tx-diffuse", 0L);
        TxProvider throwing =
            (fromIndex, max) -> {
              throw new IllegalStateException("injected in the tx-diffuse provider");
            };
        N2nDuplex.startProvider(
            ourMux, new N2nDuplex.TxSide(throwing, null), () -> 6, () -> false);
        var txsub = peerMux.responderChannel(MiniProtocolId.TX_SUBMISSION2);
        txsub.receive(TxSubmission2::decode);
        txsub.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 0, 3)));
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!ourMux.isClosed() && System.nanoTime() < deadline) {
          Thread.sleep(20);
        }
        assertTrue(ourMux.isClosed(), "the connection is closed");
        assertEquals(
            before + 1,
            PeerThreadFailures.shared().counts().getOrDefault("tx-diffuse", 0L),
            "the per-role count is kept");
        assertTrue(errors.isEmpty(), "no per-failure ERROR with a stack: " + errors);
      } finally {
        ourMux.close();
        peerMux.close();
      }
    } finally {
      jul.removeHandler(capture);
    }
  }
}
