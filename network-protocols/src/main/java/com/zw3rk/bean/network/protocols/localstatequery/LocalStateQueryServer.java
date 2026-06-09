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
 * <p>We acquire the current chain tip immediately (we keep no historical states to fail against), so
 * Acquire always succeeds with {@code MsgAcquired}. A client such as {@code cardano-cli query} runs
 * Acquire, one or more Query/Result rounds, then Release and Done.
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
      } catch (RuntimeException unexpected) {
        System.err.println("LocalStateQueryServer: unexpected error: " + unexpected.getMessage());
        throw unexpected;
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
            channel.send(LocalStateQuery.result(handler.answer(q.queryCbor())));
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
        System.err.println("LocalStateQueryServer: send failed: " + sendFailed.getMessage());
        throw sendFailed;
      }
    }
  }
}
