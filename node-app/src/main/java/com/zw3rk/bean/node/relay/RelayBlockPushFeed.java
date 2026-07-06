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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.consensus.ForgeLoop;
import java.time.Duration;
import java.util.Optional;

/**
 * The producer-side bridge from the forge to the block-push initiators (SW-2 / #172): a
 * single-slot, latest-wins, event-driven feed that {@link ForgeLoop} publishes each freshly-forged
 * block into (via {@link ForgeLoop.BlockPushSink}, at the same #169 site the {@code
 * PendingHeaderBuffer} is published) and that every relay's {@link RelayBlockPushClient} drains.
 *
 * <p><b>Latest-wins, single slot.</b> Only the most recent forge is held; if forges outpace a push
 * (they never do on a real chain — forges are seconds/minutes apart, a push is milliseconds), an
 * older entry is superseded and that block reaches the relay via its normal pull follow instead
 * (push is best-effort-fast, pull is the correctness backstop). The monotone {@code version} lets a
 * client push each forge exactly once and skip a backlog on (re)connect.
 *
 * <p><b>Fan-out to N relays.</b> One feed backs every relay client (each network's producer dials a
 * handful of relays); each client keeps its own version cursor, so they push independently off the
 * one shared latest forge. The publish is off the forge critical path — {@code offer} takes the
 * monitor only to swap the slot + {@code notifyAll}, never blocking the block-producer thread.
 *
 * <p><b>Thread-safety:</b> a small mutable slot guarded by {@code this}; the block-producer thread
 * {@code offer}s, many relay-client virtual threads {@code awaitNext}. Confined here, documented
 * per CLAUDE.md (mutable state kept minimal behind a clear synchronization contract).
 */
public final class RelayBlockPushFeed
    implements ForgeLoop.BlockPushSink, RelayBlockPushClient.BlockSource {

  private long version;
  private byte[] header;
  private byte[] block;
  private boolean closed;

  // ---- ForgeLoop.BlockPushSink (the block-producer thread publishes) ----------------------------

  /**
   * Publish a freshly forged block (the exact ns8Header + cardanoBlock bytes the ChainDB stored),
   * called from {@link ForgeLoop} right after the block is confirmed on-chain. Supersedes any
   * un-pushed earlier forge (single slot) and wakes every parked {@link #awaitNext}.
   */
  @Override
  public synchronized void offer(byte[] ns8Header, byte[] cardanoBlock) {
    this.header = ns8Header.clone();
    this.block = cardanoBlock.clone();
    this.version++;
    notifyAll();
  }

  // ---- RelayBlockPushClient.BlockSource (relay-client threads drain) ----------------------------

  @Override
  public synchronized long currentVersion() {
    return version;
  }

  @Override
  public synchronized Optional<Next> awaitNext(long lastVersion, Duration timeout) {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (version <= lastVersion && !closed) {
      long left = deadline - System.nanoTime();
      if (left <= 0) {
        return Optional.empty();
      }
      try {
        wait(Math.max(1, left / 1_000_000L), (int) (left % 1_000_000L));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return Optional.empty();
      }
    }
    if (version <= lastVersion || header == null) {
      return Optional.empty(); // closed with nothing newer
    }
    return Optional.of(new Next(version, header, block));
  }

  /**
   * Wake any client parked in {@link #awaitNext} so it does not sleep out its timeout on shutdown.
   */
  public synchronized void close() {
    closed = true;
    notifyAll();
  }
}
