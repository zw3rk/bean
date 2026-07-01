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
package com.zw3rk.bean.network.protocols.leios;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import java.util.Optional;

/** Responder side of the LeiosAnnounce mini-protocol. */
public final class LeiosAnnounceServer {

  public interface Source {
    Optional<LeiosAnnounce.BlockAnnouncement> awaitNext() throws InterruptedException;
  }

  private final MuxChannel channel;
  private final Source source;
  private final String peer;
  private final ProtocolViolationLog violations;

  public LeiosAnnounceServer(MuxChannel channel, Source source) {
    this(channel, source, "?", ProtocolViolationLog.shared());
  }

  public LeiosAnnounceServer(
      MuxChannel channel, Source source, String peer, ProtocolViolationLog violations) {
    this.channel = channel;
    this.source = source;
    this.peer = peer;
    this.violations = violations;
  }

  public void run() {
    try {
      while (channel.isOpen()) {
        LeiosAnnounce msg = channel.receive(LeiosAnnounce::decode);
        switch (msg) {
          case LeiosAnnounce.RequestNext request -> serve(request.credit());
          case LeiosAnnounce.Done ignored -> {
            return;
          }
          case LeiosAnnounce.BlockAnnouncement ignored ->
              throw new ProtocolException("LeiosAnnounce server received BlockAnnouncement");
        }
      }
    } catch (MuxException closed) {
      // peer disconnected
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException violation) {
      Responders.endOnViolation(violations, peer, "leios-announce", violation);
    }
  }

  private void serve(int credit) throws InterruptedException {
    for (int served = 0; served < credit; served++) {
      Optional<LeiosAnnounce.BlockAnnouncement> next = source.awaitNext();
      if (next.isEmpty()) {
        channel.send(new LeiosAnnounce.Done().encode());
        return;
      }
      channel.send(next.get().encode());
    }
  }
}
