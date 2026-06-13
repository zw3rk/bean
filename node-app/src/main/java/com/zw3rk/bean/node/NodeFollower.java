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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.node.relay.MempoolTxProvider;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.VolatileDb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * The M1 "talk &amp; follow" composition: over one connection, negotiate the handshake, round-trip
 * a keep-alive, learn the tip and fetch that block (storing it), then follow the chain forward for
 * a few headers. This is the integration point for all four M1 mini-protocols (handshake,
 * keep-alive, chain-sync, block-fetch) plus storage — no ledger validation yet.
 */
public final class NodeFollower {

  /** What one follow run accomplished. */
  public record Summary(
      int negotiatedVersion,
      Tip tip,
      long persistedBlockNo, // -1 if nothing was persisted
      int headersFollowed,
      long lastFollowedBlockNo,
      int keepAliveCookie) {}

  private static final int KEEP_ALIVE_COOKIE = 0x1234;

  private NodeFollower() {}

  /**
   * Connect to {@code host:port} on the given network magic and run one follow pass, persisting the
   * tip block and following {@code headersToFollow} headers.
   */
  public static Summary followOnce(
      String host, int port, long networkMagic, VolatileDb db, int headersToFollow) {
    try (Mux mux = Mux.connectTcp(host, port, 10_000)) {
      HandshakeResult handshake =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
      if (!(handshake instanceof HandshakeResult.Accepted accepted)) {
        throw new ProtocolException("handshake refused: " + handshake);
      }

      int cookie =
          new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE)).probe(KEEP_ALIVE_COOKIE);

      ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      ChainSyncMessage atOrigin = chainSync.findIntersect(List.of(Point.ORIGIN));
      if (!(atOrigin instanceof ChainSyncMessage.IntersectFound found)) {
        throw new ProtocolException("origin not found: " + atOrigin);
      }
      Tip tip = found.tip();

      // Fetch and persist the tip block by its point.
      BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
      List<byte[]> blocks = blockFetch.fetchRange(tip.point(), tip.point());
      long persisted = -1;
      if (!blocks.isEmpty()) {
        db.put(tip.blockNo(), blocks.get(0));
        persisted = tip.blockNo();
      }

      // Follow forward: position at the tip, consume the cursor RollBackward,
      // then stream the next headers.
      chainSync.findIntersect(List.of(tip.point()));
      chainSync.requestNext(); // RollBackward to the intersection point
      int followed = 0;
      long lastBlockNo = tip.blockNo();
      for (int i = 0; i < headersToFollow; i++) {
        ChainSyncMessage update = chainSync.requestNext();
        if (update instanceof ChainSyncMessage.RollForward rollForward) {
          BlockHeader header = BlockHeader.decode(rollForward.header());
          if (header.isConway()) {
            lastBlockNo = header.blockNo();
            followed++;
          }
        }
        // RollBackward (a rare tip change) is simply skipped for M1.
      }

