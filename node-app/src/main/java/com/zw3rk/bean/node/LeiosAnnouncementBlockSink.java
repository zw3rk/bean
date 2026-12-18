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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * magic-164 respin — the <b>EB-announcement observation</b> seam: decorates the follow's {@link
 * BlockSink} so that every ADOPTED Dijkstra ranking block whose 12-field header carries a {@code
 * leios_announcement} registers its announcing-RB voting context with the {@link
 * LeiosProducerService} ({@code onRbAnnouncement(rbHash, rbSlot, announcedEbHash)}). Announcements
 * ride ChainSync headers on the respun net (there is no wire announcement message any more), so the
 * adoption path is where bean learns "RB X announced EB Y" — the binding a respin vote signs.
 *
 * <p>Purely an observer: every {@link BlockSink} operation passes straight through to the delegate
 * (the observation happens before the apply, and a malformed header must never wedge the follow) —
 * but an observation failure is never merely swallowed: it is logged loudly, because it means the
 * RB is never registered as an announcer and no committee seat, including bean's own, can vote on
 * whatever EB it announced. The producer service is resolved lazily via a supplier (it is built
 * after the sink composition in {@link FullNodeMain}); a {@code null} resolution is a no-op, so the
 * decorator is inert on a non-producing follower.
 */
public final class LeiosAnnouncementBlockSink implements BlockSink {

  private static final System.Logger LOG =
      System.getLogger(LeiosAnnouncementBlockSink.class.getName());

  private final BlockSink delegate;
  private final Supplier<LeiosProducerService> leios;

  public LeiosAnnouncementBlockSink(BlockSink delegate, Supplier<LeiosProducerService> leios) {
    this.delegate = delegate;
    this.leios = leios;
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    observeAnnouncement(point, rawBlock);
    delegate.applyBlock(point, rawBlock);
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    observeAnnouncement(point, rawBlock);
    delegate.applyBlock(point, rawBlock, endorserBlockTxBodies);
  }

