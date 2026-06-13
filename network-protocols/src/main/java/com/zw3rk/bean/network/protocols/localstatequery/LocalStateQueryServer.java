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
package com.zw3rk.bean.network.protocols.localstatequery;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;

/**
 * The responder (node) side of LocalStateQuery. The state machine:
 *
 * <pre>
 *   Idle     --Acquire/ReAcquire--&gt; (send Acquired) --&gt; Acquired
 *   Acquired --Query--&gt; (handler -&gt; send Result)   --&gt; Acquired
 *   Acquired --ReAcquire--&gt; (send Acquired)         --&gt; Acquired
 *   Acquired --Release--&gt;                            --&gt; Idle   (no reply)
 *   Idle     --Done--&gt;                               --&gt; done
 * </pre>
 *
 * <p>We acquire the current chain tip immediately (we keep no historical states to fail against),
 * so Acquire always succeeds with {@code MsgAcquired}. A client such as {@code cardano-cli query}
 * runs Acquire, one or more Query/Result rounds, then Release and Done.
 */
public final class LocalStateQueryServer {

  private final MuxChannel channel;
  private final LocalStateQueryHandler handler;

  public LocalStateQueryServer(MuxChannel channel, LocalStateQueryHandler handler) {
    this.channel = channel;
    this.handler = handler;
  }

  /** Serve queries until the client sends {@code MsgDone} or the channel closes. */
  public void run() {
    boolean acquired = false;
    while (true) {
      LocalStateQueryMessage message;
      try {
        message = channel.receive(LocalStateQuery::decode);
      } catch (MuxException closed) {
        return; // the client disconnected (the mux closed the channel)
      } catch (RuntimeException malformed) {
        // A malformed/undecodable LocalStateQuery message: end this protocol cleanly (one line, no
        // stack trace — STOR-13/STOR-15). cardano-node likewise ends the protocol on an
        // undecodable query; the other N2C mini-protocols on this connection keep serving.
        System.err.println("n2c lsq: malformed message, ending query protocol: " + malformed);
        return;
      }
      try {
        switch (message) {
          case LocalStateQueryMessage.Acquire ignored -> {
            channel.send(LocalStateQuery.acquired());
            acquired = true;
          }
          case LocalStateQueryMessage.ReAcquire ignored -> {
            channel.send(LocalStateQuery.acquired());
            acquired = true;
          }
          case LocalStateQueryMessage.Query q -> {
            if (!acquired) {
              throw new ProtocolException("LocalStateQuery: Query before Acquire");
            }
            // A query bean cannot decode or does not serve (e.g. a query tag bean doesn't
            // implement)
            // is unprocessable: the protocol mandates a MsgResult after MsgQuery and there is no
            // per-query failure message (MsgFailure is an *acquire* failure only), so — exactly as
            // cardano-node does for an undecodable query — we end the LocalStateQuery protocol
            // gracefully rather than fabricating a bogus result or letting the exception escape as
            // a
            // stack-trace flood (STOR-15). The connection's other mini-protocols
            // (LocalTxSubmission,
            // LocalTxMonitor, LocalChainSync) are unaffected and keep serving.
            byte[] result;
            try {
              result = handler.answer(q.queryCbor());
            } catch (RuntimeException unsupported) {
              System.err.println(
                  "n2c lsq: unsupported/failed query, ending query protocol: " + unsupported);
              return;
            }
            channel.send(LocalStateQuery.result(result));
          }
          case LocalStateQueryMessage.Release ignored -> acquired = false;
          case LocalStateQueryMessage.Done ignored -> {
            return;
          }
          case LocalStateQueryMessage.Acquired ignored ->
              throw new ProtocolException("client must not send MsgAcquired");
          case LocalStateQueryMessage.Failure ignored ->
              throw new ProtocolException("client must not send MsgFailure");
          case LocalStateQueryMessage.Result ignored ->
              throw new ProtocolException("client must not send MsgResult");
        }
      } catch (RuntimeException sendFailed) {
        // A send failure or a protocol-state violation by the client: end cleanly, one line.
        System.err.println("n2c lsq: ending query protocol: " + sendFailed);
        return;
      }
    }
  }
}
