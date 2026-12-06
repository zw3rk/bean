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
 * Producer (responder) side of {@link LeiosBlockNotify}: serve availability offers from a {@link
 * Source} on each credit grant, ending with Done when exhausted.
 *
 * <p><b>Credit-windowed streaming.</b> On {@code RequestNext(n)} the producer serves up to {@code
 * n} offers, <em>blocking</em> on {@link Source#awaitNext()} until each one is available (or the
 * source finishes). This is what makes a live follower stream continuously: offers published
 * <em>after</em> a credit grant are still pushed within the same window, and once the window is
 * exhausted the producer loops back for the next {@code RequestNext} (the consumer re-grants in
 * lockstep — see {@link LeiosBlockNotifyClient}). If the source finishes (and is drained), the
 * stream ends with {@code Done}.
 *
 * <p>PIN-AT-BUILD: wire + credit semantics per {@link LeiosBlockNotify}; loopback-exercised.
 */
public final class LeiosBlockNotifyServer {

  /**
   * Supplies EB-body / EB-txs availability offers to diffuse.
   *
   * <p><b>Synchronization contract.</b> {@link #awaitNext()} <em>blocks</em> the calling (server)
   * thread until at least one offer is available — which it then removes and returns — or the
   * source is finished and fully drained, in which case it returns {@link Optional#empty()}. It
   * must wake promptly when a new offer is published or the source is marked finished.
   * Implementations are responsible for their own thread safety (the producer publishes from forge
   * threads while the server thread awaits).
   */
  public interface Source {
    /**
     * Block until the next offer is available (returns it, removed from the queue) or the source is
     * finished and drained (returns empty).
     *
     * @throws InterruptedException if the waiting thread is interrupted
     */
    Optional<LeiosBlockNotify> awaitNext() throws InterruptedException;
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
        if (msg instanceof LeiosBlockNotify.Done) {
          return; // ZD150: the consumer's MsgDone is the pinned StIdle -> StDone transition
        }
        if (msg instanceof LeiosBlockNotify.RequestNext rn) {
          // Serve up to `credit` offers this window, blocking-awaiting each one.
          // AD106: the credit is peer-declared (up to Integer.MAX_VALUE); re-check liveness every
          // iteration so a window outliving its connection ends instead of serving a dead link.
          for (int served = 0; served < rn.credit() && channel.isOpen(); served++) {
            Optional<LeiosBlockNotify> next = source.awaitNext();
            if (next.isEmpty()) {
              channel.send(new LeiosBlockNotify.Done().encode());
              return; // source finished and drained
            }
            channel.send(next.get().encode());
          }
          // Window exhausted without finishing: loop back for the next RequestNext.
        }
      }
    } catch (MuxException closed) {
      // channel went away — nothing more to serve.
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
