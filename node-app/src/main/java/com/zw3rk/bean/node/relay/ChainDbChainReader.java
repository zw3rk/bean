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

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.ImmutableDb.StoredHeader;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Adapts the {@link ChainDb} to the {@link ChainReader} view the relay servers (ChainSync /
 * BlockFetch) read from. It maps the storage layer's hash-keyed blocks to chain {@link Point}s and
 * returns the stored header and body verbatim — the relay re-serves byte-for-byte exactly what it
 * received, so there is no re-encoding that could diverge from a real upstream.
 */
public final class ChainDbChainReader implements ChainReader {

  private final ChainDb chainDb;

  /**
   * When {@code true}, this reader honestly <em>backfills</em> an origin sync from a non-archival
   * (snapshot-bootstrapped / front-pruned) store by serving its recent settled chain as the
   * origin-successor — enabled ONLY on our own authenticated relay-follow link, so our relay can
   * fill its window with the recent ~k blocks. {@code false} (the default) keeps the
   * ADR-0020-strict behaviour for every public / untrusted reader: an origin sync is refused unless
   * we genuinely {@link ChainDb#holdsGenesis() hold genesis}.
   */
  private final boolean relayBackfill;

  /**
   * When {@code true}, this reader serves a from-genesis boot: an EMPTY store answers an offered
   * {@link Point#ORIGIN} with itself, because on a genesis-rooted network the origin is an ancestor
   * of every chain — there is no snapshot base or pruned prefix that could make it a lie. {@code
   * false} (the default) keeps the strict behaviour for every current call site: an empty store
   * that may be snapshot-rooted or front-pruned refuses the origin, exactly like a non-empty one.
   * Set {@code true} ONLY on the unauthenticated N2N server reader at a from-genesis boot (the
   * boot mode is known where the RelayServer is wired, from the snapshot vs genesis boot); the
   * N2C, authenticated relay-follow and relayBackfill readers stay {@code false}.
   */
  private final boolean genesisRooted;

  /**
   * #169 (Lat-1): the optional opportunistic-announce fast path. When present, {@link #nextHeader},
   * {@link #awaitNextHeader} and {@link #block} consult it FIRST (a lock-free volatile read), so a
   * peer parked at our tip is served a freshly forged header/body without the ChainDB append's
   * {@code notifyAll} → serving-thread wakeup queuing behind the settler/backpressure herd on the
   * ChainDB monitor. {@code null} (the default) is the pre-#169 path, byte-for-byte unchanged.
   */
  private final Optional<PendingHeaderBuffer> announceBuffer;

  /**
   * P0 tentative-header diffusion pipelining: the follower-published single-block forward extension
   * awaiting ledger commit. Consulted after {@link #announceBuffer} (our own committed forge wins)
   * and before the ChainDB read, so a peer parked at our tip is rolled the tentative header forward
   * the instant it is published — and its body is BlockFetch-servable pre-commit. {@code null} (the
   * default) is the pre-P0 behaviour, byte-for-byte unchanged.
   */
  private final Optional<TentativeHeaderPipelining> tentative;

  public ChainDbChainReader(ChainDb chainDb) {
    this(chainDb, false, null);
  }

  /**
   * @param relayBackfill {@code true} only for the reader served over our authenticated
   *     relay-follow link (so the relay can backfill its window from a non-archival producer); the
   *     public ChainSync and N2C readers MUST stay {@code false} (ADR-0020-strict). See {@link
   *     #relayBackfill}.
   */
  public ChainDbChainReader(ChainDb chainDb, boolean relayBackfill) {
    this(chainDb, relayBackfill, null);
  }

  /**
   * @param announceBuffer the opportunistic-announce fast path (#169), or {@code null} to disable
   *     it (the pre-#169 behaviour). Shared with the producer's {@code ForgeLoop.setAnnounceBuffer}
   *     so a forged header is servable at forge-time via the lock-free buffer.
   */
  public ChainDbChainReader(
      ChainDb chainDb, boolean relayBackfill, PendingHeaderBuffer announceBuffer) {
    this(chainDb, relayBackfill, announceBuffer, null, false);
  }

