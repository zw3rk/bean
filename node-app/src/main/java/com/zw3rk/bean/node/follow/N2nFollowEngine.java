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
package com.zw3rk.bean.node.follow;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * The shared single-upstream N2N follow ENGINE: pipelined ChainSync &rarr; batched BlockFetch
 * &rarr; sink, over an already-handshaked pair of initiator clients. Extracted from {@code
 * RelayFollower} (#58 W2.3) so every relay follow path — and, later, the owner-gated node follow —
 * drives ONE copy of the correctness-critical loop instead of a hand-maintained fork.
 *
 * <p>What this engine owns (and is therefore single-sourced):
 *
 * <ul>
 *   <li>The pipelined ChainSync window-fill ({@code target = max(1, min(PIPELINE_DEPTH, tip -
 *       received))}) and the <b>load-bearing AwaitReply accounting</b> — a request that reaches the
 *       tip stays counted in flight and is NOT counted as a reply.
 *   <li>The #32 hot/cold body split — recent blocks (within {@code hotWindowBlocks} of the tip) are
 *       fetched in full via batched BlockFetch and held; older blocks are appended header-only.
 *   <li>The resume ladder (tip + exponential-offset ancestors) and the shared-window
 *       no-intersection policy (skip an empty/behind sibling; re-anchor to catch up to an ahead
 *       one).
 * </ul>
 *
 * <p>The only variable parts are the {@link FollowSink} (where blocks land) and the {@link
 * FollowPolicy} (hot-window depth + shared-window policy). The dial / handshake / keepalive /
 * reconnect SHELL belongs to the caller (e.g. {@code RelayFollower.follow}, {@code RelaySwarm},
 * {@code RelayUpstreamListener}); this engine is the pure pipeline given connected clients.
 */
public final class N2nFollowEngine {

  /** Max in-flight MsgRequestNext during catch-up (mirrors NodeFollower's pipelining). */
  public static final int PIPELINE_DEPTH = 100;

  /** Headers buffered before one BlockFetch range request. */
  public static final int FETCH_BATCH_BLOCKS = 32;

  /** Retry budget for a short/empty BlockFetch reply before reconnecting. */
  public static final int BLOCK_FETCH_ATTEMPTS = 3;

  /** Recent points offered on a resume MsgFindIntersect (tip + exponential-offset ancestors). */
  public static final int CHECKPOINT_LADDER = 16;

  private N2nFollowEngine() {}

  /** A buffered, decoded header awaiting its body (the ns8 bytes re-served verbatim). */
  record BufferedHeader(byte[] ns8Header, BlockHeader header) {
    Point point() {
      return Point.at(header.slot(), header.headerHash());
    }
  }

  /**
   * Follow {@code chainSync}/{@code blockFetch} into {@code sink} under {@code policy} until the
   * upstream says Done, the connection drops (the channel ops throw), or {@code running} goes
   * false. Returns the number of blocks/headers added this run.
   */
  public static int run(
      ChainSyncClient chainSync,
      BlockFetchClient blockFetch,
      FollowSink sink,
      FollowPolicy policy,
      BooleanSupplier running) {
    int hotWindowBlocks = policy.hotWindowBlocks();
    boolean sharedWindow = policy.sharedWindow();

    // Resume by offering a LADDER of recent points (tip + exponential-offset ancestors), so a small
    // upstream rollback that happened while we were away intersects at a still-shared deeper point
    // —
    // a small rollback, not a full window clear. If NONE match (a deep reorg, or a non-archival
    // upstream — snapshot/pruned bean, ADR-0020 — that refuses our points/origin), the window is
    // ephemeral: clear it and re-anchor at the upstream's current tip, following forward (it
    // refills
    // to depth k — design edge case 7).
    List<Point> checkpoints = sink.recentCheckpoints(CHECKPOINT_LADDER);
    if (checkpoints.isEmpty()) {
      checkpoints =
          List.of(Point.ORIGIN); // empty window — try genesis (a genesis-holding upstream)
    }
    ChainSyncMessage intersect = chainSync.findIntersect(checkpoints);
    if (intersect instanceof ChainSyncMessage.IntersectNotFound notFound) {
      // A SWARM follower writes into a window the ingress (and other peers) also fill, so a peer
      // that shares no resume point with us is judged by ITS tip vs OURS — never a blind wipe:
      //  • sibling EMPTY (tip at origin) or BEHIND/equal (tip <= our tip): nothing fresher to offer
      // —
      //    skip it (the manager backs off + retries). NEVER wipe a backfilled window for such a
      // peer
      //    (the empty-sibling wipe — relayTipSlot=-1 churn every swarm-reconnect cycle).
      //  • sibling AHEAD (tip > our tip): WE slipped behind its moved-on window — our resume points
      //    are too old for it — so fall through to re-anchor at its tip and CATCH UP (the clear is
      //    justified: our chain is the stale one). Without this, a follower that falls behind
      // stalls
      //    at a stale tip forever.
      // (sharedWindow=false is the ingress sole-upstream follow: always clear-and-re-anchor below.)
      if (sharedWindow && sink.headerCount() > 0) {
        long siblingTipBlockNo = notFound.tip().point().isOrigin() ? -1L : notFound.tip().blockNo();
        if (siblingTipBlockNo <= sink.tip().blockNo()) {
          return 0; // empty/behind sibling — skip, do not wipe our backfilled chain
        }
        // else: sibling is AHEAD — fall through to re-anchor at its tip (catch up)
      }
      sink.rollbackTo(Point.ORIGIN); // drop a stale/orphaned window; re-anchor forward
      Point upstreamTip = notFound.tip().point();
      if (upstreamTip.isOrigin()) {
        return 0; // the upstream has no chain to follow yet
      }
      intersect = chainSync.findIntersect(List.of(upstreamTip));
    }
    if (!(intersect instanceof ChainSyncMessage.IntersectFound found)) {
      throw new ProtocolException("upstream offered no usable intersection: " + intersect);
    }

    long received = received(sink);
    long tip = found.tip().blockNo();
    int inFlight = 0;
    boolean cursorPositioned = false;
    List<BufferedHeader> batch = new ArrayList<>();
    int added = 0;

    while (running.getAsBoolean()) {
      // Top up the pipeline: one request per available pre-tip block, capped at PIPELINE_DEPTH and
      // always >= 1 (to make progress and to await the next block at the tip).
      int target = (int) Math.max(1, Math.min(PIPELINE_DEPTH, tip - received));
      while (inFlight < target) {
        chainSync.sendRequestNext();
        inFlight++;
      }
      ChainSyncMessage update = chainSync.receiveNext();
      if (update instanceof ChainSyncMessage.AwaitReply) {
        // A request reached the tip; its final Roll* still follows. Flush the run and wait — do NOT
        // count this as a reply (the request stays in flight). This is the load-bearing accounting.
        added += flushBatch(sink, blockFetch, batch);
        batch.clear();
        continue;
      }
      inFlight--; // a final reply (Roll* / Done) for one in-flight request
      switch (update) {
        case ChainSyncMessage.RollForward rollForward -> {
          cursorPositioned = true;
          BlockHeader header = BlockHeader.decode(rollForward.header());
          if (!header.isConway()) {
            // The relay can only window an era whose header codec is implemented (Conway today).
            // Fail loudly at a hard fork rather than silently gapping the served chain.
            throw new ProtocolException(
                "relay cannot window a non-Conway header (era codecs pending): "
                    + header.era().map(e -> e.displayName()).orElse("unknown era"));
          }
          tip = Math.max(tip, rollForward.tip().blockNo());
          received = header.blockNo();
          if (tip - header.blockNo() >= hotWindowBlocks) {
            // COLD tail (#32): older than the hot window — append HEADER-ONLY and let a consumer
            // pull
            // the body on demand (WindowedChainReader.block → BodyFetcher), minimizing intra-swarm
            // traffic. Flush any buffered recent blocks FIRST so the window's linked chain stays
            // contiguous: buffered blocks have a LOWER blockNo than this one, so they must be added
            // before this header can link. (In a normal in-order catch-up the cold prefix precedes
            // the hot suffix, so `batch` is already empty and the flush is a no-op; it only bites
            // if
            // the upstream tip jumps forward mid-catch-up and reclassifies a just-buffered block.)
            added += flushBatch(sink, blockFetch, batch);
            batch.clear();
            if (sink.addHeader(
                header.blockNo(),
                header.slot(),
                header.headerHash(),
                header.prevHash(),
                rollForward.header())) {
              added++;
            }
          } else {
            // HOT window: a recent block — buffer it for a ranged BlockFetch so the relay holds
            // (and
            // re-serves) its FULL body without a per-consumer on-demand round-trip.
            batch.add(new BufferedHeader(rollForward.header(), header));
            if (batch.size() >= FETCH_BATCH_BLOCKS) {
              added += flushBatch(sink, blockFetch, batch);
              batch.clear();
            }
          }
        }
        case ChainSyncMessage.RollBackward rollBackward -> {
          batch.clear(); // abandon buffered (not-yet-added) blocks on the old fork
          if (cursorPositioned) {
            // A live reorg: roll the window back. A target outside the window is a reorg deeper
            // than
            // we can serve — reconnect and resync from a known point rather than desync.
            boolean rolled = sink.rollbackTo(rollBackward.point());
            if (!rolled && !rollBackward.point().isOrigin()) {
              throw new ProtocolException(
                  "upstream rolled back to a point outside our window ("
                      + rollBackward.point()
                      + ") — resyncing");
            }
          } else {
            // The first reply positions our cursor at the intersection. If the ladder intersected
            // at
            // a point DEEPER than our tip (a small upstream reorg while we were away), roll the
            // window back to it so the orphaned suffix is dropped and the new fork links; if it is
            // our tip (no reorg) or an empty-window re-anchor, rollbackTo is a harmless no-op (a
            // false return here is fine — it is positioning, not a reorg, so we do NOT throw).
            sink.rollbackTo(rollBackward.point());
            cursorPositioned = true;
          }
          received = received(sink);
        }
        case ChainSyncMessage.Done ignored -> {
          added += flushBatch(sink, blockFetch, batch);
          batch.clear();
          return added; // upstream terminated ChainSync cleanly — reconnect
        }
        default -> throw new ProtocolException("unexpected ChainSync message: " + update);
      }
    }
    return added;
  }

  /**
   * Fetch the buffered headers' bodies in one ranged BlockFetch and add each block to the sink.
   * Block bodies arrive tag-24 wrapped ({@code #6.24(bstr block)}); we unwrap them so the sink
   * stores — and re-serves — the same verbatim block bytes the upstream served (a re-wrap on serve
   * is then byte-identical). Returns the number of blocks added.
   */
  static int flushBatch(FollowSink sink, BlockFetchClient blockFetch, List<BufferedHeader> batch) {
    if (batch.isEmpty()) {
      return 0;
    }
    Point from = batch.get(0).point();
    Point to = batch.get(batch.size() - 1).point();
    List<byte[]> blocks = null;
    ProtocolException lastError = null;
    for (int attempt = 1; attempt <= BLOCK_FETCH_ATTEMPTS && blocks == null; attempt++) {
      List<byte[]> fetched = blockFetch.fetchRange(from, to);
      if (fetched.size() != batch.size()) {
        lastError =
            new ProtocolException(
                "block-fetch returned "
                    + fetched.size()
                    + " block(s) for a range of "
                    + batch.size()
                    + " header(s)");
        continue; // short/empty reply — re-fetch
      }
      blocks = fetched;
    }
    if (blocks == null) {
      throw lastError != null ? lastError : new ProtocolException("block-fetch failed");
    }
    int added = 0;
    for (int i = 0; i < batch.size(); i++) {
      BufferedHeader buffered = batch.get(i);
      BlockHeader header = buffered.header();
      ChainDb.Block block =
          new ChainDb.Block(
              header.blockNo(),
              header.slot(),
              header.headerHash(),
              header.prevHash(),
              buffered.ns8Header(),
              unwrap(blocks.get(i)));
      if (sink.addBlock(block)) {
        added++;
      }
    }
    return added;
  }

  /** Strip the BlockFetch {@code #6.24(bstr ...)} tag-24 wrapper, yielding the verbatim block. */
  public static byte[] unwrap(byte[] cborInCbor) {
    return new CborReader(MemorySegment.ofArray(cborInCbor))
        .readCborInCbor()
        .toArray(ValueLayout.JAVA_BYTE);
  }

  private static long received(FollowSink sink) {
    return sink.headerCount() == 0 ? -1L : sink.tip().blockNo();
  }
}
