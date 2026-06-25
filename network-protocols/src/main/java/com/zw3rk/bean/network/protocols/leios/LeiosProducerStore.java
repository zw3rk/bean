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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The CIP-faithful <b>producer-side store-and-forward</b> for bean as a Leios block producer / relay
 * (CIP-0164 §3, §7; ADR-0020, T2.3). A forging node {@link #publishEb publishes} each Endorser Block
 * (with its referenced transaction bodies) and its committee {@link #publishVote votes} here; the
 * three Leios responders serve straight off it:
 *
 * <ul>
 *   <li>{@link LeiosBlockNotifyServer.Source} — announces each held EB ({@code BlockOffer slot,
 *       eb_hash, eb_size}) to downstream peers;
 *   <li>{@link LeiosFetchServer.Responder} — serves an EB body (the real {@link EndorserBlock}) and
 *       its transactions by hash / index;
 *   <li>{@link LeiosVotesServer.Source} — diffuses committee votes.
 * </ul>
 *
 * <p>This is the CIP-faithful counterpart to the demo-wire {@code LeiosRelayStore}: it keys EBs by
 * the real {@link EndorserBlock#id()} (Blake2b-256 of the CIP CBOR), so a downstream fetch hashes
 * the body back to the announced hash byte-exactly (CBOR-in-CBOR tag-24 discipline). Transactions
 * are kept in EB-reference order so a {@code BlockTxsRequest} by index selects the right ones.
 *
 * <p><b>Thread-safe.</b> Forge threads write while server threads poll; the offer queue is drained
 * once per offer (a single downstream consumer per store in the producer model — a multi-peer relay
 * uses the per-subscriber {@code LeiosRelayStore} instead). {@link #markComplete()} ends the
 * notify/votes streams cleanly so a bounded follower terminates.
 */
public final class LeiosProducerStore
    implements LeiosFetchServer.Responder, LeiosBlockNotifyServer.Source {

  /** EB hash (hex) → its body + referenced transactions, served by LeiosFetch. */
  private final Map<String, LeiosFetch.Block> ebs = new ConcurrentHashMap<>();

  /** Pending EB-availability offers to diffuse over LeiosBlockNotify, in publication order. */
  private final List<LeiosBlockNotify> offerQueue = new CopyOnWriteArrayList<>();

  /** Pending committee votes to diffuse over LeiosVotes, in publication order. */
  private final List<LeiosVote> voteQueue = new CopyOnWriteArrayList<>();

  /** Set once no more EBs/votes will be published — ends the notify/votes streams with Done. */
  private final AtomicBoolean complete = new AtomicBoolean(false);

  private static final java.util.HexFormat HEX = java.util.HexFormat.of();

  /**
   * Publish a forged EB (its body + the referenced transaction bodies, in reference order) for the
   * announcing slot {@code slot}. It is then announced over LeiosBlockNotify and servable over
   * LeiosFetch, keyed by {@link EndorserBlock#id()}.
   */
  public synchronized void publishEb(long slot, EndorserBlock eb, List<byte[]> txsInRefOrder) {
    List<byte[]> txs = new ArrayList<>(txsInRefOrder.size());
    for (byte[] t : txsInRefOrder) {
      txs.add(t.clone());
    }
    byte[] ebHash = eb.id();
    ebs.put(HEX.formatHex(ebHash), new LeiosFetch.Block(eb, txs));
    offerQueue.add(new LeiosBlockNotify.BlockOffer(slot, ebHash, eb.encode().length));
  }

  /** Publish a committee vote for diffusion over LeiosVotes. */
  public void publishVote(LeiosVote vote) {
    voteQueue.add(vote);
  }

  /** Signal that no more EBs/votes will be published, so the notify/votes streams may end. */
  public void markComplete() {
    complete.set(true);
  }

  /** Whether {@link #markComplete()} has been called. */
  public boolean finished() {
    return complete.get();
  }

  // ---- LeiosBlockNotifyServer.Source ----------------------------------------

  @Override
  public List<LeiosBlockNotify> poll(int max) {
    return drain(offerQueue, max);
  }

  // ---- votes diffusion ------------------------------------------------------

  /** Up to {@code max} pending votes (drained). */
  public List<LeiosVote> pollVotes(int max) {
    return drain(voteQueue, max);
  }

  /**
   * A {@link LeiosVotesServer.Source} view over this store's vote queue — a separate adapter (rather
   * than implementing the interface on the store) because {@link LeiosVotesServer.Source#poll} and
   * {@link LeiosBlockNotifyServer.Source#poll} share a signature but differ in return type.
   */
  public LeiosVotesServer.Source votesSource() {
    return new LeiosVotesServer.Source() {
      @Override
      public List<LeiosVote> poll(int max) {
        return pollVotes(max);
      }

      @Override
      public boolean finished() {
        return LeiosProducerStore.this.finished();
      }
    };
  }

  // ---- LeiosFetchServer.Responder -------------------------------------------

  @Override
  public Optional<LeiosFetch.Block> block(byte[] ebHash) {
    return Optional.ofNullable(ebs.get(HEX.formatHex(ebHash)));
  }

  @Override
  public List<byte[]> txs(byte[] ebHash, List<Integer> indices) {
    LeiosFetch.Block held = ebs.get(HEX.formatHex(ebHash));
    if (held == null) {
      return List.of();
    }
    List<byte[]> all = held.txs();
    List<byte[]> out = new ArrayList<>(indices.size());
    for (int idx : indices) {
      if (idx >= 0 && idx < all.size()) {
        out.add(all.get(idx));
      }
    }
    return out;
  }

  /** Atomically remove and return up to {@code max} leading items of {@code queue}. */
  private static <T> List<T> drain(List<T> queue, int max) {
    synchronized (queue) {
      int n = Math.min(max, queue.size());
      if (n <= 0) {
        return List.of();
      }
      List<T> out = new ArrayList<>(queue.subList(0, n));
      queue.subList(0, n).clear();
      return out;
    }
  }
}
