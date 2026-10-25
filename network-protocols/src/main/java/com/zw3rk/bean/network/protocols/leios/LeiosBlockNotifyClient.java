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
 * Consumer (initiator) side of {@link LeiosBlockNotify}: grant credit, then drain availability
 * offers (EB-body and EB-txs) into a sink until the stream ends. The consumer reacts by pulling the
 * offered data over {@link LeiosFetch} (the {@link FreshestFirstFetchPolicy} chooses which offer
 * first).
 *
 * <p><b>Credit-windowed streaming.</b> The consumer grants {@code credit} offers, consumes them,
 * and re-grants another window once the current one is exhausted — staying in lockstep with the
 * (blocking) producer so a live follower keeps receiving offers indefinitely rather than stalling
 * after the first window. {@code Done} ends the stream.
 *
 * <p>PIN-AT-BUILD: wire + credit semantics per {@link LeiosBlockNotify}; loopback-exercised.
 */
public final class LeiosBlockNotifyClient {

  private final MuxChannel channel;
  private final int credit;

  public LeiosBlockNotifyClient(MuxChannel channel, int credit) {
    if (credit <= 0) {
      throw new IllegalArgumentException("credit must be positive: " + credit);
    }
    this.channel = channel;
    this.credit = credit;
  }

  /** Request offers and deliver each (a {@code BlockOffer} or {@code BlockTxsOffer}) until Done. */
  public void run(Consumer<LeiosBlockNotify> offerSink) {
    channel.send(new LeiosBlockNotify.RequestNext(credit).encode());
    int remaining = credit; // offers left in the current window before re-granting
    while (channel.isOpen()) {
      LeiosBlockNotify msg = channel.receive(LeiosBlockNotify::decode);
      switch (msg) {
        case LeiosBlockNotify.BlockOffer o -> offerSink.accept(o);
        case LeiosBlockNotify.BlockTxsOffer o -> offerSink.accept(o);
        case LeiosBlockNotify.Done ignored -> {
          return;
        }
        case LeiosBlockNotify.RequestNext ignored ->
            throw new ProtocolException("consumer received a RequestNext on LeiosBlockNotify");
      }
      // An offer was consumed; replenish credit at the window boundary to keep streaming.
      // Fail closed on an over-window push: the auto-regrant above keeps remaining in
      // [1, credit] at every decrement, so reaching here at zero means the window accounting
      // itself is corrupt — never silently extend it.
      if (remaining <= 0) {
        throw new ProtocolException("producer exceeded granted credit window");
      }
      if (--remaining == 0) {
        channel.send(new LeiosBlockNotify.RequestNext(credit).encode());
        remaining = credit;
      }
    }
  }
}
