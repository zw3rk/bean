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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Initiator side of the LeiosFetch request/response mini-protocol. */
public final class LeiosFetchClient {

  public static final Duration DEFAULT_RESPONSE_TIMEOUT = Duration.ofSeconds(30);

  private final MuxChannel channel;
  private final long responseTimeoutNanos;

  public LeiosFetchClient(MuxChannel channel) {
    this(channel, DEFAULT_RESPONSE_TIMEOUT);
  }

  public LeiosFetchClient(MuxChannel channel, Duration responseTimeout) {
    this.channel = Objects.requireNonNull(channel, "channel");
    Duration timeout = Objects.requireNonNull(responseTimeout, "responseTimeout");
    if (timeout.isNegative()) {
      throw new IllegalArgumentException("responseTimeout must be non-negative: " + timeout);
    }
    this.responseTimeoutNanos = timeout.toNanos();
  }

  public List<LeiosFetch.Block> blocks(List<byte[]> ebHashes) {
    channel.send(new LeiosFetch.MultiBlockRequest(ebHashes).encode());
    int maxBlocks = ebHashes.size();
    List<LeiosFetch.Block> blocks = new ArrayList<>();
    while (channel.isOpen()) {
      LeiosFetch msg = channel.receive(LeiosFetch::decode, responseTimeoutNanos);
      switch (msg) {
        case LeiosFetch.Block block -> {
          if (blocks.size() >= maxBlocks) {
            throw new ProtocolException(
                "peer returned more LeiosFetch.Block messages than requested hashes ("
                    + maxBlocks
                    + "): "
                    + (blocks.size() + 1)
                    + ">"
                    + maxBlocks);
          }
          blocks.add(block);
        }
        case LeiosFetch.NoMoreBlocks ignored -> {
          return List.copyOf(blocks);
        }
        case LeiosFetch.BlockTxs ignored ->
            throw new ProtocolException("unexpected LeiosFetch reply to MultiBlockRequest");
        case LeiosFetch.MultiBlockRequest ignored ->
            throw new ProtocolException("unexpected LeiosFetch reply to MultiBlockRequest");
        case LeiosFetch.BlockTxsRequest ignored ->
            throw new ProtocolException("unexpected LeiosFetch reply to MultiBlockRequest");
        case LeiosFetch.Done ignored ->
            throw new ProtocolException("unexpected LeiosFetch reply to MultiBlockRequest");
      }
    }
    return List.copyOf(blocks);
  }

  public List<byte[]> txs(byte[] ebHash, byte[] txIndexesBitmap) {
    channel.send(new LeiosFetch.BlockTxsRequest(ebHash, txIndexesBitmap).encode());
    LeiosFetch msg = channel.receive(LeiosFetch::decode, responseTimeoutNanos);
    if (msg instanceof LeiosFetch.BlockTxs txs) {
      return txs.txs();
    }
    throw new ProtocolException("unexpected LeiosFetch reply to BlockTxsRequest");
  }

  public void done() {
    channel.send(new LeiosFetch.Done().encode());
  }
}
