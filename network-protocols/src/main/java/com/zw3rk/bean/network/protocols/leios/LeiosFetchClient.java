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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Consumer (initiator) side of {@link LeiosFetch}: pull EB bodies and the transactions they
 * reference from a producer. This is the follow-path fetcher that, once a {@link LeiosBlockNotify}
 * offer or a {@link LeiosAnnounce} announcement arrives, retrieves the actual EB + tx bytes to
 * validate and feed cert verification / ledger application.
 *
 * <p>PIN-AT-BUILD: wire per {@link LeiosFetch}; loopback-exercised, not against a live peer.
 */
public final class LeiosFetchClient {

  /**
   * CRITICAL-01: LeiosFetch is request-response (I request specific EBs/txs; the producer owes the
   * reply promptly), so every receive is bounded — mirroring {@code
   * BlockFetchClient.DEFAULT_MESSAGE_TIMEOUT_NANOS}. A producer that answers a MultiBlockRequest/
   * BlockTxsRequest with silence can no longer park the consumer vthread forever. (Contrast
   * LeiosAnnounce, a blocking subscription that legitimately waits indefinitely between blocks.)
   */
  public static final long DEFAULT_MESSAGE_TIMEOUT_NANOS = 60_000_000_000L;

  private final MuxChannel channel;
  private final long messageTimeoutNanos;

  public LeiosFetchClient(MuxChannel channel) {
    this(channel, DEFAULT_MESSAGE_TIMEOUT_NANOS);
  }

  public LeiosFetchClient(MuxChannel channel, long messageTimeoutNanos) {
    this.channel = channel;
    this.messageTimeoutNanos = messageTimeoutNanos;
  }

  /**
   * Request the given EBs (with their referenced transactions); collect the {@code Block} replies.
   *
   * <p>N-W3: the collect is bounded by the request. The producer owes at most one {@code Block} per
   * requested hash ({@link LeiosFetchServer} skips hashes it does not hold, so fewer is honest), so
   * a reply beyond {@code ebHashes.size()}, a block whose EB id matches no requested hash, a
   * repeated EB, or a block carrying more transactions than its EB references is a protocol
   * violation and fails the fetch before it is appended. Together with the mux per-message bound
   * this caps the decoded result at {@code ebHashes.size()} messages and the whole exchange at
   * {@code ebHashes.size() + 1} receives.
   */
  public List<LeiosFetch.Block> fetchBlocks(List<byte[]> ebHashes) {
    // The request owns a private copy of the hashes (see MultiBlockRequest), so the set below
    // wraps those copies instead of cloning the caller's arrays a second time.
    LeiosFetch.MultiBlockRequest request = new LeiosFetch.MultiBlockRequest(ebHashes);
    channel.send(request.encode());

    Set<ByteBuffer> requested = new HashSet<>(request.ebHashes().size() * 2);
    for (byte[] h : request.ebHashes()) {
      requested.add(ByteBuffer.wrap(h));
    }
    List<LeiosFetch.Block> blocks = new ArrayList<>();
    Set<ByteBuffer> seen = new HashSet<>();
    while (true) {
      LeiosFetch msg = channel.receive(LeiosFetch::decode, messageTimeoutNanos);
      switch (msg) {
        case LeiosFetch.Block b -> {
          if (blocks.size() >= ebHashes.size()) {
            throw new ProtocolException(
                "LeiosFetch: more Block replies than the " + ebHashes.size() + " requested");
          }
          if (b.txs().size() > b.eb().references().size()) {
            throw new ProtocolException(
                "LeiosFetch: Block carries "
                    + b.txs().size()
                    + " txs but its EB references "
                    + b.eb().references().size());
          }
          ByteBuffer id = ByteBuffer.wrap(b.eb().id());
          if (!requested.contains(id)) {
            throw new ProtocolException("LeiosFetch: Block reply for an EB that was not requested");
          }
          if (!seen.add(id)) {
            throw new ProtocolException("LeiosFetch: duplicate Block reply");
          }
          bindTxsToReferences(b);
          blocks.add(b);
        }
        case LeiosFetch.NoMoreBlocks ignored -> {
          return blocks;
        }
        default -> throw new ProtocolException("unexpected LeiosFetch reply to MultiBlockRequest");
      }
    }
  }

  /**
   * C28: the EB id commits only to the reference map, so each served entry is held to its
   * reference: Blake2b-256 of the served bytes is {@code txHash} and their length is {@code txSize}
   * (ouroboros-consensus {@code 7db3f7c0}, {@code LeiosDemoLogic.hs:1217-1248}). A reply may carry
   * fewer entries than references; the entries it does carry are checked in order.
   */
  private static void bindTxsToReferences(LeiosFetch.Block b) {
    List<EndorserBlock.TxRef> refs = b.eb().references();
    for (int i = 0; i < b.txs().size(); i++) {
      byte[] tx = b.txs().get(i);
      EndorserBlock.TxRef ref = refs.get(i);
      if (tx.length != ref.txSize()) {
        throw new ProtocolException(
            "LeiosFetch: tx "
                + i
                + " has "
                + tx.length
                + " bytes, its EB reference says "
                + ref.txSize());
      }
      if (!Arrays.equals(Blake2b.hash256(tx), ref.txHash())) {
        throw new ProtocolException("LeiosFetch: tx " + i + " does not hash to its EB reference");
      }
    }
  }

  /** Request specific transactions of an EB by sequence index; return their raw bytes. */
  public List<byte[]> fetchTxs(byte[] ebHash, List<Integer> indices) {
    channel.send(new LeiosFetch.BlockTxsRequest(ebHash, indices).encode());
    LeiosFetch msg = channel.receive(LeiosFetch::decode, messageTimeoutNanos);
    if (msg instanceof LeiosFetch.BlockTxs t) {
      // AD107: a reply may carry fewer txs than requested, never more. (Hash/size binding needs
      // the EB references, which this call does not receive.)
      if (t.txs().size() > indices.size()) {
        throw new ProtocolException(
            "LeiosFetch: BlockTxs carries "
                + t.txs().size()
                + " txs for "
                + indices.size()
                + " requested indices");
      }
      return t.txs();
    }
    throw new ProtocolException("unexpected LeiosFetch reply to BlockTxsRequest");
  }

  /** End the protocol. */
  public void done() {
    channel.send(new LeiosFetch.Done().encode());
  }
}
