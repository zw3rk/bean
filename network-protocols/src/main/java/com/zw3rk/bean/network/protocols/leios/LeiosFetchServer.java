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
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import java.util.List;
import java.util.Optional;

/** Responder side of the LeiosFetch mini-protocol. */
public final class LeiosFetchServer {

  public interface Responder {
    Optional<LeiosFetch.Block> block(byte[] ebHash);

    List<byte[]> txs(byte[] ebHash, byte[] txIndexesBitmap);
  }

  private final MuxChannel channel;
  private final Responder responder;
  private final String peer;
  private final ProtocolViolationLog violations;

  public LeiosFetchServer(MuxChannel channel, Responder responder) {
    this(channel, responder, "?", ProtocolViolationLog.shared());
  }

  public LeiosFetchServer(
      MuxChannel channel, Responder responder, String peer, ProtocolViolationLog violations) {
    this.channel = channel;
    this.responder = responder;
    this.peer = peer;
    this.violations = violations;
  }

  public void run() {
    try {
      while (channel.isOpen()) {
        LeiosFetch msg = channel.receive(LeiosFetch::decode);
        switch (msg) {
          case LeiosFetch.MultiBlockRequest request -> serveBlocks(request.ebHashes());
          case LeiosFetch.BlockTxsRequest request ->
              channel.send(
                  new LeiosFetch.BlockTxs(
                          responder.txs(request.ebHash(), request.txIndexesBitmap()))
                      .encode());
          case LeiosFetch.Done ignored -> {
            return;
          }
          case LeiosFetch.Block ignored ->
              throw new ProtocolException("LeiosFetch server received a reply message");
          case LeiosFetch.NoMoreBlocks ignored ->
              throw new ProtocolException("LeiosFetch server received a reply message");
          case LeiosFetch.BlockTxs ignored ->
              throw new ProtocolException("LeiosFetch server received a reply message");
        }
      }
    } catch (MuxException closed) {
      // peer disconnected
    } catch (RuntimeException violation) {
      Responders.endOnViolation(violations, peer, "leios-fetch", violation);
    }
  }

  private void serveBlocks(List<byte[]> ebHashes) {
    for (byte[] ebHash : ebHashes) {
      responder.block(ebHash).ifPresent(block -> channel.send(block.encode()));
    }
    channel.send(new LeiosFetch.NoMoreBlocks().encode());
  }
}
