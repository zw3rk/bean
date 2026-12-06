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
import java.util.List;
import java.util.Optional;

/**
 * Producer (responder) side of {@link LeiosFetch}: answer a consumer's EB/tx pull requests from a
 * {@link Responder} (the local EB + transaction store), terminating on Done.
 *
 * <p>PIN-AT-BUILD: wire per {@link LeiosFetch}; loopback-exercised.
 */
public final class LeiosFetchServer {

  /** Supplies the EB bodies + transactions a peer may pull. */
  public interface Responder {
    /** The EB (with its referenced transactions), if held, for a hash from a MultiBlockRequest. */
    Optional<LeiosFetch.Block> block(byte[] ebHash);

    /** The raw transaction bytes for the given EB indices (a BlockTxsRequest). */
    List<byte[]> txs(byte[] ebHash, List<Integer> indices);
  }

  private final MuxChannel channel;
  private final Responder responder;

  public LeiosFetchServer(MuxChannel channel, Responder responder) {
    this.channel = channel;
    this.responder = responder;
  }

  /** Serve fetch requests until the consumer sends Done or the channel closes. */
  public void run() {
    try {
      while (channel.isOpen()) {
        LeiosFetch msg = channel.receive(LeiosFetch::decode);
        switch (msg) {
          case LeiosFetch.MultiBlockRequest req -> {
            for (byte[] ebHash : req.ebHashes()) {
              responder.block(ebHash).ifPresent(b -> channel.send(b.encode()));
            }
            channel.send(new LeiosFetch.NoMoreBlocks().encode());
          }
          case LeiosFetch.BlockTxsRequest req ->
              channel.send(LeiosFetch.encodeBlockTxs(responder.txs(req.ebHash(), req.indices())));
          case LeiosFetch.Done ignored -> {
            return;
          }
          default ->
              // AD108: Block / BlockTxs / NoMoreBlocks are producer→consumer; the pinned codec
              // fails the decode of a server-only message in StIdle, so end the session.
              throw new com.zw3rk.bean.network.protocols.ProtocolException(
                  "LeiosFetch server received a server-only message: " + msg);
        }
      }
    } catch (MuxException closed) {
      // channel went away — nothing more to serve.
    }
  }
}