  /**
   * @param tentative the tentative-header pipelining (P0), or {@code null} to disable it (the
   *     pre-P0 behaviour). The shared instance the follower publishes into, so a Praos-validated,
   *     body-hash-matched forward extension is servable before ledger commit.
   */
  public ChainDbChainReader(
      ChainDb chainDb,
      boolean relayBackfill,
      PendingHeaderBuffer announceBuffer,
      TentativeHeaderPipelining tentative) {
    this(chainDb, relayBackfill, announceBuffer, tentative, false);
  }

  /**
   * Full constructor.
   *
   * @param genesisRooted {@code true} only for the reader served over the unauthenticated N2N
   *     server on a from-genesis boot (so an empty store honestly intersects at the origin); every
   *     other reader — N2C, authenticated relay-follow, relayBackfill — passes {@code false} (see
   *     {@link #genesisRooted}).
   */
  public ChainDbChainReader(
      ChainDb chainDb,
      boolean relayBackfill,
      PendingHeaderBuffer announceBuffer,
      boolean genesisRooted) {
    this(chainDb, relayBackfill, announceBuffer, null, genesisRooted);
  }

  /**
   * Full constructor.
   *
   * @param tentative the tentative-header pipelining (P0), or {@code null} to disable it (the
   *     pre-P0 behaviour). The shared instance the follower publishes into.
   * @param genesisRooted {@code true} only for the reader served over the unauthenticated N2N
   *     server on a from-genesis boot (so an empty store honestly intersects at the origin); every
   *     other reader — N2C, authenticated relay-follow, relayBackfill — passes {@code false} (see
   *     {@link #genesisRooted}).
   */
  public ChainDbChainReader(
      ChainDb chainDb,
      boolean relayBackfill,
      PendingHeaderBuffer announceBuffer,
      TentativeHeaderPipelining tentative,
      boolean genesisRooted) {
    this.chainDb = chainDb;
    this.relayBackfill = relayBackfill;
    this.announceBuffer = Optional.ofNullable(announceBuffer);
    this.tentative = Optional.ofNullable(tentative);
    this.genesisRooted = genesisRooted;
  }

  private static Point pointOf(StoredHeader header) {
    return Point.at(header.slotNo(), header.hash());
  }

  @Override
  public Tip tip() {
    return chainDb
        .tipParent()
        .map(p -> new Tip(Point.at(p.slotNo(), p.hash()), p.blockNo()))
        .orElse(new Tip(Point.ORIGIN, 0));
  }

