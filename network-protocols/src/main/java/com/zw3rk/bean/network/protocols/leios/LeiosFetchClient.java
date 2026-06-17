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
import java.util.ArrayList;
import java.util.List;

/**
 * Consumer (initiator) side of {@link LeiosFetch}: pull EB bodies and the transactions they
 * reference from a producer. This is the follow-path fetcher that, once a {@link LeiosBlockNotify}
 * offer or a {@link LeiosAnnounce} announcement arrives, retrieves the actual EB + tx bytes to
 * validate and feed cert verification / ledger application.
 *
 * <p>PIN-AT-BUILD: wire per {@link LeiosFetch}; loopback-exercised, not against a live peer.
 */
public final class LeiosFetchClient {

  private final MuxChannel channel;

  public LeiosFetchClient(MuxChannel channel) {
    this.channel = channel;
  }

  /**
   * Request the given EBs (with their referenced transactions); collect every {@code Block} reply.
   */
  public List<LeiosFetch.Block> fetchBlocks(List<byte[]> ebHashes) {
    channel.send(new LeiosFetch.MultiBlockRequest(ebHashes).encode());
    List<LeiosFetch.Block> blocks = new ArrayList<>();
    while (true) {
      LeiosFetch msg = channel.receive(LeiosFetch::decode);
      switch (msg) {
        case LeiosFetch.Block b -> blocks.add(b);
        case LeiosFetch.NoMoreBlocks ignored -> {
          return blocks;
        }
        default -> throw new ProtocolException("unexpected LeiosFetch reply to MultiBlockRequest");
      }
    }
  }

  /** Request specific transactions of an EB by sequence index; return their raw bytes. */
  public List<byte[]> fetchTxs(byte[] ebHash, List<Integer> indices) {
    channel.send(new LeiosFetch.BlockTxsRequest(ebHash, indices).encode());
    LeiosFetch msg = channel.receive(LeiosFetch::decode);
    if (msg instanceof LeiosFetch.BlockTxs t) {
      return t.txs();
    }
    throw new ProtocolException("unexpected LeiosFetch reply to BlockTxsRequest");
  }

  /** End the protocol. */
  public void done() {
    channel.send(new LeiosFetch.Done().encode());
  }
}
