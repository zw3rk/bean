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
package com.zw3rk.bean.index.ingest;

import com.zw3rk.bean.index.InMemoryBlockStore;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * A live N2N {@link ChainSyncFollower.BlockSource} (ADR-0011, Tier&nbsp;0) — follows a relay/node
 * over the public Ouroboros N2N protocols and feeds the index. It composes only the rank-&le;2
 * primitives bean-index already depends on — {@link Mux#connectTcp} (network-mux), {@link
 * HandshakeClient}, {@link ChainSyncClient} (headers), {@link BlockFetchClient} (bodies) — so it
 * needs <b>no {@code node-app} dependency</b> and reimplements none of the node's duplex/relay
 * machinery: it is a read-only follower (handshake → intersect → for each RollForward header,
 * block-fetch the body, decode, emit a {@link ChainEvent}; RollBackward maps straight through).
 *
 * <p>Bounded by {@code maxBlocks} per {@code stream} call so a catch-up run is finite; the {@link
 * ChainSyncFollower} re-invokes to keep following (resume picks up from the new tip). Tested live
 * against the Preview relay (gated integration test).
 */
public final class N2nBlockSource implements ChainSyncFollower.BlockSource {

  private final String host;
  private final int port;
  private final long networkMagic;
  private final int maxBlocks;
  private final int connectTimeoutMillis;
  // Nullable: when set, each followed (Conway-tip) block's verbatim bytes are retained here so the
  // Ogmios firehose can stream the tip on a snapshot+follow deployment with no settled block store.
  private final InMemoryBlockStore tipBlocks;
  // The bearer of the CURRENT stream() call, tracked solely so an out-of-band abort ({@link
  // #close()}, task #42) can force it shut and unwind a worker blocked in a network read. Confined
  // mutable state (documented exception to the immutability default): written at the start of each
  // stream() and read by close() from another thread, so it is volatile for visibility. Sequential
  // stream() calls (the catch-up retry loop never streams concurrently) each replace it; a stale
  // reference points at an already-closed bearer, so closing it is a harmless no-op.
  private volatile Mux activeMux;

  record VerifiedRollForward(BlockHeader header, IngestBlock block, byte[] bareBlock) {
    VerifiedRollForward {
      bareBlock = bareBlock.clone();
    }

    @Override
    public byte[] bareBlock() {
      return bareBlock.clone();
    }
  }

  public N2nBlockSource(String host, int port, long networkMagic, int maxBlocks) {
    this(host, port, networkMagic, maxBlocks, 10_000, null);
  }

  public N2nBlockSource(
      String host, int port, long networkMagic, int maxBlocks, InMemoryBlockStore tipBlocks) {
    this(host, port, networkMagic, maxBlocks, 10_000, tipBlocks);
  }

  public N2nBlockSource(
      String host,
      int port,
      long networkMagic,
      int maxBlocks,
      int connectTimeoutMillis,
      InMemoryBlockStore tipBlocks) {
    this.host = host;
    this.port = port;
    this.networkMagic = networkMagic;
    this.maxBlocks = maxBlocks;
    this.connectTimeoutMillis = connectTimeoutMillis;
    this.tipBlocks = tipBlocks;
  }

  @Override
  public void stream(Optional<IndexPoint> resumeFrom, Consumer<ChainEvent> sink) throws Exception {
    Point start = resumeFrom.map(p -> Point.at(p.slot(), p.hash())).orElse(Point.ORIGIN);

    try (Mux mux = Mux.connectTcp(host, port, connectTimeoutMillis)) {
      activeMux = mux; // publish for a possible out-of-band close() (task #42)
      HandshakeResult handshake =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
      if (!(handshake instanceof HandshakeResult.Accepted)) {
        throw new IllegalStateException(
            "N2N handshake refused by " + host + ":" + port + ": " + handshake);
      }

      ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));

      // Position the cursor: at our resume point if the peer still has it, else fall back to
      // origin.
      ChainSyncMessage intersect = chainSync.findIntersect(List.of(start));
      if (!(intersect instanceof ChainSyncMessage.IntersectFound) && !start.isOrigin()) {
        intersect = chainSync.findIntersect(List.of(Point.ORIGIN));
      }
      chainSync
          .requestNext(); // the first reply is a RollBackward to the intersection — cursor only