  @Override
  public Optional<Point> findIntersect(List<Point> points) {
    // STO40-1: a known hash paired with a wrong slot is not an intersection — only offered points
    // whose (slotNo, hash) both match our chain are eligible, and the winner is remapped from our
    // chain (never the peer's slot echoed back as an unoffered point).
    List<byte[]> eligible = new ArrayList<>();
    for (Point p : points) {
      if (p.isOrigin()) {
        continue;
      }
      if (chainDb.extensionParent(p.hash()).filter(e -> e.slotNo() == p.slotNo()).isPresent()) {
        eligible.add(p.hash());
      }
    }
    Optional<Point> real =
        chainDb
            .findIntersect(eligible)
            .flatMap(h -> chainDb.extensionParent(h).map(e -> Point.at(e.slotNo(), e.hash())));
    if (real.isPresent()) {
      return real;
    }
    if (points.stream().noneMatch(Point::isOrigin)) {
      return Optional.empty(); // no concrete match and no origin offered — nothing to intersect
    }
    // The origin is a valid intersection if we still hold the chain from block 0 — then it is a
    // genuine genesis successor.
    if (chainDb.holdsGenesis()) {
      return Optional.of(Point.ORIGIN);
    }
    // Liveness hole 2 (f-intersect): on an EMPTY store holdsGenesis() is false (there is no block
    // 0 yet) — yet for a genesis-rooted store (from-genesis boot, no snapshot base, no pruning)
    // the origin is still the honest answer: it is an ancestor of every chain on that network, so
    // there is no unlinkable snapshot base that could make it a lie. This fires ONLY when the
    // reader is explicitly marked genesisRooted (the unauthenticated N2N server reader at a
    // from-genesis boot) AND the store is empty (see isEmptyGenesisRooted): an empty
    // snapshot-rooted or front-pruned store keeps refusing (genesisRooted is false there), and a
    // non-empty store — pruned or not — never reaches this branch with a different answer than
    // before. Round 11 item 1 shares this predicate with servesCursor and nextHeader.
    if (isEmptyGenesisRooted()) {
      return Optional.of(Point.ORIGIN);
    }
    // Otherwise this is a snapshot-bootstrapped or front-pruned (ADR-0020) store that starts above
    // block 0. To an UNTRUSTED reader we must report not-found: serving our oldest block as "the
    // block after origin" would hand it a chain with a broken prevHash link, so it syncs the early
    // chain from an archival node / Mithril instead. The ONE exception is our own authenticated
    // relay-follow link ({@code relayBackfill}): there we accept the origin so OUR relay can
    // backfill its window from our recent settled chain (see {@link #nextHeader}). This never
    // relaxes ADR-0020 for the public / N2C readers — they are constructed strict.
    return relayBackfill ? Optional.of(Point.ORIGIN) : Optional.empty();
  }

  @Override
  public Optional<ServedHeader> nextHeader(Point cursor) {
    // #169 (Lat-1): consult the opportunistic-announce fast path FIRST. A hit means a block we just
    // forged extends this cursor — serve its header from the lock-free buffer, skipping the ChainDB
    // read. Byte-identical to the ChainDB-served header (the buffer holds the SAME ns8Header bytes
    // addBlock stored), and only ever the just-forged successor (matched by parent hash), so a peer
    // at any earlier cursor falls through to the ChainDB catch-up path below.
    if (announceBuffer.isPresent()) {
      Optional<ServedHeader> fast = announceBuffer.get().headerAfter(cursor);
      if (fast.isPresent()) {
        return fast;
      }
    }
    // P0 tentative-header diffusion pipelining: a hit means a Praos-validated, body-hash-matched
    // forward extension was published past this cursor but not yet committed — serve it now (the
    // commit serves byte-identical content, so there is no duplicate announce). After our own
    // committed forge (above) and before the ChainDB read.
    if (tentative.isPresent()) {
      Optional<ServedHeader> fast = tentative.get().headerAfter(cursor);
      if (fast.isPresent()) {
        return fast;
      }
    }
    // Honest backfill for our authenticated relay (relayBackfill) when the peer's cursor is at the
    // origin but we do NOT hold genesis: serve our settled TIP — or, before anything has settled,
    // our oldest retained block — as the block-after-origin. The relay then anchors there and
    // follows the volatile fragment forward, filling its window with the recent ~k blocks WITHOUT
    // waiting for a new block to forward-fill. Anchoring at the immutable TIP (not its base) keeps
    // the backfill bounded to the recent suffix, never the whole settled history. A genesis-holding
    // store falls through to the normal path below (next(null) = block 0). Public / N2C readers are
    // strict (relayBackfill=false) and never reach this branch — findIntersect refused their
    // origin.
    if (cursor.isOrigin() && relayBackfill && !chainDb.holdsGenesis()) {
      return chainDb
          .immutable()
          .tipHeader()
          .or(() -> chainDb.nextHeader(null))
          .map(b -> new ServedHeader(pointOf(b), b.header()));
    }
    // DIFF-3: mirror the findIntersect origin guard. A strict (non-backfill) reader on a
    // snapshot-bootstrapped / front-pruned store must NOT serve its oldest retained block (the
    // snapshot base) as the block-after-origin — that header's prevHash is unlinkable, so an
    // origin-cursor peer would get a broken chain. The relayBackfill origin case was handled above;
    // a genesis-holding store falls through (next(null) = block 0, a genuine origin successor).
    // Round 11 item 1: an EMPTY genesis-rooted store (from-genesis boot, no snapshot base, no
    // pruning) also falls through — next(null) is empty at the tip, so the responder parks
    // (AwaitReply) on the tip-change signal instead of ending the session, exactly as upstream
    // does (chainSyncServerForFollower blocks when the follower is at the head). Same condition
    // as findIntersect's liveness-hole-2 branch, so the three methods agree; every other reader
    // keeps refusing. L1 (round-11 review): the emptiness check runs FIRST — holdsGenesis()
    // and size() take the ChainDb monitor separately, and block 0 landing between them would read
    // empty-then-nonempty (false although the origin is now serveable) and end the session.
    // Emptiness observed first short-circuits true before the block can land.
    if (cursor.isOrigin() && !isEmptyGenesisRooted() && !chainDb.holdsGenesis()) {
      return Optional.empty();
    }
    byte[] afterHash = cursor.isOrigin() ? null : cursor.hash();
    return chainDb.nextHeader(afterHash).map(b -> new ServedHeader(pointOf(b), b.header()));
  }

