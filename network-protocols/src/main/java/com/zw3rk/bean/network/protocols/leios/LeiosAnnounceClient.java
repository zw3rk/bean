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
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.function.Consumer;

/**
 * Consumer (initiator) side of {@link LeiosAnnounce}: grant credit, then drain the producer's EB
 * announcements into a sink until the stream ends. This is the follow-path consumer that learns
 * which EBs exist so it can fetch them (over {@link LeiosFetch}) and feed cert verification.
 *
 * <p><b>Credit-windowed streaming.</b> The consumer grants {@code credit} announcements, consumes
 * them, and re-grants another window once the current one is exhausted — staying in lockstep with
 * the (blocking) producer so a live follower keeps receiving announcements indefinitely. {@code
 * Done} ends the stream.
 *
 * <p>PIN-AT-BUILD: the wire + credit semantics are bean's working convention (see {@link
 * LeiosAnnounce}); the driver is exercised over a real mux via loopback, not against a live peer.
 */
public final class LeiosAnnounceClient {

  private final MuxChannel channel;
  private final int credit;

  public LeiosAnnounceClient(MuxChannel channel, int credit) {
    if (credit <= 0) {
      throw new IllegalArgumentException("credit must be positive: " + credit);
    }
    this.channel = channel;
    this.credit = credit;
  }

  /** Request announcements and deliver each to {@code sink} until the producer sends Done. */
  public void run(Consumer<LeiosAnnounce.BlockAnnouncement> sink) {
    channel.send(new LeiosAnnounce.RequestNext(credit).encode());
    int remaining = credit; // announcements left in the current window before re-granting
    while (channel.isOpen()) {
      LeiosAnnounce msg = channel.receive(LeiosAnnounce::decode);
      switch (msg) {
        case LeiosAnnounce.BlockAnnouncement a -> sink.accept(a);
        case LeiosAnnounce.Done ignored -> {
          return;
        }
        case LeiosAnnounce.RequestNext ignored ->
            throw new ProtocolException("consumer received a RequestNext on LeiosAnnounce");
      }
      // An announcement was consumed; replenish credit at the window boundary to keep streaming.
      // Fail closed on an over-window push: the auto-regrant above keeps remaining in
      // [1, credit] at every decrement, so reaching here at zero means the window accounting
      // itself is corrupt — never silently extend it.
      if (remaining <= 0) {
        throw new ProtocolException("producer exceeded granted credit window");
      }
      if (--remaining == 0) {
        channel.send(new LeiosAnnounce.RequestNext(credit).encode());
        remaining = credit;
      }
    }
  }
}
