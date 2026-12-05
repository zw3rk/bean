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
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.Arrays;
import java.util.Optional;

/**
 * Tentative-header diffusion pipelining (P0): announce a Praos-validated, body-hash-matched block
 * to downstream ChainSync peers <em>before</em> full ledger validation + persistence finish —
 * matching upstream {@code Ouroboros.Consensus.MiniProtocol.ChainSync.Server} tentative headers
 * (CIP-118).
 *
 * <p>A header is eligible as a tentative header only when it is a <b>single-block forward
 * extension directly on top of our current canonical tip</b> ({@code header.prevHash()} equals the
 * tip hash) that has <b>already passed Praos header validation</b> (VRF, KES, opcert, slot/blockNo
 * monotonicity — the fragment's {@code PeerHeaderValidator} evolves only on validated headers) and
 * <b>body-hash verification</b> ({@code FetchedBlockVerifier} binds the fetched body to the header
 * that names it, so the exact raw block bytes are in hand for any downstream {@code BlockFetch}).
 * Forks, non-contiguous headers and multi-block runs are never published tentatively — they fall
 * back to the normal post-commit serve path.
 *
 * <p>Lifecycle (all calls from the follower run under {@code selectionMonitor}, so publish and
 * reconcile never race each other; many peer-serving threads read concurrently):
 *
 * <ol>
 *   <li>{@link #maybePublish} stores the header + body in a single-slot buffer and pokes the
 *       tip-change waiters ({@link ChainDb#pokeTipWaiters}) so a peer parked at our tip is rolled
 *       the header forward with no poll delay — before ledger validation runs.
 *   <li>{@link #reconcile} runs after the reorg attempt: if the block was adopted it is on our
 *       chain now, so the entry is dropped silently (downstream peers already at it stay parked —
 *       no duplicate {@code RollForward}); otherwise the entry is dropped with a rollback hint to
 *       the parent and the waiters are poked, so a served peer gets a {@code RollBackward} to our
 *       canonical tip (the upstream tentative-header rollback protocol).
 * </ol>
 *
 * <p><b>Kill-switch:</b> {@code -Dcardano.bean.diffusion.tentativeHeaders=false} disables
 * publication (every serve falls back to post-commit, byte-identical to before). Default {@code
 * true}. The key is documented in {@code
 * lode/research/multi-network/system-properties.md} so the config-key-docs ratchet stays green.
 */
public final class TentativeHeaderPipelining {

  /** Kill-switch property; {@code false} restores the pure post-commit serve path. */
  public static final String ENABLE_PROPERTY = "cardano.bean.diffusion.tentativeHeaders";

