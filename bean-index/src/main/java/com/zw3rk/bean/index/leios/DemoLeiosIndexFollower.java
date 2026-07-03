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
package com.zw3rk.bean.index.leios;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Drains a demo-wire {@link LeiosRelayStore}'s notification stream into a normalized {@link
 * LeiosIndex} (forward-graft #164). A demo-wire network follower ({@code network-protocols}'s
 * {@code LeiosEbFollower.follow}) accumulates EB bodies, EB transaction bodies, and committee votes
 * in a {@link LeiosRelayStore}; this follower subscribes to that store's fan-out and, per
 * notification, maps the observed EB/vote through {@link DemoLeiosIndexBridge} into the index.
 * Follow → store → index.
 *
 * <p><b>Subscribe-before-drain (leios-m8 B.1).</b> {@link #start()} calls {@link
 * LeiosRelayStore#notificationSource()} <em>synchronously, before</em> the draining thread reads
 * the first notification. A subscription seeds itself with an offer for every EB the store already
 * holds and thereafter receives every new put, so a follower started concurrently with stores never
 * misses an EB — whereas a late subscriber (subscribing only inside the worker thread) could miss
 * puts made between construction and the first {@code next()}.
 *
 * <p>Only {@link DemoLeiosNotify.BlockOffer} (index the EB body the store now holds) and {@link
 * DemoLeiosNotify.Votes} (index the votes) produce index rows; bare announcements and tx-offers are
 * traversal signals with no direct normalized record.
 */
public final class DemoLeiosIndexFollower implements AutoCloseable {

  private final LeiosRelayStore store;
  private final LeiosIndex index;
  private final AtomicBoolean running = new AtomicBoolean();

  private volatile Thread thread;
  private volatile DemoLeiosNotifyServer.Source subscription;

  public DemoLeiosIndexFollower(LeiosRelayStore store, LeiosIndex index) {
    this.store = Objects.requireNonNull(store, "store");
    this.index = Objects.requireNonNull(index, "index");
  }

  /**
   * Subscribe to the store and start draining on a virtual thread. Idempotent: a second call while
   * running is a no-op. The subscription is registered on <em>this</em> (caller) thread before the
   * worker starts, so no put made after construction is lost (B.1).
   */
  public void start() {
    if (!running.compareAndSet(false, true)) {
      return;
    }
    subscription = store.notificationSource();
    thread = Thread.ofVirtual().name("bean-index-demo-leios-follow").start(this::run);
  }

  private void run() {
    DemoLeiosNotifyServer.Source src = subscription;
    try {
      while (running.get()) {
        DemoLeiosNotify notification = src.next();
        switch (notification) {
          case DemoLeiosNotify.BlockOffer offer ->
              store
                  .block(offer.point())
                  .ifPresent(eb -> DemoLeiosIndexBridge.index(index, offer.point(), eb));
          case DemoLeiosNotify.Votes votes -> DemoLeiosIndexBridge.indexVotes(index, votes.votes());
          default -> {
            // BlockAnnouncement / BlockTxsOffer / RequestNext / Done: no normalized row to write.
          }
        }
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException stopping) {
      // The subscription was closed or the store shut down mid-take — exit quietly; a fresh
      // follower re-subscribes if the store comes back.
    }
  }

  /** Stop draining and unsubscribe from the store. Idempotent. */
  @Override
  public void close() {
    if (!running.compareAndSet(true, false)) {
      return;
    }
    Thread t = thread;
    if (t != null) {
      t.interrupt();
    }
    // Close the store subscription (it removes the queue from the broadcast set) so a stopped
    // follower does not leak a subscriber queue.
    if (subscription instanceof AutoCloseable closeable) {
      try {
        closeable.close();
      } catch (Exception ignored) {
        // best-effort unsubscribe
      }
    }
  }
}
