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

import com.zw3rk.bean.index.IndexPoint;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;

/** Thread-safe in-memory Leios object store for tests and short development runs. */
public final class InMemoryLeiosIndex implements LeiosIndex {

  private final Map<HashKey, LeiosEb> ebsByHash = new HashMap<>();
  private final NavigableMap<Long, NavigableSet<HashKey>> ebHashesBySlot = new TreeMap<>();
  private final Map<HashKey, LeiosEbTxRefs> txRefsByEb = new HashMap<>();
  private final Map<HashKey, LeiosDecodeRate> decodeByEb = new HashMap<>();
  private final Map<HashKey, NavigableMap<HashKey, LeiosVote>> votesByEb = new HashMap<>();
  private final Map<HashKey, LeiosRbCert> rbCertsByHash = new HashMap<>();
  private final NavigableMap<IndexPoint, LeiosRbCert> rbCertsByPoint = new TreeMap<>();
  private LeiosFollowerStatus followerStatus = LeiosFollowerStatus.DISABLED;
  private long highWaterSlot;

  @Override
  public synchronized void putEb(LeiosEb eb) {
    Objects.requireNonNull(eb, "eb");
    HashKey key = HashKey.copyOf(eb.ebHash(), "ebHash");
    if (ebsByHash.putIfAbsent(key, eb) == null) {
      ebHashesBySlot.computeIfAbsent(eb.slot(), ignored -> new TreeSet<>()).add(key);
      highWaterSlot = Math.max(highWaterSlot, eb.slot());
    }
  }

  @Override
  public synchronized void putVotes(Collection<LeiosVote> votes) {
    Objects.requireNonNull(votes, "votes");
    for (LeiosVote vote : votes) {
      Objects.requireNonNull(vote, "vote");
      HashKey ebKey = HashKey.copyOf(vote.ebHash(), "vote.ebHash");
      HashKey voterKey = HashKey.copyOf(vote.voter(), "vote.voter");
      votesByEb.computeIfAbsent(ebKey, ignored -> new TreeMap<>()).putIfAbsent(voterKey, vote);
      highWaterSlot = Math.max(highWaterSlot, vote.slot());
    }
  }

  @Override
  public synchronized void putEbTxs(LeiosEbTxRefs txRefs) {
    Objects.requireNonNull(txRefs, "txRefs");
    txRefsByEb.putIfAbsent(HashKey.copyOf(txRefs.ebHash(), "txRefs.ebHash"), txRefs);
  }

  @Override
  public synchronized void putDecodeRate(LeiosDecodeRate decodeRate) {
    Objects.requireNonNull(decodeRate, "decodeRate");
    decodeByEb.put(HashKey.copyOf(decodeRate.ebHash(), "decodeRate.ebHash"), decodeRate);
  }

  @Override
  public synchronized void putRbCert(LeiosRbCert cert) {
    Objects.requireNonNull(cert, "cert");
    HashKey hash = HashKey.copyOf(cert.point().hash(), "cert.point.hash");
    LeiosRbCert previous = rbCertsByHash.put(hash, cert);
    if (previous != null) {
      rbCertsByPoint.remove(previous.point());
    }
    rbCertsByPoint.put(cert.point(), cert);
    highWaterSlot = Math.max(highWaterSlot, cert.point().slot());
  }

  @Override
  public synchronized void updateFollowerStatus(LeiosFollowerStatus status) {
    followerStatus = Objects.requireNonNull(status, "status");
    highWaterSlot = Math.max(highWaterSlot, status.highWaterSlot());
  }

