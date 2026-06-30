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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.storage.ChainDb;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * The light relay's single-upstream follow loop (the M58 light-relay): it dials <b>one</b> upstream
 * (bean) and mirrors its chain into a {@link WindowedChainReader} — <b>no fork choice, no ledger,
 * no validation, no mempool</b>. The relay is just one inbound peer to bean (bean uploads each
 * block once to the relay; the relay fans it out to N public peers from its datacenter uplink).
 *
 * <p>It is modelled on {@code NodeFollower.follow} (the proven single-peer follow shape) but
 * stripped to the chain-mirror essentials: the pipelined ChainSync (up to {@link #PIPELINE_DEPTH}
 * MsgRequestNext in flight, so a catch-up window costs ~one RTT instead of one round-trip per
 * header) → batched BlockFetch → {@code window.addBlock} loop, with the <b>critical AwaitReply
 * accounting preserved</b> (a request that reaches the tip stays counted in-flight). Unlike
 * NodeFollower it never decodes the body, runs no {@code BlockValidator}/{@code HeaderMonitor}, and
 * writes to an in-memory window (no ledger sink).
 *
 * <p><b>#52-safe by construction:</b> one pinned upstream, no candidate-chain comparison.
 */
public final class RelayFollower {

  /** Max in-flight MsgRequestNext during catch-up (mirrors NodeFollower's T1.2 pipelining). */
  static final int PIPELINE_DEPTH = 100;

  /** Headers buffered before one BlockFetch range request. */
  static final int FETCH_BATCH_BLOCKS = 32;

  /** Retry budget for a short/empty BlockFetch reply before reconnecting. */
  static final int BLOCK_FETCH_ATTEMPTS = 3;

  /** Recent points offered on a resume MsgFindIntersect (tip + exponential-offset ancestors). */
  static final int CHECKPOINT_LADDER = 16;

  private static final int KEEP_ALIVE_COOKIE = 0x1234;
  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;
  private static final int HANDSHAKE_TIMEOUT_MILLIS = 10_000;

  private RelayFollower() {}

  /** A buffered, decoded header awaiting its body (the ns8 bytes we re-serve verbatim). */
  record BufferedHeader(byte[] ns8Header, BlockHeader header) {
    Point point() {
      return Point.at(header.slot(), header.headerHash());
    }
  }

  /**
   * Dial {@code host:port}, handshake (initiator-only — the relay never serves its chain back to
   * its upstream), keep the connection alive, and follow it into {@code window}, reconnecting after
   * a drop until {@code running} goes false. Blocks for the caller's lifetime (run it on its own
   * thread).
   */
  public static void follow(
      String host,
      int port,
      long networkMagic,
      WindowedChainReader window,
      BooleanSupplier running,
      long reconnectBackoffMillis) {
    follow(host, port, networkMagic, window, running, reconnectBackoffMillis, null);
  }

  /**
   * As {@link #follow(String, int, long, WindowedChainReader, BooleanSupplier, long)}, additionally
   * pushing buffered inbound peer txs up to the upstream over a TxSubmission2 provider (bean
   * validates/admits them). A {@code null} {@code txForward} follows chain only.
   */
  public static void follow(
      String host,
      int port,
      long networkMagic,
      WindowedChainReader window,
      BooleanSupplier running,
      long reconnectBackoffMillis,
      TxProvider txForward) {
    while (running.getAsBoolean()) {
      try (Mux mux = Mux.connectTcp(host, port, HANDSHAKE_TIMEOUT_MILLIS)) {
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
        if (!(handshake instanceof HandshakeResult.Accepted)) {
          throw new ProtocolException("upstream handshake refused: " + handshake);
        }
        KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
        keepAlive.probe(KEEP_ALIVE_COOKIE); // initial liveness
        Thread.ofVirtual()
            .name("relay-upstream-keepalive")
            .start(() -> periodicKeepAlive(keepAlive, running));
        if (txForward != null) {
          // Push inbound peer txs up to bean (initiator/provider; bean's responder consumes +
          // validates). Ends when this connection drops, like the keepalive prober above.
          Thread.ofVirtual()
              .name("relay-tx-forward")
              .start(
                  () -> {
                    try {
                      new TxSubmission2Client(mux.channel(MiniProtocolId.TX_SUBMISSION2), txForward)
                          .run();
                    } catch (RuntimeException ended) {
                      // connection dropped — the main loop reconnects; end this thread quietly
                    }
                  });
        }

        ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
        // The ingress (producer-follow) path fetches EVERY recent block's body: hotWindow=MAX_VALUE
        // makes the cold-tail header-only branch unreachable (tip - blockNo never reaches MAX), so
        // this stays byte-for-byte the original buffer → BlockFetch → addBlock behaviour.
        syncInto(chainSync, blockFetch, window, running, Integer.MAX_VALUE);
      } catch (RuntimeException disconnect) {
        if (!running.getAsBoolean()) {
          return; // graceful shutdown
        }
        System.err.printf(
            "relay upstream %s:%d ended; reconnecting in %d ms: %s%n",
            host, port, reconnectBackoffMillis, disconnect);
      }
      // ALWAYS back off before reconnecting — including after a CLEAN syncInto return (the upstream
      // said Done, or had no chain yet), not only after an exception. Reconnecting with no delay
      // against an empty/Done peer busy-loops (CPU + log spam + connection churn).
      if (!running.getAsBoolean()) {
        return;
      }
      sleep(reconnectBackoffMillis);
    }
  }

  /**
   * The core pipelined follow over an already-handshaked pair of initiator clients (package-private
   * so a test can drive it against a fake upstream). Fills/advances {@code window} until the
   * upstream says Done, the connection drops (the channel ops throw), or {@code running} goes
   * false. Returns the number of blocks/headers added this run.
   *
   * <p><b>Hot window (#32).</b> Blocks within {@code hotWindowBlocks} of the upstream tip ({@code
   * tip - blockNo < hotWindowBlocks}) are fetched in <b>FULL</b> — buffered → ranged BlockFetch →
   * {@link WindowedChainReader#addBlock} — so the relay <b>holds and re-serves their bodies</b>
   * with no per-consumer on-demand round-trip. OLDER blocks (the cold tail) are appended
   * <b>header-only</b> via {@link WindowedChainReader#addHeader}, their bodies pulled lazily on
   * demand (traffic-min). A swarm (non-ingress) relay passes a finite window so recent diffusion is
   * body-carrying while the deep history stays cheap header gossip; the ingress (producer-follow)
   * path passes {@link Integer#MAX_VALUE} to fetch every block's body.
   *
   * @param hotWindowBlocks blocks this-many-or-fewer behind the tip are fetched in full; older ones
   *     are header-only. {@link Integer#MAX_VALUE} ⇒ fetch every block's body (the original ingress
   *     behaviour, since {@code tip - blockNo} can never reach {@code Integer.MAX_VALUE}).
   */
  static int syncInto(
      ChainSyncClient chainSync,
      BlockFetchClient blockFetch,
      WindowedChainReader window,
      BooleanSupplier running,
      int hotWindowBlocks) {
    // Ingress default: the follower is the SOLE writer of this window, so a no-intersection
    // upstream
    // means a stale/orphaned window — clear it and re-anchor (see the sharedWindow=false branch).
    return syncInto(chainSync, blockFetch, window, running, hotWindowBlocks, false);
  }

  /**
   * As {@link #syncInto(ChainSyncClient, BlockFetchClient, WindowedChainReader, BooleanSupplier,
   * int)}, with explicit control of the no-intersection policy on a window that may have
   * <b>multiple writers</b>.
   *
   * @param sharedWindow {@code true} for a <b>swarm</b> follower (#58 W8 / #32) writing into a
   *     window the ingress (and other swarm peers) also fill. A swarm peer that is merely EMPTY or
   *     far behind — a freshly-deployed machine that has not backfilled yet — answers our resume
   *     {@code findIntersect} with {@code IntersectNotFound}; that must <b>never</b> wipe the chain
   *     another writer already backfilled. So when {@code sharedWindow} and the window is
   *     non-empty, {@code IntersectNotFound} skips this peer (returns 0, the manager backs off and
   *     retries) rather than clearing the window. An empty shared window still re-anchors at the
   *     peer's tip (the legitimate bootstrap of a non-ingress machine from a sibling that has the
   *     chain), so this only suppresses the <em>destructive</em> clear. {@code false} (the ingress
   *     sole-upstream follow) keeps the original clear-and-re-anchor behaviour.
   */
  static int syncInto(
      ChainSyncClient chainSync,
      BlockFetchClient blockFetch,
      WindowedChainReader window,
      BooleanSupplier running,
      int hotWindowBlocks,
      boolean sharedWindow) {
    // Resume by offering a LADDER of recent points (tip + exponential-offset ancestors), so a small
    // upstream rollback that happened while we were away intersects at a still-shared deeper point
    // —
    // a small rollback, not a full window clear. If NONE match (a deep reorg, or a non-archival
    // upstream — snapshot/pruned bean, ADR-0020 — that refuses our points/origin), the window is
    // ephemeral: clear it and re-anchor at the upstream's current tip, following forward (it
    // refills
    // to depth k — design edge case 7).
    List<Point> checkpoints = window.recentCheckpoints(CHECKPOINT_LADDER);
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
      if (sharedWindow && window.headerCount() > 0) {
        long siblingTipBlockNo = notFound.tip().point().isOrigin() ? -1L : notFound.tip().blockNo();
        if (siblingTipBlockNo <= window.tip().blockNo()) {
          return 0; // empty/behind sibling — skip, do not wipe our backfilled chain
        }
        // else: sibling is AHEAD — fall through to re-anchor at its tip (catch up)
      }
      window.rollbackTo(Point.ORIGIN); // drop a stale/orphaned window; re-anchor forward
      Point upstreamTip = notFound.tip().point();
      if (upstreamTip.isOrigin()) {
        return 0; // the upstream has no chain to follow yet
      }
      intersect = chainSync.findIntersect(List.of(upstreamTip));
    }
    if (!(intersect instanceof ChainSyncMessage.IntersectFound found)) {
      throw new ProtocolException("upstream offered no usable intersection: " + intersect);
    }

    long received = received(window);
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
        added += flushBatch(window, blockFetch, batch);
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
            added += flushBatch(window, blockFetch, batch);
            batch.clear();
            if (window.addHeader(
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
              added += flushBatch(window, blockFetch, batch);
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
            boolean rolled = window.rollbackTo(rollBackward.point());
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
            window.rollbackTo(rollBackward.point());
            cursorPositioned = true;
          }
          received = received(window);
        }
        case ChainSyncMessage.Done ignored -> {
          added += flushBatch(window, blockFetch, batch);
          batch.clear();
          return added; // upstream terminated ChainSync cleanly — reconnect
        }
        default -> throw new ProtocolException("unexpected ChainSync message: " + update);
      }
    }
    return added;
  }

  /**
   * Fetch the buffered headers' bodies in one ranged BlockFetch and add each block to the window.
   * Block bodies arrive tag-24 wrapped ({@code #6.24(bstr block)}); we unwrap them so the window
   * stores — and re-serves — the same verbatim block bytes the upstream served (a re-wrap on serve
   * is then byte-identical). Returns the number of blocks added.
   */
  static int flushBatch(
      WindowedChainReader window, BlockFetchClient blockFetch, List<BufferedHeader> batch) {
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
      if (window.addBlock(block)) {
        added++;
      }
    }
    return added;
  }

  /** Strip the BlockFetch {@code #6.24(bstr ...)} tag-24 wrapper, yielding the verbatim block. */
  static byte[] unwrap(byte[] cborInCbor) {
    return new CborReader(MemorySegment.ofArray(cborInCbor))
        .readCborInCbor()
        .toArray(ValueLayout.JAVA_BYTE);
  }

  private static long received(WindowedChainReader window) {
    return window.headerCount() == 0 ? -1L : window.tip().blockNo();
  }

  private static void periodicKeepAlive(KeepAliveClient keepAlive, BooleanSupplier running) {
    try {
      while (running.getAsBoolean()) {
        sleep(KEEP_ALIVE_INTERVAL_MILLIS);
        if (!running.getAsBoolean()) {
          return;
        }
        keepAlive.probe(KEEP_ALIVE_COOKIE);
      }
    } catch (RuntimeException ended) {
      // the connection dropped — the main follow loop handles the reconnect; end this prober
      // quietly
    }
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