  @Override
  public Optional<byte[]> block(Point point) {
    // #169 (Lat-1): answer the BlockFetch of a just-forged block from the fast path so the pull is
    // servable at forge-time, before/without a ChainDB read. Byte-identical to the ChainDB body
    // (the buffer holds the SAME cardanoBlock bytes). Any other point falls through to the ChainDB.
    // PERF-13: borrow the buffered bytes (no per-hit clone) — the BlockFetch serve path only
    // serialises them to the wire (read-only), exactly as the ChainDB fall-through below already
    // hands out the settled block's body by reference; N peers pulling the just-forged block no
    // longer each pay a full-body copy at the latency-critical instant.
    if (announceBuffer.isPresent()) {
      Optional<byte[]> fast = announceBuffer.get().blockAtBorrowed(point);
      if (fast.isPresent()) {
        return fast;
      }
    }
    // P0: the tentative body is servable the instant it is published, so a downstream BlockFetch
    // succeeds immediately — before ledger validation commits. Byte-identical to the commit.
    if (tentative.isPresent()) {
      Optional<byte[]> fast = tentative.get().blockAt(point);
      if (fast.isPresent()) {
        return fast;
      }
    }
    return chainDb.get(point.hash()).map(StoredBlock::body);
  }

  /**
   * N-BFPRE: the BlockFetch preflight's index probe. Answers "do we hold this body, and how big is
   * it" from the announce buffer (already resident) or the ChainDB's in-memory indices, with NO
   * segment read — so an unauthenticated {@code MsgRequestRange} can no longer buy a body
   * materialisation per named point. Without this override {@code ChainReader}'s default falls
   * through to {@link #block}, which is precisely the amplification the finding names.
   */
  @Override
  public java.util.OptionalLong blockSize(Point point) {
    if (announceBuffer.isPresent()) {
      Optional<byte[]> fast = announceBuffer.get().blockAtBorrowed(point);
      if (fast.isPresent()) {
        return java.util.OptionalLong.of(fast.get().length);
      }
    }
    // P0: answer the preflight from the tentative buffer so a BlockFetch range over the tentative
    // block is sized without a body read, exactly as the forge fast path above.
    if (tentative.isPresent()) {
      Optional<byte[]> fast = tentative.get().blockAt(point);
      if (fast.isPresent()) {
        return java.util.OptionalLong.of(fast.get().length);
      }
    }
    return chainDb.bodySize(point.hash());
  }

