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
import java.util.Optional;

/**
 * Producer (responder) side of {@link LeiosVotes}: serve committee votes from a {@link Source} on
 * each credit grant, ending with Done when exhausted.
 *
 * <p><b>Credit-windowed streaming.</b> On {@code RequestNext(n)} the producer serves up to {@code
 * n} votes, <em>blocking</em> on {@link Source#awaitNext()} until each one is available (or the
 * source finishes), then loops back for the next grant. Votes published after a credit grant are
 * still pushed within the window, so a live follower streams continuously rather than stalling
 * after the first window (see {@link LeiosVotesClient}).
 *
 * <p>PIN-AT-BUILD: wire + credit semantics per {@link LeiosVotes}; loopback-exercised.
 */
public final class LeiosVotesServer {

  /**
   * Supplies committee votes to diffuse.
   *
   * <p><b>Synchronization contract.</b> {@link #awaitNext()} blocks the server thread until the
   * next vote is available (returns it, removed) or the source is finished and drained (returns
   * empty), waking promptly when a vote is published or the source is marked finished.
   */
  public interface Source {
    /**
     * Block until the next vote is available (returns it, removed from the queue) or the source is
     * finished and drained (returns empty).
     *
     * @throws InterruptedException if the waiting thread is interrupted
     */
    Optional<LeiosVote> awaitNext() throws InterruptedException;
  }

  private final MuxChannel channel;
  private final Source source;

  public LeiosVotesServer(MuxChannel channel, Source source) {
    this.channel = channel;
    this.source = source;
  }

  /** Serve votes until the source is exhausted or the channel closes. */
  public void run() {
    try {
      while (channel.isOpen()) {
        LeiosVotes msg = channel.receive(LeiosVotes::decode);
        if (msg instanceof LeiosVotes.Done) {
          return; // ZD150: the consumer's MsgDone is the pinned StIdle -> StDone transition
        }
        if (msg instanceof LeiosVotes.RequestNext rn) {
          // AD106: the credit is peer-declared (up to Integer.MAX_VALUE); re-check liveness every
          // iteration so a window outliving its connection ends instead of serving a dead link.
          for (int served = 0; served < rn.credit() && channel.isOpen(); served++) {
            Optional<LeiosVote> next = source.awaitNext();
            if (next.isEmpty()) {
              channel.send(new LeiosVotes.Done().encode());
              return; // source finished and drained
            }
            channel.send(new LeiosVotes.Vote(next.get()).encode());
          }
        }
      }
    } catch (MuxException closed) {
      // channel went away — nothing more to serve.
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
