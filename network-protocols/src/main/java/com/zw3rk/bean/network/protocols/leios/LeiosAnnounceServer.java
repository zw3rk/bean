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
 * Producer (responder) side of {@link LeiosAnnounce}: on each credit grant, send the next batch of
 * EB announcements from a {@link Source}; when the source is exhausted, end the stream with Done.
 *
 * <p>PIN-AT-BUILD: wire + credit semantics per {@link LeiosAnnounce}; exercised over a real mux via
 * loopback ({@code LeiosAnnounceLoopbackTest}), the same harness the other mini-protocols use.
 */
public final class LeiosAnnounceServer {

  /** Supplies EB announcements to diffuse. */
  public interface Source {
    /** Up to {@code max} announcements to send now (may be empty if none are ready yet). */
    List<LeiosAnnounce.BlockAnnouncement> poll(int max);

    /** Whether no further announcements will ever come (ends the stream with Done). */
    boolean finished();
  }

  private final MuxChannel channel;
  private final Source source;

  public LeiosAnnounceServer(MuxChannel channel, Source source) {
    this.channel = channel;
    this.source = source;
  }

  /** Serve announcements until the source is exhausted or the channel closes. */
  public void run() {
    try {
      while (channel.isOpen()) {
        LeiosAnnounce msg = channel.receive(LeiosAnnounce::decode);
        if (msg instanceof LeiosAnnounce.RequestNext rn) {
          for (LeiosAnnounce.BlockAnnouncement a : source.poll(rn.credit())) {
            channel.send(a.encode());
          }
          if (source.finished()) {
            channel.send(new LeiosAnnounce.Done().encode());
            return;
          }
        }
      }
    } catch (MuxException closed) {
      // peer/channel went away — nothing more to serve.
    }
  }
}
