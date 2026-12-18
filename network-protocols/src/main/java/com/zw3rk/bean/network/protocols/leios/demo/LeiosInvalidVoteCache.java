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
package com.zw3rk.bean.network.protocols.leios.demo;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * BF-4: the verdicts {@link LeiosLateVoteGate} has already paid for, shared by every LeiosNotify
 * connection of one node, so a peer that reconnects (or a second peer) cannot buy the same work
 * again by replaying the same vote.
 *
 * <p>Keyed by the vote's full identity {@code (rbHash, voterId, signature)} — {@link
 * LeiosVoteBuffer.VoteKey}, the key the dedup gate and the vote buffer use — so a verdict about one
 * signature never speaks for another signature of the same seat. Two verdicts are held:
 *
 * <ul>
 *   <li>{@link Kind#INVALID_SIGNATURE}: a late vote whose signature does not verify under its
 *       seat's key. A replay is penalized again without another pairing.
 *   <li>{@link Kind#LATE}: a late vote whose signature verified (or could not be checked). A replay
 *       is dropped without another pairing and without a penalty.
 * </ul>
 *
 * <p><b>Bounded twice.</b> At most {@code capacity} entries (insertion order, the oldest evicted
 * first) and each entry lives {@code ttlMillis}. Expiry is safe: once a vote's deadline plus the
 * grace has passed, the gate refuses it on the clock alone, which costs no pairing either. The
 * default bound ({@link #DEFAULT_CAPACITY} × roughly 200 bytes) stays under 2 MiB.
 *
 * <p>Thread-safe: one monitor over the map. It is reached only for votes already found late, never
 * on the on-time path.
 */
public final class LeiosInvalidVoteCache {

  /** Entries held by default: over nine magic-164 committees' worth of distinct late votes. */
  public static final int DEFAULT_CAPACITY = 8192;

  /**
   * How long a verdict is held by default: five minutes, well past upstream's receive deadline plus
   * {@link LeiosLateVoteGate#VOTE_LATE_GRACE_MILLIS}, after which the clock alone refuses the vote.
   */
  public static final long DEFAULT_TTL_MILLIS = 300_000L;

  /** What was proven about a cached vote. */
  public enum Kind {
    /** The signature does not verify under the claimed seat's key. */
    INVALID_SIGNATURE,
    /** Late, and not proven invalid (valid, or not checkable here). */
    LATE
  }

  private record Entry(Kind kind, long expiresAtMillis) {}

  private final int capacity;
  private final long ttlMillis;
  private final LinkedHashMap<LeiosVoteBuffer.VoteKey, Entry> entries = new LinkedHashMap<>();
  private final AtomicLong evicted = new AtomicLong();
  private final AtomicLong expired = new AtomicLong();

  /** A cache with the default bounds. */
  public LeiosInvalidVoteCache() {
    this(DEFAULT_CAPACITY, DEFAULT_TTL_MILLIS);
  }

  /**
   * @param capacity the most entries held, at least 1
   * @param ttlMillis how long an entry lives, at least 1 ms
   */
  public LeiosInvalidVoteCache(int capacity, long ttlMillis) {
    if (capacity < 1 || ttlMillis < 1) {
      throw new IllegalArgumentException(
          "an invalid-vote cache needs a positive bound: capacity="
              + capacity
              + " ttl="
              + ttlMillis
              + " ms");
    }
    this.capacity = capacity;
    this.ttlMillis = ttlMillis;
  }

  /**
   * The verdict held for {@code vote} at {@code nowMillis}, or {@code null}; drops it if expired.
   */
  public Kind lookup(DemoLeiosNotify.Vote vote, long nowMillis) {
    LeiosVoteBuffer.VoteKey probe = LeiosVoteBuffer.VoteKey.probe(vote);
    synchronized (entries) {
      Entry e = entries.get(probe);
      if (e == null) {
        return null;
      }
      if (nowMillis >= e.expiresAtMillis()) {
        entries.remove(probe);
        expired.incrementAndGet();
        return null;
      }
      return e.kind();
    }
  }

  /** Hold {@code kind} for {@code vote} from {@code nowMillis} for the TTL. */
  public void record(DemoLeiosNotify.Vote vote, Kind kind, long nowMillis) {
    LeiosVoteBuffer.VoteKey key = LeiosVoteBuffer.VoteKey.probe(vote);
    key.ownBytes(); // the vote's arrays are borrowed: the key must outlive them
    Entry entry = new Entry(kind, nowMillis + ttlMillis);
    synchronized (entries) {
      entries.remove(key); // a re-record moves the entry to the young end
      entries.put(key, entry);
      dropExpiredOldest(nowMillis);
      Iterator<Map.Entry<LeiosVoteBuffer.VoteKey, Entry>> oldest = entries.entrySet().iterator();
      while (entries.size() > capacity && oldest.hasNext()) {
        oldest.next();
        oldest.remove();
        evicted.incrementAndGet();
      }
    }
  }

  /** Drop expired entries from the old end (they expire in insertion order). Caller holds lock. */
  private void dropExpiredOldest(long nowMillis) {
    Iterator<Entry> oldest = entries.values().iterator();
    while (oldest.hasNext()) {
      if (nowMillis < oldest.next().expiresAtMillis()) {
        return;
      }
      oldest.remove();
      expired.incrementAndGet();
    }
  }

  /** Entries held now (tests/ops). */
  public int size() {
    synchronized (entries) {
      return entries.size();
    }
  }

  /** Entries dropped to stay within the capacity (tests/ops). */
  public long evicted() {
    return evicted.get();
  }

  /** Entries dropped because their TTL ran out (tests/ops). */
  public long expired() {
    return expired.get();
  }
}
