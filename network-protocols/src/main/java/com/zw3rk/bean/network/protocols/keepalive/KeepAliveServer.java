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
package com.zw3rk.bean.network.protocols.keepalive;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.Responders;

/**
 * Responder side of KeepAlive (mini-protocol 8): echo each peer's probe cookie so the peer's
 * liveness timer is satisfied and it does not drop us (~60s). Without this a relay's inbound peers
 * go unanswered and disconnect. Run {@link #run} on its own (virtual) thread; it returns when the
 * peer says it is done or the channel closes.
 */
public final class KeepAliveServer {

  private final MuxChannel channel;

  public KeepAliveServer(MuxChannel channel) {
    this.channel = channel;
  }

  /** Answer probes until the peer is done or the channel closes. */
  public void run() {
    try {
      while (true) {
        KeepAlive.Request request = channel.receive(KeepAlive::decodeRequest);
        switch (request) {
          case KeepAlive.Request.Probe probe -> channel.send(KeepAlive.response(probe.cookie()));
          case KeepAlive.Request.Done ignored -> {
            return;
          }
        }
      }
    } catch (MuxException disconnected) {
      // peer disconnected / channel closed (also a send after the peer left) — expected, quiet
    } catch (RuntimeException violation) {
      // F1: malformed / out-of-protocol message from the untrusted peer — end cleanly (MUX-W2).
      Responders.endOnViolation("keep-alive", violation);
    }
  }
}
