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
package com.zw3rk.bean.node.forge;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongUnaryOperator;

/**
 * The seam that hands the verified-but-unadopted body of H to the speculative pre-build (plan item
 * 3). The block-fetch paths call {@link #offer} the moment H's body is hash-verified and BEFORE the
 * ledger and {@code addBlock}; every pool's speculative build subscribes. Holds at most the latest
 * offer (I6).
 *
 * <p>One feed per process ({@link #shared()}): the follow paths are process-wide and pools are
 * many. {@link #offer} is fire-and-forget: it never throws into the fetch path and never blocks it
 * on a consumer's work (a consumer only records the offer and queues its build).
 */
public final class PendingParentFeed {

  private static final PendingParentFeed SHARED = new PendingParentFeed();

  /** The process-wide feed. */
  public static PendingParentFeed shared() {
    return SHARED;
  }

  private final AtomicReference<PendingParent> latest = new AtomicReference<>();
  private final CopyOnWriteArrayList<Consumer<PendingParent>> subscribers =
      new CopyOnWriteArrayList<>();
  private final AtomicBoolean attached = new AtomicBoolean();
  private final Set<String> ownIssuers = ConcurrentHashMap.newKeySet();
  private volatile LongUnaryOperator epochOf = slot -> -1L;

  /** A shadow is wired: the follow paths offer, so the feed is live. */
  public void attachProducer() {
    attached.set(true);
  }

  public boolean attached() {
    return attached.get();
  }

  /** Whether anyone listens; the follow paths skip all work when nobody does. */
  public boolean hasSubscribers() {
    return !subscribers.isEmpty();
  }

  public void subscribe(Consumer<PendingParent> consumer) {
    subscribers.add(consumer);
  }

  public void unsubscribe(Consumer<PendingParent> consumer) {
    subscribers.remove(consumer);
  }

  /** The hex of an issuer vkey hash (the pool id) of one of OUR pools. */
  public void registerOwnIssuer(byte[] issuerVkeyHash) {
    ownIssuers.add(java.util.HexFormat.of().formatHex(issuerVkeyHash));
  }

  public boolean isOwnIssuer(byte[] issuerVkeyHash) {
    return ownIssuers.contains(java.util.HexFormat.of().formatHex(issuerVkeyHash));
  }

  /** slot -> epoch (the wiring's {@code EpochSchedule}); unknown before it is set. */
  public void setEpochOf(LongUnaryOperator epochOf) {
    this.epochOf = epochOf;
  }

  public long epochOf(long slot) {
    try {
      return epochOf.applyAsLong(slot);
    } catch (RuntimeException e) {
      return -1L;
    }
  }

  /** H's body was fetched and hash-verified; a subscriber's RuntimeException never escapes. */
  public void offer(PendingParent parent) {
    latest.set(parent);
    for (Consumer<PendingParent> s : subscribers) {
      try {
        s.accept(parent);
      } catch (RuntimeException e) {
        // a speculative consumer's bug must never disturb the fetch path. An Error (OOM, stack
        // overflow) is NOT contained here (ZD179, WS78): it propagates to the calling thread's
        // handler instead of being swallowed.
      }
    }
  }

  /** The latest offer, or null. */
  public PendingParent latest() {
    return latest.get();
  }

  /** Forget the latest offer (tests, and slot hygiene). */
  public void clear() {
    latest.set(null);
  }
}