  /**
   * Detect a reorg that dropped {@code cursor} from our chain (a {@code rollbackTo}/{@code
   * switchToFork} removed it from the volatile fragment, so {@link ChainDb#get} no longer finds it)
   * and name the point the peer must roll back to. The settled (immutable) tip is a
   * <em>guaranteed</em> common ancestor — a switch never crosses the immutable boundary ({@code
   * switchToFork} refuses a &gt;k reorg) — so rolling back to it (or the origin, when nothing is
   * settled) is always valid and never over-rolls beyond the safe window; the peer then re-fetches
   * the new suffix forward. The origin is always on chain (never a rollback target), and a
   * still-retrievable cursor needs none.
   */
  @Override
  public Optional<Point> rollbackPoint(Point cursor) {
    if (tentative.isPresent()) {
      TentativeHeaderPipelining t = tentative.get();
      // P0 (CIP-118 tentative-header rollback): the cursor names the last REJECTED tentative
      // block — roll the peer back to the canonical parent it extended. Checked before the
      // contains gate below: a rejected tentative hash is never on our chain.
      Optional<Point> hint = t.rollbackHint(cursor);
      if (hint.isPresent()) {
        return hint;
      }
      // Still pending (published, verdict outstanding): the peer is on our tentative tip — no
      // rollback while the commit/reject verdict is open. The reconcile drops it either way.
      if (t.servesPending(cursor)) {
        return Optional.empty();
      }
    }
    if (cursor.isOrigin() || chainDb.contains(cursor.hash())) {
      return Optional.empty(); // origin is always on chain; a retained cursor was not reorged away
    }
    // #169 (Lat-1): a reorg dropped this cursor from our chain — the moment to retract a stale
    // opportunistic-announce entry. Our own just-forged block can itself be the block a competing
    // fork orphaned; left in the buffer it would keep re-serving the abandoned header to a peer
    // that
    // rolls back to its parent (a diffusion livelock). Drop it iff it is no longer on our chain.
    // This runs only on the cold reorg branch (the hot no-reorg path returned above), so the extra
    // ChainDB lookup never touches the steady-state serve. A live block stays (a benign duplicate
    // of
    // the ChainDB serve).
    announceBuffer.ifPresent(b -> b.retractIfAbsent(hash -> !chainDb.contains(hash)));
    // P0: same orphan-drop for a tentative block a reorg stranded (its parent left our chain, so
    // it can never commit). Peers served it roll back via the settled-tip fallback below.
    tentative.ifPresent(t -> t.retractIfAbsentFromChain(chainDb));
    // STO14-1: this cursor may name a volatile block a fork switch evicted — and the switch's new
    // branch may since have settled past the fork point, so the settled tip below names a block
    // this follower never followed. The recorded anchor is the intersection the follower must roll
    // back to instead. Cursors for hashes never held (unknown peers) keep the settled-tip
    // fallback below.
    Optional<Optional<ChainExtension.Parent>> recorded = chainDb.rollbackAnchorFor(cursor.hash());
    if (recorded.isPresent()) {
      Optional<ChainExtension.Parent> anchor = recorded.get();
      if (anchor.isEmpty()) {
        return Optional.of(Point.ORIGIN);
      }
      ChainExtension.Parent p = anchor.get();
      return Optional.of(Point.at(p.slotNo(), p.hash()));
    }
    return chainDb
        .immutable()
        .tipParent()
        .map(p -> Point.at(p.slotNo(), p.hash()))
        .or(() -> Optional.of(Point.ORIGIN));
  }

  /**
   * Round 11 item 1: the empty-store half of the origin contract. True only for a reader explicitly
   * marked genesisRooted (the unauthenticated N2N server reader on a from-genesis boot) while the
   * store holds nothing — the exact condition under which {@link #findIntersect} answers ORIGIN.
   * The origin is then serveable (at our tip: an ancestor of every chain on a genesis-rooted
   * network), so the responder parks on the tip-change signal and rolls block 0 forward when it
   * lands, as upstream does. A snapshot-seeded, front-pruned, backfill or non-empty store never
   * takes this branch.
   */
  private boolean isEmptyGenesisRooted() {
    return genesisRooted && chainDb.size() == 0;
  }

