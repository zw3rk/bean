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
package com.zw3rk.bean.network.protocols.localchainsync;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncResponder;

/**
 * The responder side of the Node-to-Client <b>LocalChainSync</b> (mini-protocol 5). A thin adapter
 * over the shared {@link ChainSyncResponder} state machine (same machine as the N2N {@link
 * com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer}, reusing the {@code ChainSync}
 * codec) whose only difference is the {@code RollForward} payload: it carries the whole
 * <b>block</b> (not just the header) that a local client such as {@code cardano-db-sync} follows,
 * {@code [2, #6.24(bytes .cbor block), tip]} (CBOR-in-CBOR wrapped, as ouroboros-consensus' {@code
 * SerialiseNodeToClient (CardanoBlock)} = {@code wrapCBORinCBOR}).
 *
 * <p>The shared responder waits for the chain to grow <b>event-driven</b> via {@link
 * ChainReader#awaitNextHeader} (no polling) — this server previously re-implemented a 50ms tip poll
 * (the S18 duplication that has now been removed). Run on its own virtual thread; returns when the
 * client is done or the channel closes.
 */
public final class LocalChainSyncServer {

  private final ChainSyncResponder responder;

  public LocalChainSyncServer(MuxChannel channel, ChainReader reader) {
    // N2C RollForward carries the whole block, CBOR-in-CBOR wrapped.
    this.responder =
        new ChainSyncResponder(
            channel, reader, header -> wrappedBlock(reader, header.point()), true);
  }

  /** Serve requests until the client is done or the channel closes. */
  public void run() {
    responder.run();
  }

  /** The whole block at {@code point}, CBOR-in-CBOR (tag 24) wrapped for the wire. */
  private static byte[] wrappedBlock(ChainReader reader, Point point) {
    byte[] block =
        reader
            .block(point)
            .orElseThrow(() -> new MuxException("LocalChainSync: no block at " + point));
    // Egress guard (#199): re-frame a non-segregated Dijkstra body's tx array to the framing its
    // header committed, so an N2C client (cardano-cli, cardano-db-sync, a wallet backend) never
    // receives an indefinite-corrupted body over LocalChainSync — the same healer BlockFetch-serve
    // applies (BlockFetchServer#serveRange). A no-op for Conway / segregated / already-consistent
    // blocks. See BlockView#canonicalBareBlock.
    // Pre-size for the tag-24 wrapper around the block: no buffer regrow on the serve path.
    byte[] canonical = BlockView.canonicalBareBlock(block);
    return new CborWriter(canonical.length + 16).writeCborInCbor(canonical).toByteArray();
  }
}
