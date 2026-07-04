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
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Responder side of BlockFetch (we serve blocks to a peer, acting as a relay). For each
 * requestRange we look the inclusive range up in the {@link ChainReader} and stream it back as a
 * batch (startBatch, a block per entry, batchDone), or reply noBlocks when the range start is not
 * on our chain.
 *
 * <p>Run {@link #run} on its own (virtual) thread; it returns when the peer says it is done or the
 * channel closes.
 */
public final class BlockFetchServer {

  private final MuxChannel channel;
  private final ChainReader reader;
  private final String peer; // the connection label, for attributing a violation
  private final ProtocolViolationLog violations;

  public BlockFetchServer(MuxChannel channel, ChainReader reader) {
    this(channel, reader, "?", ProtocolViolationLog.shared());
  }

  /**
   * As above, attributing any peer protocol violation to {@code peer} and routing it through {@code
   * violations} (so a malformed / out-of-protocol BlockFetch request from this peer is logged with
   * its identity and counted).
   */
  public BlockFetchServer(
      MuxChannel channel, ChainReader reader, String peer, ProtocolViolationLog violations) {
    this.channel = channel;
    this.reader = reader;
    this.peer = peer;
    this.violations = violations;
  }

  /** Serve range requests until the peer is done or the channel closes. */
  public void run() {
    try {
      while (true) {
        BlockFetchRequest request = channel.receive(BlockFetch::decodeRequest);
        switch (request) {
          case BlockFetchRequest.ClientDone ignored -> {
            return;
          }
          case BlockFetchRequest.RequestRange range -> serveRange(range);
        }
      }
    } catch (MuxException disconnected) {
      // peer disconnected / channel closed (also a send after the peer left) — expected, quiet
    } catch (RuntimeException violation) {
      // F1: malformed / out-of-protocol request from the untrusted peer — end cleanly (MUX-W2),
      // attributing the violation to the peer so it is logged + counted (peer de-peerable).
      Responders.endOnViolation(violations, peer, "block-fetch", violation);
    }
  }

  private void serveRange(BlockFetchRequest.RequestRange range) {
    Optional<List<Point>> points = contiguousAvailablePoints(range);
    if (points.isEmpty()) {
      channel.send(BlockFetch.noBlocks());
      return;
    }
    channel.send(BlockFetch.startBatch());
    for (Point point : points.get()) {
      byte[] block =
          reader
              .block(point)
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "block-fetch range body disappeared after preflight at " + point));
      channel.send(BlockFetch.block(block));
    }
    channel.send(BlockFetch.batchDone());
  }

  private Optional<List<Point>> contiguousAvailablePoints(BlockFetchRequest.RequestRange range) {
    List<Point> points = new ArrayList<>();
    Point cursor = range.from();
    if (reader.peekBlock(cursor).isEmpty()) {
      return Optional.empty();
    }
    points.add(cursor);
    while (!cursor.equals(range.to())) {
      Optional<ChainReader.ServedHeader> next = reader.nextHeader(cursor);
      if (next.isEmpty()) {
        return Optional.empty();
      }
      cursor = next.get().point();
      if (reader.peekBlock(cursor).isEmpty()) {
        return Optional.empty();
      }
      points.add(cursor);
    }
    return Optional.of(points);
  }
}