      return new Summary(accepted.version(), tip, persisted, followed, lastBlockNo, cookie);
    }
  }

  /**
   * Follow the chain forward indefinitely into {@code chainDb}: resume from our stored tip, persist
   * every block the peer rolls forward (fetched by its point), and roll the store back on a real
   * RollBackward. On a disconnect or protocol error it reconnects after {@code
   * reconnectBackoffMillis} — unless {@code running} has gone false, in which case it returns. The
   * caller flips {@code running} from a shutdown hook for a graceful stop (H-6 — the durable
   * replacement for the one-shot {@link #followOnce}).
   */
  public static void follow(
      String host,
      int port,
      long networkMagic,
      ChainDb chainDb,
      BooleanSupplier running,
      long reconnectBackoffMillis,
      Mempool mempool,
      Point fallbackStart,
      BlockSink ledger) {
    follow(
        host,
        port,
        networkMagic,
        chainDb,
        running,
        reconnectBackoffMillis,
        mempool,
        fallbackStart,
        ledger,
        null,
        null);
  }

  /**
   * As above, with an optional {@link BlockValidator} that phase-1-validates each adopted block
   * against the live UTxO before it is applied (CONS-2), and an optional {@link HeaderMonitor} that
   * Praos-validates each followed header in monitor mode (CONS-1). The block validator logs
   * divergences in monitor mode, or throws in enforce mode (the block is not persisted and the
   * follower re-fetches); the header monitor only ever logs.
   */
  public static void follow(
      String host,
      int port,
      long networkMagic,
      ChainDb chainDb,
      BooleanSupplier running,
      long reconnectBackoffMillis,
      Mempool mempool,
      Point fallbackStart,
      BlockSink ledger,
      BlockValidator blockValidator,
      HeaderMonitor headerMonitor) {
    while (running.getAsBoolean()) {
      try (Mux mux = Mux.connectTcp(host, port, 10_000)) {
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
        if (!(handshake instanceof HandshakeResult.Accepted)) {
          throw new ProtocolException("handshake refused: " + handshake);
        }
        new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE)).probe(KEEP_ALIVE_COOKIE);
        // Diffuse our mempool to this peer: run TxSubmission2 as the provider (initiator) on its
        // own
        // virtual thread. The peer (consumer) pulls our submitted transactions and propagates them,
        // so a tx submitted over N2C reaches the network. It ends when this connection drops.
        if (mempool != null) {
          Thread.ofVirtual()
              .name("tx-diffuse")
              .start(
                  new TxSubmission2Client(
                          mux.channel(MiniProtocolId.TX_SUBMISSION2),
                          new MempoolTxProvider(mempool))
                      ::run);
        }
        ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));

        // Resume so the follow NEVER starts ahead of the UTxO overlay (the ledger sink): the
        // earlier (by slot) of the chain store's tip and the overlay's resume point. The overlay is
        // what `query utxo` serves; were the follow to start past it, the blocks in between would
        // never be applied to it — a silent gap in the UTxO view (postmortem
        // 2026-06-12-node-restart-overlay-gap). When the overlay is behind, re-following from its
        // point re-applies the in-between blocks (idempotent on the overlay; chainDb.addBlock
        // rejects blocks it already stores). If the peer no longer has our start point (a deep
        // reorg below our settled blocks), the findIntersect below resyncs from origin.
        Point chainDbTip = chainDb.tip().map(b -> Point.at(b.slotNo(), b.hash())).orElse(null);
        Point start = resumeStart(chainDbTip, fallbackStart);
        if (chainDbTip != null
            && fallbackStart != null
            && !fallbackStart.isOrigin()
            && fallbackStart.slotNo() < chainDbTip.slotNo()) {
          // Loud, non-silent recovery: a divergent restart (e.g. the snapshot was re-fetched but
          // the chain store not wiped) is caught up automatically rather than serving a partial
          // UTxO view. Visible so the operator understands the (one-off) re-follow from the
          // overlay.
          System.err.printf(
              "⚠ resume: UTxO overlay (slot %d) is behind the chain store (slot %d); re-following"
                  + " from the overlay point to rebuild the UTxO view — no gap"
                  + " (see lode/postmortem/2026-06-12-node-restart-overlay-gap.md).%n",
              fallbackStart.slotNo(), chainDbTip.slotNo());
        }
        if (!(chainSync.findIntersect(List.of(start)) instanceof ChainSyncMessage.IntersectFound)
            && !start.isOrigin()) {
          chainSync.findIntersect(List.of(Point.ORIGIN));
        }
        // The first requestNext is the cursor RollBackward to that intersection (not a reorg).
        boolean cursorPositioned = false;
        while (running.getAsBoolean()) {
          ChainSyncMessage update = chainSync.requestNext(); // waits through AwaitReply at the tip
          if (update instanceof ChainSyncMessage.RollForward rollForward) {
            persistRolledForwardBlock(
                chainDb, blockFetch, rollForward, ledger, mempool, blockValidator, headerMonitor);
          } else if (update instanceof ChainSyncMessage.RollBackward rollBackward) {
            if (cursorPositioned) {
              // N2N-10: roll the ledger back ONLY if the ChainDb rollback succeeded. Otherwise
              // (a point the ChainDb refuses — unknown, or below the settled chain) the two stores
              // would desync: ChainDb stays put while the UTxO rewinds. A refused rollback is a
              // reorg deeper than we can serve, so reconnect and resync from a known point rather
              // than leave the stores inconsistent.
              boolean rolled = rollBackTo(chainDb, rollBackward.point());
              if (!rolled && !rollBackward.point().isOrigin()) {
                throw new ProtocolException(
                    "peer rolled back to a point the chain DB cannot reach ("
                        + rollBackward.point()
                        + ") — resyncing");
              }
              if (rolled && ledger != null && !rollBackward.point().isOrigin()) {
                ledger.rollbackTo(
                    new LedgerPoint(rollBackward.point().slotNo(), rollBackward.point().hash()));
              }
            } else {
              cursorPositioned = true; // initial cursor positioning at our own tip
            }
          } else if (update instanceof ChainSyncMessage.Done) {
            break; // server terminated ChainSync cleanly — leave the loop and reconnect
          }
        }
      } catch (RuntimeException disconnect) {
        if (!running.getAsBoolean()) {
          return; // graceful shutdown
        }
        System.err.println(
            "node follower error (reconnecting in "
                + reconnectBackoffMillis
                + "ms): "
                + disconnect);
        disconnect.printStackTrace(System.err);
        sleep(reconnectBackoffMillis); // transient failure: reconnect after a backoff
      }
    }
  }

  /**
   * Fetch the rolled-forward block by its point and append it to the chain DB (skips non-Conway).
   * After persisting, prune the {@code mempool} of the transactions that just landed in this block
   * — otherwise admitted transactions would sit there forever, tombstoning their inputs so a wallet
   * that re-selects an already-spent UTxO is told "input not found" on every retry.
   */
  private static void persistRolledForwardBlock(
      ChainDb chainDb,
      BlockFetchClient blockFetch,
      ChainSyncMessage.RollForward rollForward,
      BlockSink ledger,
      Mempool mempool,
      BlockValidator blockValidator,
      HeaderMonitor headerMonitor) {
    BlockHeader header = BlockHeader.decode(rollForward.header());
    if (!header.isConway()) {
      return; // only the Conway tip is followed (we never persist legacy eras)
    }
    // CONS-1: Praos-validate the header in monitor mode (logs divergences; never rejects). Done on
    // the raw header before fetching the block, since header validation needs only the header.
    if (headerMonitor != null) {
      headerMonitor.check(rollForward.header());
    }
    Point point = Point.at(header.slot(), header.headerHash());
    byte[] raw = fetchValidatedBlock(blockFetch, point, header.headerHash(), BLOCK_FETCH_ATTEMPTS);
    if (raw == null) {
      return; // the server reports no such block
    }
    // CONS-2: phase-1-validate the block against the live UTxO (state at the parent) BEFORE
    // applying
    // it. In monitor mode a divergence is logged and adoption proceeds; in enforce mode it throws,
    // so the block is not persisted and the follower re-fetches.
    if (blockValidator != null) {
      BlockView toValidate = BlockView.decode(raw);
      if (toValidate.isConway()) {
        blockValidator.check(header.slot(), ConwayBlockBody.decode(toValidate.bodySegments()));
      }
    }
    ChainDb.Block block =
        new ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            rollForward.header(),
            raw);
    persistFollowedBlock(
        chainDb, ledger, new LedgerPoint(header.slot(), header.headerHash()), block, raw);
    if (mempool != null) {
      // Advance the mempool's notion of "now" so validity-interval admission (TX-4) rejects
      // expired transactions, then drop the transactions this block confirmed.
      mempool.setCurrentSlot(header.slot());
      BlockView view = BlockView.decode(raw);
      if (view.isConway()) {
        pruneMempool(mempool, ConwayBlockBody.decode(view.bodySegments()));
      }
      // Re-validate the remaining mempool against the now-advanced live UTxO (POOL-1/POOL-4): drop
      // any tx whose inputs this block spent (so we stop re-diffusing it), and rebuild the working
      // overlay so it stays bounded by the current mempool rather than growing per admitted tx.
      mempool.revalidate();
    }
    // A visible trace of the chain we follow (one line per adopted Conway block).
    System.out.printf(
        "⛓  followed block %d at slot %d (%d bytes)%n",
        header.blockNo(), header.slot(), raw.length);
  }

  /**
   * Drop from the mempool the transactions confirmed by an adopted block (matched by tx id).
   * Without this, admitted transactions sit in the mempool forever, tombstoning their inputs — so a
   * wallet that re-selects an already-spent UTxO is told "input not found" on every retry.
   */
  static void pruneMempool(Mempool mempool, ConwayBlockBody body) {
    List<byte[]> ids = new ArrayList<>(body.transactions().size());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      ids.add(bt.tx().txId());
    }
    mempool.remove(ids);
  }

  /** Block-fetch retry budget for one block when the bearer returns corrupt/truncated bytes. */
  private static final int BLOCK_FETCH_ATTEMPTS = 3;

  /**
   * Fetch the block at {@code point} and validate it before we act on it: it must decode, be a
   * Conway block, carry the requested header hash, and have a fully-decodable body. A flaky bearer
   * can hand back truncated/garbled bytes, so we retry up to {@code attempts} times (a re-fetch may
   * return clean bytes) and throw if every attempt is corrupt — the caller then reconnects and
   * re-fetches, so a bad block never enters the ChainDb or the UTxO overlay. Returns {@code null}
   * if the server reports it has no such block.
   */
  private static byte[] fetchValidatedBlock(
      BlockFetchClient blockFetch, Point point, byte[] expectedHeaderHash, int attempts) {
    RuntimeException lastError = null;
    byte[] lastRaw = null;
    for (int attempt = 1; attempt <= attempts; attempt++) {
      List<byte[]> blocks = blockFetch.fetchRange(point, point);
      if (blocks.isEmpty()) {
        return null;
      }
      byte[] raw = blocks.get(0);
      try {
        validateFetchedBlock(raw, expectedHeaderHash, point);
        return raw;
      } catch (RuntimeException corrupt) {
        lastError = corrupt; // could not decode — re-fetch and try again
        lastRaw = raw;
      }
    }
    // Preserve the decode stack (and dump the block bytes) so a deterministic decoder gap — vs a
    // transient truncation that a re-fetch would fix — is diagnosable instead of an opaque retry.
    if (lastError != null) {
      System.err.println("block decode failed for " + point + " after " + attempts + " attempts:");
      lastError.printStackTrace(System.err);
      dumpBadBlock(point, lastRaw);
    }
    throw new ProtocolException(
        "block-fetch returned a corrupt block at "
            + point
            + " on all "
            + attempts
            + " attempts: "
            + (lastError != null ? lastError.getMessage() : "unknown"));
  }

  /**
   * Validate a fetched block before it may enter the ChainDb / UTxO. It must decode, be a Conway
   * block, carry the requested header hash, <b>and</b> its body must hash to the {@code
   * block_body_hash} the header commits to. The body-hash check is essential (CONS-3): the
   * header-hash check alone proves only that the header is the announced one — a malicious peer can
   * keep that header and serve a <em>different</em> body, which would otherwise be applied to our
   * UTxO. Throws {@link ProtocolException} on any failure. Package-private for unit testing.
   */
  static void validateFetchedBlock(byte[] raw, byte[] expectedHeaderHash, Point point) {
    BlockView view = BlockView.decode(raw);
    if (!view.isConway()) {
      throw new ProtocolException("block-fetch returned a non-Conway block at " + point);
    }
    if (!Arrays.equals(view.headerHash(), expectedHeaderHash)) {
      throw new ProtocolException("block-fetch returned the wrong block at " + point);
    }
    // The body must match the header's committed block_body_hash, so a peer cannot substitute a
    // different body under the announced header.
    if (!Arrays.equals(view.computedBodyHash(), view.header().bodyHash())) {
      throw new ProtocolException("block-fetch body hash mismatch at " + point);
    }
    ConwayBlockBody.decode(view.bodySegments()); // reject a truncated/garbled body
  }

  /** Dump a block we could not decode to {@code db/bad-block-<slot>.hex} for offline diagnosis. */
  private static void dumpBadBlock(Point point, byte[] raw) {
    if (raw == null) {
      return;
    }
    try {
      java.nio.file.Path out = java.nio.file.Path.of("db", "bad-block-" + point.slotNo() + ".hex");
      java.nio.file.Files.writeString(out, java.util.HexFormat.of().formatHex(raw));
      System.err.println("  wrote " + raw.length + " bytes to " + out + " for diagnosis");
    } catch (Exception ignored) {
      // diagnostics only — never let a dump failure mask the original error
    }
  }

  /**
   * Apply a followed block to the ledger, then persist it — in that order, so the ChainDb tip never
   * advances past a block whose UTxO application failed (which would permanently drop the block's
   * outputs from {@code query utxo}). {@code applyBlock} decodes the body before mutating, so a bad
   * block throws here with no partial state, the block is not persisted, and the follower
   * re-fetches and re-applies it on reconnect. Re-application is idempotent per point in the ledger
   * sink, so a retry of an already-applied block is a no-op. Visible for testing the consistency
   * invariant.
   */
  static void persistFollowedBlock(
      ChainDb chainDb, BlockSink ledger, LedgerPoint point, ChainDb.Block block, byte[] raw) {
    // Add to the chain store FIRST: addBlock returns false (changing nothing) when the block does
    // not link to our current tip, so a non-linking block — which a buggy or hostile peer can send
    // as a RollForward — never reaches the ledger (N2N-10b). The chain store and the UTxO must
    // advance together or not at all.
    if (!chainDb.addBlock(block)) {
      return; // does not extend our chain — do not touch the ledger
    }
    if (ledger != null) {
      try {
        ledger.applyBlock(point, raw);
      } catch (RuntimeException applyFailed) {
        // The block linked and was stored, but applying its UTxO effects failed (e.g. a
        // transiently-truncated block-fetch). Roll the chain store back to the parent so the
        // stored tip never leads the ledger; the block is then re-fetched and re-applied on
        // reconnect (applyBlock is idempotent per point). This preserves the original
        // apply-failure invariant under the new store-first ordering.
        chainDb.rollbackTo(block.prevHash());
        throw applyFailed;
      }
    }
  }

  /**
   * Pick the chain-follow resume point so the follow NEVER starts ahead of the UTxO overlay. The
   * overlay (the {@link BlockSink} the node serves {@code query utxo} from) is the authority for
   * the resume point: were the follow to start past it, the blocks between the overlay's point and
   * the chain store's tip would never be applied to the overlay — a silent gap in the UTxO view
   * (postmortem {@code lode/postmortem/2026-06-12-node-restart-overlay-gap.md}). Returns the
   * EARLIER (by slot) of the chain store's tip and the overlay's resume point, so a behind overlay
   * is caught up by re-following from its point: block application is idempotent on the overlay
   * (blocks at or below its point are skipped) and {@link ChainDb#addBlock} rejects blocks the
   * store already holds.
   *
   * <p>Pure (no I/O) and so directly unit-testable — see {@code
   * Regression_node_resume_overlay_gap}.
   *
   * @param chainDbTip the chain store's tip, or {@code null} when the store is empty
   * @param overlayPoint the overlay's resume point (snapshot base or saved checkpoint), or {@code
   *     null}/{@link Point#ORIGIN} when there is no overlay
   * @return the resume point: never later than {@code chainDbTip}, never later than {@code
   *     overlayPoint}
   */
  public static Point resumeStart(Point chainDbTip, Point overlayPoint) {
    if (chainDbTip == null) {
      // Cold store: catch up from the overlay's point (the snapshot base), or origin if no overlay.
      return overlayPoint != null ? overlayPoint : Point.ORIGIN;
    }
    if (overlayPoint == null || overlayPoint.isOrigin()) {
      return chainDbTip; // no overlay to stay behind — resume from the stored tip.
    }
    // Start no later than the overlay: the earlier slot wins, so a behind overlay catches up.
    return overlayPoint.slotNo() < chainDbTip.slotNo() ? overlayPoint : chainDbTip;
  }

  /**
   * Roll the chain DB back to a RollBackward point — the rollback→storage wiring the one-shot
   * follower lacked (H-6). A rollback to origin (a reorg below the whole stored chain) is beyond a
   * normal follow and is declined.
   */
  static boolean rollBackTo(ChainDb chainDb, Point point) {
    if (point.isOrigin()) {
      return false;
    }
    return chainDb.rollbackTo(point.hash());
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