  /**
   * S7-R5-C1(b) — forward the outer composite's predecode instead of dropping it to the raw path:
   * the observation needs only the header (already cheap), and the core composite fans the same
   * {@code pre} to its children — whose {@code applyDecoded} handling of it is exactly what they do
   * with the predecode they would otherwise recompute from the same bytes. A delegate without an
   * {@code applyDecoded} override falls back to the raw three-arg call via the interface default,
   * i.e. today's behaviour byte for byte.
   */
  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    observeAnnouncement(pre.point(), pre.rawBlock());
    delegate.applyDecoded(pre);
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    delegate.rollbackTo(point);
  }

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return delegate.appliedPoint();
  }

  @Override
  public boolean realignTo(LedgerPoint resumePoint) {
    return delegate.realignTo(resumePoint);
  }

  // Fix A: forward the reorg-batch bracket to the wrapped follow sink so the batched mempool prune
  // reaches MempoolPruneBlockSink through this observer decorator.
  @Override
  public AdoptionScope adoptionScope() {
    return delegate.adoptionScope();
  }

  @Override
  public void beginReorgBatch() {
    delegate.beginReorgBatch();
  }

  @Override
  public void endReorgBatch() {
    delegate.endReorgBatch();
  }

  /**
   * Decode the adopted block's header and, when it is a Dijkstra header carrying a {@code
   * leios_announcement}, register {@code (rbHash = point.hash(), rbSlot = point.slot(),
   * announcedEb)} with the producer service. Best-effort: any decode failure never propagates (the
   * adopted block was already validated upstream; this observer must never disturb the fold) — but
   * it is logged, never silently dropped; see {@link #observe}.
   */
  private void observeAnnouncement(LedgerPoint point, byte[] rawBlock) {
    LeiosProducerService svc = leios.get();
    if (svc == null) {
      return; // not producing Leios — inert
    }
    observe(svc, point.slot(), point.hash(), rawBlock);
  }

  /**
   * WP14 — observe a <b>self-forged</b> block's announcement AT FORGE TIME. A block bean forges
   * bypasses the follow sinks (the ForgeLoop appends to the ChainDb only — WP11) and reaches this
   * decorator only via the reorg heal at the NEXT adoption, which routinely lands after the {@code
   * [announce+3, announce+7]} vote window — so bean's own committee seats could never vote on
   * bean's OWN announced EBs (live: rb {@code 66a45931…} / EB {@code 7d70cc05…}, zero self-votes
   * despite bean's tip being the announcer the whole time). Upstream counts the forger as the
   * tip-holder of its own block instantly, so the announcement observation must too. Idempotent
   * with the heal's later re-delivery ({@code onRbAnnouncement} is {@code computeIfAbsent} per RB
   * hash). Best-effort like the adoption path.
   *
   * <p>Under rc-2026w41 the forger also announces the block's EB on LeiosNotify here, before any
   * offer of it ({@link LeiosProducerService#announceForgedBlock}); under W36 that is a no-op.
   *
   * <p>{@code rawBlock} must be the era-wrapped {@code cardanoBlock} union arm ({@code [eraIdx,
   * eraBlock]}) — the form every received block arrives in — which is {@code
   * ForgeLoop.Forged#cardanoBlock()}, never {@code Forged#block()}: for a Conway forge that is the
   * bare era block, which the strict decoder rightly refuses. The decoder is deliberately not made
   * lenient; it also parses peer data.
   *
   * @return whether the block decoded (a plain RB counts); {@code false} also when {@code svc} is
   *     null
   */
  public static boolean observeForged(
      LeiosProducerService svc, long slot, byte[] headerHash, byte[] rawBlock) {
    if (svc == null) {
      return false;
    }
    boolean decoded = observe(svc, slot, headerHash, rawBlock);
    svc.announceForgedBlock(rawBlock, headerHash);
    return decoded;
  }

  /**
   * Observe an announcement from the ChainSync <b>header</b>, before the body is fetched or the
   * block applied. The adoption path below sees an announcing RB only once its block is applied,
   * which on magic-164 ran 4-6 slots behind the header against a vote window of {@code [announce+3,
   * announce+7]} — so bean entered every window already late, and the shortfall was counted as
   * {@code unknown-rb} (a peer vote for an RB not yet in {@code byRbHash}) and read as a follow gap
   * it never was. The announcement is in the header the follow path already decodes and discards,
   * so registering here costs nothing and restores the timing the protocol assumes: learn at
   * announce, wait out the {@code 3*L_hdr} equivocation window, vote.
   *
   * <p>{@code praosHeader} is the verbatim {@code [header_body, body_signature]} item — exactly
   * what {@code BlockHeader.rawHeader()} captures off the wire and what the block carries, pinned
   * by {@code Regression_leios_announcement_registered_from_chainsync_header}.
   *
   * <p>Idempotent with the later adoption-path observation ({@code onRbAnnouncement} is {@code
   * computeIfAbsent} per RB hash), and best-effort like every path here.
   */
  public static void observeHeader(
      LeiosProducerService svc, long slot, byte[] hash, byte[] praosHeader) {
    if (svc == null) {
      return; // not producing Leios — inert
    }
    try {
      register(svc, slot, hash, praosHeader);
    } catch (RuntimeException decodeFailed) {
      warnUnregistered(hash, slot, decodeFailed);
    }
  }

  /** The shared decode: register the header's field-11 announcement, if present. Never throws. */
  private static boolean observe(
      LeiosProducerService svc, long slot, byte[] hash, byte[] rawBlock) {
    com.zw3rk.bean.node.leios.LeiosIngestProbe.applied(hash, slot);
    try {
      BlockView view = BlockView.decodeHeaderOnly(rawBlock);
      if (!view.isDijkstra()) {
        return true; // only Dijkstra headers can carry an announcement
      }
      register(svc, slot, hash, view.headerCbor());
      return true;
    } catch (RuntimeException decodeFailed) {
      // Best-effort observation — never wedge the caller on a header we could not parse — but the
      // failure must be visible: a Dijkstra header this node itself adopted (or forged) whose
      // leios_announcement we cannot decode means the RB is silently never registered, so bean's
      // OWN
      // committee seats can never vote on its announced EB within the [announce+3, announce+7]
      // window (the exact WP14 gap this class exists to close) — with zero trace it ever happened.
      warnUnregistered(hash, slot, decodeFailed);
      return false;
    }
  }

  /**
   * Decode a {@code [header_body, body_signature]} item and register its field-11 announcement, if
   * it carries one. Throws on a malformed header; every caller reports that rather than swallowing
   * it, because a silently unregistered announcer is exactly the failure this class exists to make
   * visible.
   */
  private static void register(
      LeiosProducerService svc, long slot, byte[] hash, byte[] headerCbor) {
    Optional<byte[]> announcedEb = announcedEbOfHeader(headerCbor);
    if (announcedEb.isEmpty()) {
      return; // a plain (non-announcing) RB
    }
    svc.onRbAnnouncement(hash, slot, announcedEb.get());
  }

  /**
   * The EB a {@code [header_body, body_signature]} item announces, or empty for a plain RB. Throws
   * on a malformed header.
   */
  private static Optional<byte[]> announcedEbOfHeader(byte[] headerCbor) {
    PraosHeader header = PraosHeader.decode(headerCbor);
    Optional<byte[]> announcement = header.leiosAnnouncement();
    if (announcement.isEmpty()) {
      return Optional.empty();
    }
    // leios_announcement = [announced_eb(hash32), announced_eb_size(uint32)].
    CborReader ann = new CborReader(MemorySegment.ofArray(announcement.get()));
    ann.readArrayHeader();
    return Optional.of(CborSegments.bytes(ann.readByteString()));
  }

  /**
   * BF-6: the EB a stored whole block ({@code [eraIdx, eraBlock]}, what the adoption path sees)
   * announces, or empty for a non-Dijkstra or non-announcing block — the same decode the adoption
   * observation registers from. Throws on a malformed block.
   */
  static Optional<byte[]> announcedEb(byte[] rawBlock) {
    BlockView view = BlockView.decodeHeaderOnly(rawBlock);
    if (!view.isDijkstra()) {
      return Optional.empty();
    }
    return announcedEbOfHeader(view.headerCbor());
  }

  /** An announcement we could not decode is never silently dropped — see {@link #observe}. */
  private static void warnUnregistered(byte[] hash, long slot, RuntimeException cause) {
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "⚠️ Leios announcement observation failed for RB %s (slot %d) — this RB will NOT be"
                + " registered as an announcer, so no committee seat (including bean's own) can be"
                + " credited with voting on whatever EB it announced. Cause: %s",
            shortHex(hash), slot, cause));
  }

  /** The first 12 hex chars of a hash — enough to correlate a log line with other diagnostics. */
  private static String shortHex(byte[] hash) {
    String h = java.util.HexFormat.of().formatHex(hash);
    return h.substring(0, Math.min(12, h.length()));
  }
}