  /** Whether tentative publication is enabled (default {@code true}). Read live, so tests and the
   * kill-switch flip it without a restart. */
  public static boolean enabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "true"));
  }

  /** Alias of {@link #enabled()} for the production boot wiring. */
  public static boolean isEnabled() {
    return enabled();
  }

  /** The ns8 era-tagged header form the ChainDB stores and ChainSync serves verbatim. */
  public static byte[] ns8HeaderOf(BlockHeader header) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(2)
        .writeUInt(header.eraIndex())
        .writeCborInCbor(header.rawHeader())
        .toByteArray();
  }

  /** A published-but-uncommitted tentative block and the canonical parent it extends. */
  private record Published(Point point, Point parent) {}

  /** A rejected tentative block and the canonical point a served peer must roll back to. */
  private record Retracted(Point point, Point parent) {}

  private final PendingHeaderBuffer buffer = new PendingHeaderBuffer();
  /** Pokes the tip-change waiters (production: {@link ChainDb#pokeTipWaiters}) on publish/reject. */
  private final Runnable pokeWaiters;

  /** The outstanding tentative publication, or null when none was published (or reconciled). */
  private volatile Published published;

  /** The last rejected tentative block, or null when none (the rollback hint for served peers). */
  private volatile Retracted retracted;

  public TentativeHeaderPipelining(Runnable pokeWaiters) {
    this.pokeWaiters = pokeWaiters == null ? () -> {} : pokeWaiters;
  }

  /**
   * Publish {@code header} (with its verified {@code bareBlock} body) as tentative, iff it is a
   * single-block forward extension of {@code chainDb}'s current canonical tip. The header must
   * already be Praos-validated and the body already hash-verified by the caller — this method
   * checks only the fail-closed shape (enabled, single, parent-linked). Publishes the exact bytes
   * the ChainDB will store, so a later commit serves byte-identical content with no duplicate
   * announce. Returns whether anything was published.
   */
  public boolean maybePublish(BlockHeader header, byte[] bareBlock, ChainDb chainDb) {
    if (!enabled() || header == null || bareBlock == null || chainDb == null) {
      return false;
    }
    Optional<StoredBlock> tip = chainDb.tip();
    Point parent;
    byte[] parentHash;
    if (tip.isEmpty()) {
      // Bootstrap: only a genesis successor (empty prevHash) may extend an empty chain.
      if (header.prevHash().length != 0) {
        return false;
      }
      parent = Point.ORIGIN;
      parentHash = null;
    } else {
      StoredBlock t = tip.get();
      if (!Arrays.equals(header.prevHash(), t.hash())) {
        return false; // fork or non-contiguous — never tentative
      }
      parent = Point.at(t.slotNo(), t.hash());
      parentHash = t.hash();
    }
    Point point = Point.at(header.slot(), header.headerHash());
    buffer.publish(parentHash, header.slot(), header.headerHash(), ns8HeaderOf(header), bareBlock);
    published = new Published(point, parent);
    pokeWaiters.run();
    return true;
  }

  /** The pending tentative point, or empty when nothing is published (test/inspection). */
  public Optional<Point> pendingPoint() {
    return buffer.pendingPoint();
  }

  /** Whether {@code point} is the currently pending tentative block (for the serve path). */
  public boolean servesPending(Point point) {
    return buffer.blockAtBorrowed(point).isPresent();
  }

  /** The tentative header, if it extends {@code cursor} (for the serve path). */
  public Optional<ChainReader.ServedHeader> headerAfter(Point cursor) {
    return buffer.headerAfter(cursor);
  }

  /** The tentative body, borrowed read-only, if {@code point} is the pending block. */
  public Optional<byte[]> blockAt(Point point) {
    return buffer.blockAtBorrowed(point);
  }

  /**
   * The rollback target for {@code cursor} when it names the last <em>rejected</em> tentative
   * block: the canonical parent it extended. Empty otherwise (including while a tentative block is
   * still pending — a peer parked on it must wait for the commit/reject verdict, not roll back).
   */
  public Optional<Point> rollbackHint(Point cursor) {
    Retracted r = retracted;
    if (r != null && r.point().equals(cursor)) {
      return Optional.of(r.parent());
    }
    return Optional.empty();
  }

  /**
   * Drop the pending entry when a reorg stranded it — i.e. its <em>parent</em> left our chain, so
   * it can never commit (cold reorg path). A still-pending entry is deliberately NOT dropped for
   * its own absence: unlike the forge fast path (published only after confirm), a tentative block
   * is never on our chain until the verdict lands, so testing its own hash would retract every
   * outstanding publication on the first unrelated rollback probe and strand the served peer with
   * no hint. The guarded clear names the exact carrier examined, so a concurrent newer publication
   * survives.
   */
  public void retractIfAbsentFromChain(ChainDb chainDb) {
    Published pub = published;
    if (pub == null) {
      return;
    }
    Point parent = pub.parent();
    boolean stranded = !parent.isOrigin() && !chainDb.contains(parent.hash());
    if (stranded && published == pub) {
      byte[] hash = pub.point().hash();
      buffer.retractIfAbsent(h -> Arrays.equals(h, hash));
      if (published == pub) {
        published = null;
      }
    }
  }

  /**
   * Reconcile the outstanding publication (if any) after the reorg attempt that may have adopted
   * it. Adopted (the hash is on our chain now) ⇒ drop silently: the ChainDB serves it, so peers
   * already at it stay parked with no duplicate {@code RollForward}, and late peers catch up from
   * the commit. Not adopted ⇒ record a rollback hint to the canonical parent, drop, and poke the
   * waiters so served peers roll back promptly (CIP-118). Never touches a newer publication: each
   * predicate names the exact reconciled hash.
   */
  public void reconcile(ChainDb chainDb) {
    Published pub = published;
    if (pub == null) {
      return;
    }
    published = null;
    byte[] hash = pub.point().hash();
    if (chainDb.contains(hash)) {
      buffer.retractIfAbsent(h -> Arrays.equals(h, hash));
      return;
    }
    retracted = new Retracted(pub.point(), pub.parent());
    buffer.retractIfAbsent(h -> Arrays.equals(h, hash));
    pokeWaiters.run();
  }
}
