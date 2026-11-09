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
package com.zw3rk.bean.network.protocols.localtxsubmission;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Responders;

/**
 * The responder (node) side of LocalTxSubmission: in {@code Idle} the client either submits a
 * transaction — which we hand to the {@link LocalTxSubmitHandler} (the mempool) and answer {@code
 * MsgAcceptTx}/{@code MsgRejectTx} — or signals {@code MsgDone} and we stop. A client such as
 * {@code cardano-cli transaction submit} drives exactly one SubmitTx then Done.
 */
public final class LocalTxSubmissionServer {

  private static final System.Logger LOG =
      System.getLogger(LocalTxSubmissionServer.class.getName());

  private final MuxChannel channel;
  private final LocalTxSubmitHandler handler;

  public LocalTxSubmissionServer(MuxChannel channel, LocalTxSubmitHandler handler) {
    this.channel = channel;
    this.handler = handler;
  }

  /** Serve submissions until the client sends {@code MsgDone} or the channel closes. */
  public void run() {
    try {
      serve();
    } catch (MuxException closed) {
      return; // the client disconnected (the mux closed the channel)
    } catch (RuntimeException failure) {
      // N2C-A1: a malformed message, or a server-only message a client illegally sent, ends only
      // THIS protocol — not the whole N2C connection (which would kill a sibling in-flight query on
      // the same connection). Mirrors the LocalStateQuery hardening (STOR-15).
      if (Responders.isPeerFault(failure)) {
        LOG.log(
            System.Logger.Level.WARNING,
            "n2c tx-submission: ending protocol on a bad client message: " + failure);
      } else {
        // ZD153: our own mempool handler failed; do not report it as the client's fault.
        LOG.log(
            System.Logger.Level.ERROR,
            "n2c tx-submission: ending protocol on an internal handler fault: " + failure,
            failure);
      }
    }
  }

  private void serve() {
    while (true) {
      LocalTxSubmissionMessage message = channel.receive(LocalTxSubmission::decode);
      switch (message) {
        case LocalTxSubmissionMessage.SubmitTx submit -> {
          LocalTxSubmitHandler.Verdict verdict = handler.submit(submit.tx());
          channel.send(
              verdict.accepted()
                  ? LocalTxSubmission.acceptTx()
                  : LocalTxSubmission.rejectTx(verdict.reason()));
        }
        case LocalTxSubmissionMessage.Done done -> {
          return;
        }
        case LocalTxSubmissionMessage.AcceptTx ignored ->
            throw new ProtocolException("client must not send MsgAcceptTx");
        case LocalTxSubmissionMessage.RejectTx ignored ->
            throw new ProtocolException("client must not send MsgRejectTx");
      }
    }
  }
}