      // Bound by blocks *followed* (RollForward messages), not Conway blocks *delivered*, so a
      // pre-Conway range (e.g. Preview's Babbage genesis, which we skip) still terminates the call.
      int followed = 0;
      while (followed < maxBlocks) {
        ChainSyncMessage update = chainSync.requestNext();
        if (update instanceof ChainSyncMessage.RollForward rollForward) {
          emitRollForward(rollForward, blockFetch, sink);
          followed++;
        } else if (update instanceof ChainSyncMessage.RollBackward rollBackward) {
          emitRollBackward(rollBackward, sink);
        } else if (update instanceof ChainSyncMessage.Done) {
          break;
        }
      }
    }
  }

  /**
   * Force-close the bearer of the in-flight {@link #stream} call (task&nbsp;#42): an aborted /
   * timed-out accounting catch-up calls this so a worker blocked in {@code chainSync.requestNext()}
   * unwinds promptly — closing the bearer makes the blocking read throw (see {@link Mux#close()}).
   * Idempotent and best-effort: a no-op when no stream is in flight, and harmless when the bearer
   * has already closed (its own try-with-resources, or a prior {@code close()}).
   */
  @Override
  public void close() {
    Mux mux = activeMux;
    if (mux != null) {
      mux.close();
    }
  }

  /** Block-fetch + decode a rolled-forward Conway/Dijkstra ranking block and emit it. */
  private boolean emitRollForward(
      ChainSyncMessage.RollForward rollForward,
      BlockFetchClient blockFetch,
      Consumer<ChainEvent> sink) {
    BlockHeader header = BlockHeader.decode(rollForward.header());
    if (!header.isParsed()) {
      return false; // skip pre-Conway/unknown eras
    }
    Point point = Point.at(header.slot(), header.headerHash());
    List<byte[]> bodies = blockFetch.fetchRange(point, point);
    if (bodies.isEmpty()) {
      return false;
    }
    Optional<VerifiedRollForward> verified =
        verifyFetchedRollForward(rollForward, bodies.get(0));
    if (verified.isEmpty()) {
      return false;
    }
    VerifiedRollForward roll = verified.get();
    if (tipBlocks != null) {
      // Retain the verified bare block so the Ogmios firehose can stream the tip (nextBlock serves
      // whole blocks); a snapshot+follow deployment has no settled block store otherwise.
      tipBlocks.put(header.blockNo(), header.headerHash(), roll.bareBlock());
    }
    // origin's CardanoBlockDecode already decoded the body (Conway/Dijkstra) and captured the staged
    // Leios ranking block; enrich it with the block issuer's pool id (Blake2b-224 of the cold vkey)
    // from the header — the ledger-accounting reward-calc input (per-pool blocks produced). Without
    // it a boundary crossed live or during the relay catch-up (AccountingRelayCatchup) would compute
    // empty pool reward tallies. header.issuerVkeyHash() is the same pool id
    // MultiEraBlockDecoder.issuerPoolId derives for a Conway block, so the settled-store fold and the
    // relay fetch attribute blocks identically.
    sink.accept(new ChainEvent.RollForward(roll.block()));
    return true;
  }

  static Optional<VerifiedRollForward> verifyFetchedRollForward(
      ChainSyncMessage.RollForward rollForward, byte[] fetchedBlock) {
    BlockHeader header = BlockHeader.decode(rollForward.header());
    if (!header.isParsed()) {
      return Optional.empty(); // skip pre-Conway/unknown eras
    }
    Point point = Point.at(header.slot(), header.headerHash());
    FetchedBlockVerifier.VerifiedBlock verified =
        FetchedBlockVerifier.verify(fetchedBlock, header, point);
    BlockView view = verified.view();
    Optional<IngestBlock> decoded =
        CardanoBlockDecode.decode(
            view, new IndexPoint(header.slot(), header.headerHash()), header.blockNo());
    if (decoded.isEmpty()) {
      return Optional.empty();
    }
    IngestBlock base = decoded.get();
    IngestBlock block =
        new IngestBlock(
            base.point(),
            base.blockNo(),
            base.transactions(),
            base.protoMajor(),
            base.protoMinor(),
            header.issuerVkeyHash(),
            base.rbLeios());
    return Optional.of(new VerifiedRollForward(header, block, verified.bareBlock()));
  }

  private static void emitRollBackward(
      ChainSyncMessage.RollBackward rollBackward, Consumer<ChainEvent> sink) {
    Point point = rollBackward.point();
    if (point.isOrigin()) {
      sink.accept(new ChainEvent.RollBackwardToOrigin());
    } else {
      sink.accept(new ChainEvent.RollBackward(new IndexPoint(point.slotNo(), point.hash())));
    }
  }
}
