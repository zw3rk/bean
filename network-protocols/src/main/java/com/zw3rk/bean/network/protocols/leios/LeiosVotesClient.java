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

/** Initiator side of the credit-windowed LeiosVotes mini-protocol. */
public final class LeiosVotesClient {

  private final MuxChannel channel;
  private final int credit;

  public LeiosVotesClient(MuxChannel channel, int credit) {
    this.channel = channel;
    this.credit = LeiosCbor.requireCredit(credit, "credit");
  }

  public void run(Consumer<LeiosVote> sink) {
    channel.send(new LeiosVotes.RequestNext(credit).encode());
    int remaining = credit;
    while (channel.isOpen()) {
      LeiosVotes msg = channel.receive(LeiosVotes::decode);
      switch (msg) {
        case LeiosVotes.Vote vote -> sink.accept(vote.vote());
        case LeiosVotes.Done ignored -> {
          return;
        }
        case LeiosVotes.RequestNext ignored ->
            throw new ProtocolException("LeiosVotes client received RequestNext");
      }
      if (--remaining == 0) {
        channel.send(new LeiosVotes.RequestNext(credit).encode());
        remaining = credit;
      }
    }
  }

  public void done() {
    channel.send(new LeiosVotes.Done().encode());
  }
}
