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
package com.zw3rk.bean.network.protocols.blockfetch;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.ArrayList;
import java.util.List;

/** Initiator side of BlockFetch: request an inclusive range and collect the batch. */
public final class BlockFetchClient {

  private final MuxChannel channel;

  public BlockFetchClient(MuxChannel channel) {
    this.channel = channel;
  }

  /**
   * Fetch the inclusive range {@code [from, to]}, returning each block's raw
   * (era-tagged) bytes in order. Empty if the server reports no blocks.
   */
  public List<byte[]> fetchRange(Point from, Point to) {
    channel.send(BlockFetch.requestRange(from, to));
    BlockFetchMessage first = channel.receive(BlockFetch::decode);
    if (first instanceof BlockFetchMessage.NoBlocks) {
      return List.of();
    }
    if (!(first instanceof BlockFetchMessage.StartBatch)) {
      throw new ProtocolException("expected StartBatch or NoBlocks, got " + first);
    }
    List<byte[]> blocks = new ArrayList<>();
    while (true) {
      BlockFetchMessage message = channel.receive(BlockFetch::decode);
      switch (message) {
        case BlockFetchMessage.Block block -> blocks.add(block.raw());
        case BlockFetchMessage.BatchDone done -> {
          return blocks;
        }
        default -> throw new ProtocolException("unexpected message within batch: " + message);
      }
    }
  }
}
