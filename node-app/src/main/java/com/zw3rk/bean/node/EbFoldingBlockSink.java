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

import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongFunction;

/**
 * The <b>certification-gated EB fold</b> seam for Linear Leios (WP7 — supersedes the B3.4b
 * fold-at-announce rule). Upstream applies an announced Endorser Block's transactions to the ledger
 * <b>only when the direct-child CertRB is applied</b>: the closure is resolved from the local
 * store, applied WITHOUT validation onto the parent state, and only then the (empty-bodied) cert
 * block itself ({@code Forker.hs:707-718} / Dijkstra {@code Leios.hs:84-168} at the pins). An EB
 * that is never certified NEVER reaches the ledger — its txs may reappear in later RB bodies
 * instead. A cert block whose closure is locally missing must <b>park</b>, never apply-as-empty
 * (upstream bug #2114, fixed at the pin).
 *
 * <p>This decorator therefore inspects every adopted Dijkstra block's 12-field header:
 *
 * <ul>
 *   <li><b>announcing</b> RB ({@code leios_announcement} present): its announce slot is registered
 *       (keyed by the RB's header hash), and the block applies <b>body-only</b> — the announced
 *       EB's txs are NOT folded. (The pre-WP7 rule folded them at this very block, certified or
 *       not — a UTxO/CertState divergence against every node applying the upstream rule.)
 *   <li><b>certifying</b> RB ({@code leios_certified = true}): the PARENT's announce slot is
 *       resolved (the registry, else the pluggable parent-header fallback over the ChainDb), the
 *       closure is resolved via {@code ebTxsForSlot(parentAnnounceSlot)} — waiting up to the
 *       configured bound for the WP4 proactive pull to land it — and the delegate's 3-arg apply
 *       folds <b>closure THEN the (empty-bodied) cert block</b> in one undo frame. A closure that
 *       never arrives {@link MissingClosurePolicy#PARK_THROW parks} (throws — the adoption path
 *       retries, mirroring upstream's VolatileDB parking) or, on the settled-history replay path,
 *       {@link MissingClosurePolicy#LOUD_SKIP} logs a divergence banner and applies body-only
 *       (a boot replay cannot park; the operator must refold with a complete sidecar).
 *   <li>anything else (plain RB, Conway, undecodable): plain body-only apply.
 * </ul>
 *
 * <p>All other {@link BlockSink} operations pass straight through. The announcement registry is
 * concurrent + pruned by slot age so a long-running node stays bounded; a rollback needs no
 * registry surgery (entries are keyed by header hash — a rolled-back announcer is simply never
 * named as a parent again).
 */
public final class EbFoldingBlockSink implements BlockSink {

  /** What to do when a cert block's closure cannot be resolved (see the class doc). */
  public enum MissingClosurePolicy {
    /** Throw (park): the adoption path retries once the closure lands — the LIVE follow rule. */
    PARK_THROW,
    /** Log a loud divergence banner and apply body-only — the settled-history REPLAY fallback. */
    LOUD_SKIP
  }

  /** How long a registered announcer is retained (slots) before pruning. */
  private static final long ANNOUNCER_RETENTION_SLOTS = 4_320;

  /** Poll interval while waiting for a cert block's closure to land (the WP4 pull). */
  private static final long CLOSURE_POLL_MILLIS = 200;

  private final BlockSink delegate;
  private final LongFunction<Optional<List<byte[]>>> ebTxsForSlot;
  private final Function<byte[], Optional<Long>> parentAnnounceSlotFallback;
  private final long closureWaitMillis;
  private final MissingClosurePolicy missingClosurePolicy;

  /** Announcing-RB header hash (hex) → its announce slot, from adopted 12-field headers. */
  private final Map<String, Long> announcers = new ConcurrentHashMap<>();

  /**
   * @param delegate the underlying sink (its 3-arg {@code applyBlock} folds closure + block)
   * @param ebTxsForSlot resolves an announce slot to the retained EB tx closure, if held
   * @param parentAnnounceSlotFallback resolves a parent header hash to its announce slot when the
   *     in-memory registry misses (e.g. a resume right at a cert block) — typically a ChainDb
   *     header lookup; {@code null} ⇒ registry-only
   * @param closureWaitMillis how long a cert block waits for its closure before the policy applies
   * @param missingClosurePolicy park (live) vs loud-skip (replay) on a missing closure
   */
  public EbFoldingBlockSink(
      BlockSink delegate,
      LongFunction<Optional<List<byte[]>>> ebTxsForSlot,
      Function<byte[], Optional<Long>> parentAnnounceSlotFallback,
      long closureWaitMillis,
      MissingClosurePolicy missingClosurePolicy) {
    this.delegate = delegate;
    this.ebTxsForSlot = ebTxsForSlot;
    this.parentAnnounceSlotFallback = parentAnnounceSlotFallback;
    this.closureWaitMillis = closureWaitMillis;
    this.missingClosurePolicy = missingClosurePolicy;
  }