  @Override
  public synchronized void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    ArrayList<LeiosRbCert> rolledBack = new ArrayList<>();
    for (LeiosRbCert cert : rbCertsByPoint.values()) {
      if (shouldRollbackRbCert(cert.point(), target)) {
        rolledBack.add(cert);
      }
    }
    for (LeiosRbCert cert : rolledBack) {
      rbCertsByPoint.remove(cert.point());
      rbCertsByHash.remove(HashKey.copyOf(cert.point().hash(), "cert.point.hash"));
    }
  }

  @Override
  public synchronized void rollbackToOrigin() {
    rbCertsByPoint.clear();
    rbCertsByHash.clear();
  }

  @Override
  public synchronized void pruneBeforeSlot(long slot) {
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative: " + slot);
    }
    NavigableMap<Long, NavigableSet<HashKey>> expired =
        new TreeMap<>(ebHashesBySlot.headMap(slot, false));
    for (NavigableSet<HashKey> keys : expired.values()) {
      for (HashKey key : keys) {
        ebsByHash.remove(key);
        txRefsByEb.remove(key);
        decodeByEb.remove(key);
        votesByEb.remove(key);
      }
    }
    ebHashesBySlot.headMap(slot, false).clear();
    votesByEb
        .entrySet()
        .removeIf(
            entry -> {
              entry.getValue().values().removeIf(vote -> vote.slot() < slot);
              return entry.getValue().isEmpty();
            });
  }

  @Override
  public synchronized Optional<LeiosEb> ebByHash(byte[] ebHash) {
    return Optional.ofNullable(ebsByHash.get(HashKey.copyOf(ebHash, "ebHash")));
  }

  @Override
  public synchronized List<LeiosEb> ebsAtSlot(long slot) {
    NavigableSet<HashKey> keys = ebHashesBySlot.get(slot);
    if (keys == null) {
      return List.of();
    }
    return ebsFor(keys);
  }

  @Override
  public synchronized List<LeiosEb> ebsInRange(long fromSlot, long toSlot) {
    if (fromSlot > toSlot) {
      return List.of();
    }
    ArrayList<LeiosEb> out = new ArrayList<>();
    for (NavigableSet<HashKey> keys :
        ebHashesBySlot.subMap(fromSlot, true, toSlot, true).values()) {
      for (LeiosEb eb : ebsFor(keys)) {
        out.add(eb);
      }
    }
    return List.copyOf(out);
  }

  @Override
  public synchronized List<LeiosVote> votesByEb(byte[] ebHash) {
    NavigableMap<HashKey, LeiosVote> byVoter = votesByEb.get(HashKey.copyOf(ebHash, "ebHash"));
    if (byVoter == null) {
      return List.of();
    }
    return List.copyOf(byVoter.values());
  }

  @Override
  public synchronized List<VoterParticipation> voterParticipation(long fromSlot, long toSlot) {
    if (fromSlot > toSlot) {
      return List.of();
    }
    Map<HashKey, Long> counts = new TreeMap<>();
    for (NavigableMap<HashKey, LeiosVote> byVoter : votesByEb.values()) {
      for (LeiosVote vote : byVoter.values()) {
        if (vote.slot() >= fromSlot && vote.slot() <= toSlot) {
          counts.merge(HashKey.copyOf(vote.voter(), "voter"), 1L, Long::sum);
        }
      }
    }
    ArrayList<VoterParticipation> out = new ArrayList<>(counts.size());
    for (Map.Entry<HashKey, Long> entry : counts.entrySet()) {
      out.add(new VoterParticipation(entry.getKey().copyBytes(), entry.getValue()));
    }
    return List.copyOf(out);
  }

  @Override
  public synchronized Optional<LeiosEbTxRefs> ebTxRefs(byte[] ebHash) {
    return Optional.ofNullable(txRefsByEb.get(HashKey.copyOf(ebHash, "ebHash")));
  }

  @Override
  public synchronized Optional<LeiosDecodeRate> decodeRate(byte[] ebHash) {
    return Optional.ofNullable(decodeByEb.get(HashKey.copyOf(ebHash, "ebHash")));
  }

  @Override
  public synchronized Optional<LeiosRbCert> rbCertByBlockHash(byte[] blockHash) {
    return Optional.ofNullable(rbCertsByHash.get(HashKey.copyOf(blockHash, "blockHash")));
  }

  @Override
  public synchronized List<LeiosRbCert> rbCertsInRange(long fromSlot, long toSlot) {
    if (fromSlot > toSlot) {
      return List.of();
    }
    ArrayList<LeiosRbCert> out = new ArrayList<>();
    for (LeiosRbCert cert : rbCertsByPoint.values()) {
      long slot = cert.point().slot();
      if (slot >= fromSlot && slot <= toSlot) {
        out.add(cert);
      }
    }
    return List.copyOf(out);
  }

  @Override
  public synchronized LeiosStats stats() {
    long voteCount = 0;
    for (NavigableMap<HashKey, LeiosVote> byVoter : votesByEb.values()) {
      voteCount += byVoter.size();
    }
    long txRefCount = 0;
    for (LeiosEbTxRefs refs : txRefsByEb.values()) {
      txRefCount += refs.size();
    }
    return new LeiosStats(
        ebsByHash.size(),
        voteCount,
        txRefCount,
        decodeByEb.size(),
        rbCertsByPoint.size(),
        highWaterSlot);
  }

  @Override
  public synchronized LeiosFollowerStatus followerStatus() {
    return followerStatus;
  }

  private List<LeiosEb> ebsFor(NavigableSet<HashKey> keys) {
    ArrayList<LeiosEb> out = new ArrayList<>(keys.size());
    for (HashKey key : keys) {
      LeiosEb eb = ebsByHash.get(key);
      if (eb != null) {
        out.add(eb);
      }
    }
    return List.copyOf(out);
  }

  private static boolean shouldRollbackRbCert(IndexPoint point, IndexPoint target) {
    return point.slot() > target.slot() || (point.slot() == target.slot() && !point.equals(target));
  }
}
