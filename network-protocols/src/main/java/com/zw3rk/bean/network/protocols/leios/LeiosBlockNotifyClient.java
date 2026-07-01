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

/** Initiator side of the credit-windowed LeiosBlockNotify mini-protocol. */
public final class LeiosBlockNotifyClient {

  private final MuxChannel channel;
  private final int credit;

  public LeiosBlockNotifyClient(MuxChannel channel, int credit) {
    this.channel = channel;
    this.credit = LeiosCbor.requireCredit(credit, "credit");
  }

  public void run(Consumer<LeiosBlockNotify> sink) {
    channel.send(new LeiosBlockNotify.RequestNext(credit).encode());
    int remaining = credit;
    while (channel.isOpen()) {
      LeiosBlockNotify msg = channel.receive(LeiosBlockNotify::decode);
      switch (msg) {
        case LeiosBlockNotify.BlockOffer offer -> sink.accept(offer);
        case LeiosBlockNotify.BlockTxsOffer offer -> sink.accept(offer);
        case LeiosBlockNotify.Done ignored -> {
          return;
        }
        case LeiosBlockNotify.RequestNext ignored ->
            throw new ProtocolException("LeiosBlockNotify client received RequestNext");
      }
      if (--remaining == 0) {
        channel.send(new LeiosBlockNotify.RequestNext(credit).encode());
        remaining = credit;
      }
    }
  }

  public void done() {
    channel.send(new LeiosBlockNotify.Done().encode());
  }
}
