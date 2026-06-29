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
    // N2N-6: stream the range block-by-block (fetch one, send, release) instead of materialising
    // the whole inclusive range in memory. A peer requesting a span up to the tip would otherwise
    // force us to load every block on-heap at once — an asymmetric memory/disk amplification.
    // Same wire output as before (startBatch, blocks in chain order, batchDone).
    Optional<byte[]> first = reader.block(range.from());
    if (first.isEmpty()) {
      channel.send(BlockFetch.noBlocks()); // range start not on our chain
      return;
    }
    channel.send(BlockFetch.startBatch());
    channel.send(BlockFetch.block(first.get()));
    Point cursor = range.from();
    while (!cursor.equals(range.to())) {
      Optional<ChainReader.ServedHeader> next = reader.nextHeader(cursor);
      if (next.isEmpty()) {
        break; // ran off the tip before reaching `to`
      }
      cursor = next.get().point();
      reader.block(cursor).ifPresent(b -> channel.send(BlockFetch.block(b)));
    }
    channel.send(BlockFetch.batchDone());
  }
}
