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
import java.util.List;

/**
 * Producer (responder) side of {@link LeiosBlockNotify}: serve availability offers from a {@link
 * Source} on each credit grant, ending with Done when exhausted.
 *
 * <p>PIN-AT-BUILD: wire + credit semantics per {@link LeiosBlockNotify}; loopback-exercised.
 */
public final class LeiosBlockNotifyServer {

  /** Supplies EB-body / EB-txs availability offers to diffuse. */
  public interface Source {
    /** Up to {@code max} offers to send now (may be empty if none are ready yet). */
    List<LeiosBlockNotify> poll(int max);

    /** Whether no further offers will ever come (ends the stream with Done). */
    boolean finished();
  }

  private final MuxChannel channel;
  private final Source source;

  public LeiosBlockNotifyServer(MuxChannel channel, Source source) {
    this.channel = channel;
    this.source = source;
  }

  /** Serve offers until the source is exhausted or the channel closes. */
  public void run() {
    try {
      while (channel.isOpen()) {
        LeiosBlockNotify msg = channel.receive(LeiosBlockNotify::decode);
        if (msg instanceof LeiosBlockNotify.RequestNext rn) {
          for (LeiosBlockNotify offer : source.poll(rn.credit())) {
            channel.send(offer.encode());
          }
          if (source.finished()) {
            channel.send(new LeiosBlockNotify.Done().encode());
            return;
          }
        }
      }
    } catch (MuxException closed) {
      // channel went away — nothing more to serve.
    }
  }
}
