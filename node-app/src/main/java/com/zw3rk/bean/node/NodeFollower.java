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
import com.zw3rk.bean.node.bench.StageTimer;
import com.zw3rk.bean.node.relay.MempoolTxProvider;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.VolatileDb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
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

  /**
   * How often to probe keep-alive while following. The relay resets a connection whose KeepAlive
   * liveness timer expires (observed ~97 s on Preview, and bean's own server times out at ~60 s) —
   * even while we actively fetch on ChainSync/BlockFetch, because KeepAlive is a separate
   * mini-protocol with its own timer. 20 s gives several probes before either timeout.
   */
  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;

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
      // Per-connection progress, logged on disconnect: how long this connection lived and how many
      // blocks it followed. Post-fix, each reconnect should make FORWARD progress (a positive count
      // that does not reset to the same range) rather than re-following the same blocks every time.
      long connStartNanos = System.nanoTime();
      long blocksThisConnection = 0;
      try (Mux mux = Mux.connectTcp(host, port, 10_000)) {
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
        if (!(handshake instanceof HandshakeResult.Accepted)) {
          throw new ProtocolException("handshake refused: " + handshake);
        }
        KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
        keepAlive.probe(KEEP_ALIVE_COOKIE); // initial liveness handshake
        // Keep this connection alive across a long catch-up: probe periodically on its own virtual
        // thread (the relay resets us when its KeepAlive timer expires even though we are actively
        // fetching — KeepAlive is a separate mini-protocol). Ends when the connection drops (the
        // channel close makes probe() throw), same lifecycle as the tx-diffuse thread below.
        Thread.ofVirtual().name("keepalive").start(() -> periodicKeepAlive(keepAlive, running));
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
        // Resume from the overlay's LIVE applied point (advances per block), falling back to the
        // static startup snapshot point only when nothing has been applied yet (a cold start). So a
        // reconnect mid-catch-up resumes FORWARD from where the overlay actually is, rather than
        // rewinding to the snapshot — the latter made bean loop forever when a relay dropped the
        // connection every ~261 blocks before any block settled (memory
        // catchup-relay-drop-overlay-loop). The no-gap invariant still holds: resumeStart never
        // starts ahead of the (now live) overlay point.
        Optional<LedgerPoint> overlayApplied =
            ledger != null ? ledger.appliedPoint() : Optional.empty();
        Point start = resumeStart(chainDbTip, overlayApplied, fallbackStart);
        Point overlayPoint =
            overlayApplied.map(lp -> Point.at(lp.slot(), lp.hash())).orElse(fallbackStart);
        if (chainDbTip != null
            && overlayPoint != null
            && !overlayPoint.isOrigin()
            && overlayPoint.slotNo() < chainDbTip.slotNo()) {
          // The overlay is genuinely behind the chain store — e.g. a divergent restart (snapshot
          // re-fetched but the chain store not wiped). Re-follow from it to rebuild the UTxO view.
          // With the live point this no longer fires on every catch-up reconnect — only on a real
          // gap.
          System.err.printf(
              "⚠ resume: UTxO overlay (slot %d) is behind the chain store (slot %d); re-following"
                  + " from the overlay point to rebuild the UTxO view — no gap"
                  + " (see lode/postmortem/2026-06-12-node-restart-overlay-gap.md).%n",
              overlayPoint.slotNo(), chainDbTip.slotNo());
        }
        // Resume diagnostic: where this connection picks up, and why. "live@" means the overlay's
        // live applied point drove it (forward resume); "cold@" means the startup snapshot point
        // (a cold start). Lets an operator see that a reconnect resumes forward, not rewinds.
        System.err.printf(
            "▶ follow: resuming from %s (overlay %s%d, chain store %s)%n",
            start.isOrigin() ? "origin" : "slot " + start.slotNo(),
            overlayApplied.isPresent() ? "live@" : "cold@",
            overlayPoint == null ? -1 : overlayPoint.slotNo(),
            chainDbTip == null ? "empty" : "slot " + chainDbTip.slotNo());
        if (!(chainSync.findIntersect(List.of(start)) instanceof ChainSyncMessage.IntersectFound)
            && !start.isOrigin()) {
          chainSync.findIntersect(List.of(Point.ORIGIN));
        }
        // The first requestNext is the cursor RollBackward to that intersection (not a reorg).
        boolean cursorPositioned = false;
        while (running.getAsBoolean()) {
          ChainSyncMessage update = chainSync.requestNext(); // waits through AwaitReply at the tip
          if (update instanceof ChainSyncMessage.RollForward rollForward) {
            // Production follow is not measured, so adoption runs with the no-op timer (zero
            // overhead). The replay benchmark calls adoptDecodedBlock directly with a recording
            // timer instead (see lode/plan/sync-measurement-harness.md).
            persistRolledForwardBlock(
                chainDb,
                blockFetch,
                rollForward,
                ledger,
                mempool,
                blockValidator,
                headerMonitor,
                StageTimer.NOOP);
            blocksThisConnection++;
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
        // Per-connection summary + the drop cause. The block count + uptime show whether the
        // connection made forward progress before dropping (it should, post resume-from-live-point
        // fix) and how long the peer kept us — a short-lived connection that carried many blocks
        // points at a relay rate-limit / connection cap; the mux ingress log above carries the
        // concrete socket cause (reset / broken pipe / EOF).
        System.err.printf(
            "node follower connection ended after %d ms / %d block(s) this connection;"
                + " reconnecting in %d ms: %s%n",
            (System.nanoTime() - connStartNanos) / 1_000_000L,
            blocksThisConnection,
            reconnectBackoffMillis,
            disconnect);
        disconnect.printStackTrace(System.err); // full trace for an unexpected (non-drop) failure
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
      HeaderMonitor headerMonitor,
      StageTimer timer) {
    BlockHeader header = BlockHeader.decode(rollForward.header());
    if (!header.isConway()) {
      return; // only the Conway tip is followed (we never persist legacy eras)
    }
    // CONS-1: Praos-validate the header in monitor mode (logs divergences; never rejects). Done on
    // the raw header before fetching the block, since header validation needs only the header.
    // Pass the UNWRAPPED Conway header ([header_body, kes_signature], = header.rawHeader()), NOT
    // the
    // ns8-wrapped chain-sync bytes ([eraIndex, eraHeader]) of rollForward.header(): HeaderMonitor /
    // HeaderValidator decode a bare Conway header, so handing them the ns8 wrapper failed to decode
    // every header and silently validated nothing (CONS-1 was dead on the follow path).
    if (headerMonitor != null) {
      headerMonitor.check(header.rawHeader());
    }
    Point point = Point.at(header.slot(), header.headerHash());
    // Fetch + integrity-check (CONS-3), decoding the block (view + body) exactly ONCE here. The
    // adopt path below reuses that single decode for CONS-2, persistence, and mempool pruning,
    // rather than re-decoding the same block three times as the pre-refactor path did.
    DecodedBlock decoded =
        fetchValidatedBlock(blockFetch, point, header.headerHash(), BLOCK_FETCH_ATTEMPTS);
    if (decoded == null) {
      return; // the server reports no such block
    }
    // The stored header is the ns8-wrapped chain-sync header (served verbatim to downstream N2N /
    // N2C clients), not the unwrapped Conway header inside the block body.
    adoptDecodedBlock(
        chainDb, ledger, mempool, blockValidator, rollForward.header(), decoded, timer);
    // A visible trace of the chain we follow (one line per adopted Conway block).
    System.out.printf(
        "⛓  followed block %d at slot %d (%d bytes)%n",
        header.blockNo(), header.slot(), decoded.view().raw().length);
  }

  /**
   * A fetched block decoded once: the era/header/segment view plus its parsed transactions. Public
   * so the replay benchmark ({@code com.zw3rk.bean.node.bench}) can hand a corpus-decoded
   * block to {@link #adoptDecodedBlock}.
   */
  public record DecodedBlock(BlockView view, ConwayBlockBody body) {}

  /**
   * Adopt an already-decoded block: phase-1-validate it (CONS-2, when a validator is present), add
   * it to the chain store and apply it to the ledger (store-first, ledger-gated — see {@link
   * #persistFollowedBlock}), then prune and revalidate the mempool. The block is decoded by the
   * caller and passed in, so this path never re-decodes it. Each stage's wall-clock is attributed
   * to {@code timer} ({@link StageTimer#NOOP} in production, a recorder in the replay benchmark).
   *
   * <p>{@code storedHeaderBytes} is what the chain store keeps as the block's header — the
   * ns8-wrapped chain-sync header on the live path (served downstream verbatim). Public so the
   * replay benchmark can drive adoption from a corpus with no network (the rule-0 measurement
   * harness, lode/plan/sync-measurement-harness.md).
   */
  public static void adoptDecodedBlock(
      ChainDb chainDb,
      BlockSink ledger,
      Mempool mempool,
      BlockValidator blockValidator,
      byte[] storedHeaderBytes,
      DecodedBlock decoded,
      StageTimer timer) {
    BlockView view = decoded.view();
    ConwayBlockBody body = decoded.body();
    BlockHeader header = view.header();
    long slot = header.slot();
    // CONS-2: phase-1-validate against the live UTxO (state at the parent) BEFORE applying. In
    // monitor mode a divergence is logged and adoption proceeds; in enforce mode check() throws,
    // so the block is not persisted and the follower re-fetches.
    if (blockValidator != null) {
      // Block lambda (void) so this binds the Runnable overload, not Supplier — check() returns a
      // boolean we intentionally discard here (enforce mode signals via a thrown exception).
      timer.time(
          StageTimer.Stage.WITNESS_VERIFY,
          () -> {
            blockValidator.check(slot, body);
          });
    }
    ChainDb.Block block =
        new ChainDb.Block(
            header.blockNo(),
            slot,
            header.headerHash(),
            header.prevHash(),
            storedHeaderBytes,
            view.raw());
    persistFollowedBlock(
        chainDb, ledger, new LedgerPoint(slot, header.headerHash()), block, view.raw(), timer);
    if (mempool != null) {
      timer.time(
          StageTimer.Stage.MEMPOOL,
          () -> {
            // Advance the mempool's notion of "now" so validity-interval admission (TX-4) rejects
            // expired transactions, then drop the transactions this block confirmed.
            mempool.setCurrentSlot(slot);
            pruneMempool(mempool, body);
            // Re-validate the remaining mempool against the now-advanced live UTxO (POOL-1/POOL-4):
            // drop any tx whose inputs this block spent (so we stop re-diffusing it), and rebuild
            // the working overlay so it stays bounded by the current mempool.
            mempool.revalidate();
          });
    }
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
  private static DecodedBlock fetchValidatedBlock(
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
        return validateFetchedBlock(raw, expectedHeaderHash, point);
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
  static DecodedBlock validateFetchedBlock(byte[] raw, byte[] expectedHeaderHash, Point point) {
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
    // Decode the body here (also rejects a truncated/garbled body) and hand it back so the adopt
    // path reuses this single decode rather than re-parsing the transactions.
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    return new DecodedBlock(view, body);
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
    persistFollowedBlock(chainDb, ledger, point, block, raw, StageTimer.NOOP);
  }

  /**
   * As {@link #persistFollowedBlock(ChainDb, BlockSink, LedgerPoint, ChainDb.Block, byte[])}, but
   * attributing the chain-store add to {@link StageTimer.Stage#PERSIST} and the ledger apply to
   * {@link StageTimer.Stage#APPLY} (the replay benchmark passes a recorder; production passes
   * {@link StageTimer#NOOP}).
   */
  static void persistFollowedBlock(
      ChainDb chainDb,
      BlockSink ledger,
      LedgerPoint point,
      ChainDb.Block block,
      byte[] raw,
      StageTimer timer) {
    // Add to the chain store FIRST: addBlock returns false (changing nothing) when the block does
    // not link to our current tip, so a non-linking block — which a buggy or hostile peer can send
    // as a RollForward — never reaches the ledger (N2N-10b). The chain store and the UTxO must
    // advance together or not at all. The explicit <Boolean> witness binds the Supplier overload
    // (so we get addBlock's result), not the void Runnable one.
    boolean linked = timer.<Boolean>time(StageTimer.Stage.PERSIST, () -> chainDb.addBlock(block));
    if (!linked) {
      return; // does not extend our chain — do not touch the ledger
    }
    if (ledger != null) {
      try {
        timer.time(
            StageTimer.Stage.APPLY,
            () -> {
              ledger.applyBlock(point, raw);
            });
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
  /**
   * The resume point using the overlay's <b>live</b> applied point ({@link BlockSink#appliedPoint},
   * advancing per block), falling back to {@code coldStart} (the startup snapshot point) only when
   * no sink has applied anything yet. Delegates to {@link #resumeStart(Point, Point)}, so the
   * no-gap invariant is preserved — but using the live point means a mid-catch-up reconnect resumes
   * <em>forward</em> from where the overlay is, instead of rewinding to the snapshot (which looped
   * forever against a relay that dropped the connection every ~261 blocks). Pure / unit-testable.
   */
  public static Point resumeStart(
      Point chainDbTip, Optional<LedgerPoint> overlayApplied, Point coldStart) {
    Point overlay = overlayApplied.map(lp -> Point.at(lp.slot(), lp.hash())).orElse(coldStart);
    return resumeStart(chainDbTip, overlay);
  }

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

  /**
   * Probe keep-alive every {@link #KEEP_ALIVE_INTERVAL_MILLIS} so the peer's liveness timer never
   * expires during a long catch-up (which the relay answers with a connection reset — observed as a
   * ~97 s constant drop even while ChainSync/BlockFetch were busy). Runs on its own virtual thread
   * for the lifetime of one connection: it returns when {@code running} goes false (graceful stop)
   * or when {@code probe} throws because the channel closed on a disconnect — the follow loop then
   * reconnects. The cookie rotates so each probe expects its own echo.
   */
  private static void periodicKeepAlive(KeepAliveClient keepAlive, BooleanSupplier running) {
    int cookie = KEEP_ALIVE_COOKIE;
    try {
      while (running.getAsBoolean()) {
        Thread.sleep(KEEP_ALIVE_INTERVAL_MILLIS);
        cookie = (cookie + 1) & 0xFFFF;
        keepAlive.probe(cookie);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt(); // connection teardown / shutdown
    } catch (RuntimeException dropped) {
      // The keep-alive channel closed (the connection dropped) — the follow loop handles reconnect.
    }
  }
}