  @Override
  public boolean servesCursor(Point cursor) {
    if (cursor.isOrigin()) {
      // A strict snapshot/front-pruned reader refuses origin in findIntersect/nextHeader and must
      // report the same fact here. Otherwise ChainSync mistakes the unservable origin for our tip,
      // sends AwaitReply, and parks forever waiting for a successor it can never serve. An empty
      // genesis-rooted store is the one honest exception (see isEmptyGenesisRooted). L1
      // (round-11 review): emptiness first — holdsGenesis() and size() take the monitor
      // separately, so the old order could read empty-then-nonempty across a landing block 0
      // (false, ending the session); emptiness observed first short-circuits true.
      return relayBackfill || isEmptyGenesisRooted() || chainDb.holdsGenesis();
    }
    // Includes the opportunistic just-forged block before it reaches ChainDB.
    if (announceBuffer.isPresent() && announceBuffer.get().blockAtBorrowed(cursor).isPresent()) {
      return true;
    }
    // P0: a peer parked on the pending tentative block is serveable (it waits out the verdict;
    // the reconcile either commits it — still serveable — or hints it back to canonical).
    if (tentative.isPresent() && tentative.get().servesPending(cursor)) {
      return true;
    }
    return chainDb.contains(cursor.hash());
  }

  /**
   * Event-driven: blocks on the ChainDB's tip-change signal rather than polling, so a forged block
   * is rolled forward to a parked peer the instant {@code addBlock} adopts it (zero poll latency).
   * Reading the tip version <em>before</em> the {@link #nextHeader} check closes the race — a block
   * that lands in between bumps the version, so {@code awaitTipChange} returns at once instead of
   * sleeping through a missed wakeup.
   */
  @Override
  public Optional<ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
    long deadlineNanos = System.nanoTime() + timeout.toNanos();
    while (true) {
      // Capture the combined tip+poke wake version BEFORE consulting any header source so a
      // publish/append landing between the check and awaitTipOrPoke cannot be missed.
      long wakeVersion = chainDb.tipWakeVersion();
      // #169 (Lat-1): check the opportunistic-announce fast path BEFORE the ChainDB read.
      // When a forge published a header past this cursor, the parked responder returns it here
      // with a single lock-free volatile read — never queuing behind the settler/backpressure herd.
      if (announceBuffer.isPresent()) {
        Optional<ServedHeader> fast = announceBuffer.get().headerAfter(cursor);
        if (fast.isPresent()) {
          return fast;
        }
      }
      // P0: a publish/reject pokes the tip waiters, so this re-check fires with no poll delay.
      if (tentative.isPresent()) {
        Optional<ServedHeader> fast = tentative.get().headerAfter(cursor);
        if (fast.isPresent()) {
          return fast;
        }
      }
      Optional<ServedHeader> header = nextHeader(cursor);
      if (header.isPresent()) {
        return header;
      }
      long remainingNanos = deadlineNanos - System.nanoTime();
      if (remainingNanos <= 0) {
        return Optional.empty();
      }
      chainDb.awaitTipOrPoke(wakeVersion, Duration.ofNanos(remainingNanos));
      if (chainDb.isClosed()) {
        // The store closed while we held the reply open. awaitTipChange short-circuits on a closed
        // store (it returns at once rather than parking), so looping back would busy-spin — pinning
        // a virtual-thread carrier until the deadline and, accumulated across closed relays,
        // starving
        // the scheduler so fresh handshakes never get a carrier. Bail like WindowedChainReader
        // does;
        // the responder's `while (channel.isOpen())` loop then ends as its channel is torn down.
        return Optional.empty();
      }
    }
  }
}