  /** Registry-only, no-wait, parking decorator — the unit-test / simple-composition form. */
  public EbFoldingBlockSink(
      BlockSink delegate, LongFunction<Optional<List<byte[]>>> ebTxsForSlot) {
    this(delegate, ebTxsForSlot, null, 0, MissingClosurePolicy.PARK_THROW);
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    LeiosHeaderFacts facts = leiosHeaderFacts(rawBlock);
    if (facts != null && facts.announcesEb()) {
      // Register the announcer — the ONLY thing an announcing RB contributes here. Its EB's txs
      // are applied later, iff a direct child certifies them (the upstream rule).
      announcers.put(HexFormat.of().formatHex(point.hash()), point.slot());
      pruneAnnouncers(point.slot());
    }
    if (facts != null && facts.certified()) {
      Long parentAnnounceSlot = resolveParentAnnounceSlot(facts.prevHash());
      if (parentAnnounceSlot == null) {
        onMissingClosure(
            point,
            rawBlock,
            "cert block "
                + shortHex(point.hash())
                + " (slot "
                + point.slot()
                + ") has no known announcing parent "
                + shortHex(facts.prevHash()));
        return;
      }
      List<byte[]> closure = awaitClosure(parentAnnounceSlot);
      if (closure == null) {
        onMissingClosure(
            point,
            rawBlock,
            "cert block "
                + shortHex(point.hash())
                + " (slot "
                + point.slot()
                + ") closure for announce slot "
                + parentAnnounceSlot
                + " not held");
        return;
      }
      // Closure THEN the (empty-bodied) cert block, one undo frame — the delegate's 3-arg apply.
      delegate.applyBlock(point, rawBlock, closure);
      return;
    }
    delegate.applyBlock(point, rawBlock); // announcing/plain/non-Dijkstra: body-only, always
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    delegate.applyBlock(point, rawBlock, endorserBlockTxBodies); // pre-resolved — pass through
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

  /** The parent's announce slot: the in-memory registry, else the ChainDb-header fallback. */
  private Long resolveParentAnnounceSlot(byte[] prevHash) {
    if (prevHash == null) {
      return null; // a genesis-successor cert block cannot certify anything
    }
    Long fromRegistry = announcers.get(HexFormat.of().formatHex(prevHash));
    if (fromRegistry != null) {
      return fromRegistry;
    }
    if (parentAnnounceSlotFallback != null) {
      return parentAnnounceSlotFallback.apply(prevHash).orElse(null);
    }
    return null;
  }

  /** Wait (bounded) for the closure — the WP4 pull lands it on a dedicated connection. */
  private List<byte[]> awaitClosure(long announceSlot) {
    long deadline = System.nanoTime() + closureWaitMillis * 1_000_000L;
    while (true) {
      Optional<List<byte[]>> held = ebTxsForSlot.apply(announceSlot);
      if (held.isPresent() && !held.get().isEmpty()) {
        return held.get();
      }
      if (System.nanoTime() >= deadline) {
        return null;
      }
      try {
        Thread.sleep(CLOSURE_POLL_MILLIS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return null;
      }
    }
  }

  /** Apply the missing-closure policy: park (throw) live, loud body-only skip on replay. */
  private void onMissingClosure(LedgerPoint point, byte[] rawBlock, String what) {
    if (missingClosurePolicy == MissingClosurePolicy.PARK_THROW) {
      // Never apply-as-empty (upstream bug #2114): park — the adoption path retries this block
      // once the closure lands (the WP4 pull runs on its own connection).
      throw new IllegalStateException("Leios cert-block PARKED: " + what);
    }
    System.err.printf(
        "⚠️ LEIOS DIVERGENCE (replay): %s — applying BODY-ONLY; the local state may not match the"
            + " canonical ledger for this EB. A clean refold with a complete eb-txs sidecar is"
            + " required to converge.%n",
        what);
    delegate.applyBlock(point, rawBlock);
  }

  /** The Leios-relevant header facts of an adopted block, or {@code null} when not applicable. */
  private record LeiosHeaderFacts(boolean announcesEb, boolean certified, byte[] prevHash) {}

  private static LeiosHeaderFacts leiosHeaderFacts(byte[] rawBlock) {
    try {
      BlockView view = BlockView.decode(rawBlock);
      if (!view.isDijkstra()) {
        return null; // only Dijkstra headers carry Leios fields
      }
      PraosHeader header = PraosHeader.decode(view.headerCbor());
      return new LeiosHeaderFacts(
          header.leiosAnnouncement().isPresent(),
          header.leiosCertified(),
          header.prevHash().orElse(null));
    } catch (RuntimeException undecodable) {
      return null; // never wedge the fold on a header we cannot parse — body-only apply
    }
  }

  private void pruneAnnouncers(long nowSlot) {
    announcers.values().removeIf(slot -> nowSlot - slot > ANNOUNCER_RETENTION_SLOTS);
  }

  private static String shortHex(byte[] b) {
    if (b == null) {
      return "null";
    }
    String h = HexFormat.of().formatHex(b);
    return h.substring(0, Math.min(12, h.length()));
  }
}
