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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.Optional;

/**
 * Belt-and-braces self-heal on the trusted deep-re-anchor seam (RCA option 3 in {@code
 * lode/research/storage/utxo-reorg-view-corruption.md}). A {@link
 * ChainDbReorgExecutor.DeepReanchorGuard} that, when a {@code allowDeepRollback} re-anchor rolls
 * the chain back to an ancestor <b>below the settled UTxO overlay's flushed frontier</b>,
 * re-derives the live UTxO from the local chain store — the automatic, in-node equivalent of the
 * genesis resync that is the only recovery today.
 *
 * <p><b>Why the plain rollback is not enough.</b> The production leios UTxO sink ({@link
 * MultiForkUtxoSink}) settles the volatile window's prefix into the {@link SnapshotUtxoLsm}
 * overlay's on-disk runs at its fold cadence; a rollback ({@code sink.rollbackTo}) only truncates
 * the volatile {@code LedgerHandle} layers — it can never <em>value-undo</em> a write already
 * folded into the settled runs (ADR-0023: "a rollback drops layers, never a value-undo"). That is
 * safe only while a block is folded no earlier than it is {@code ≥ maxHistory} deep in the
 * <em>committed</em> chain. The trusted-seed deep re-anchor ({@link
 * MultiPeerFollower#reAnchorToTrustedPeer}) deliberately rolls back below {@code k} to converge
 * onto the seed's authoritative chain — and, because the overlay's fold frontier can race
 * <em>ahead</em> of the chain store's durable tip on an orphaned/un-committed fork, that rollback
 * target can sit below the overlay's flushed frontier. The orphaned fork's folded creates/spends
 * then remain permanently baked into the settled runs and a funded UTxO silently reads {@code 0} —
 * until a genesis resync wipes the runs (the observed live signature, 2026-07-21/22).
 *
 * <p><b>Why re-deriving from the local store is sound.</b> {@link
 * com.zw3rk.bean.storage.ChainDb}'s rollback never rolls the durable {@link
 * com.zw3rk.bean.storage.ImmutableDb} below its settled tip (a re-anchor can at most clear the
 * whole volatile fragment back to the settled tip — {@code ChainDb.rollbackToLocked}). So after a
 * <em>SWITCHED</em> deep re-anchor the local chain store holds the canonical chain up to the new
 * tip, and re-folding it into the UTxO reproduces exactly the state a genesis resync would — at
 * disk speed, with no network re-follow.
 *
 * <p><b>Reuse, not reinvention.</b> The two steps are the startup re-derive primitives, unchanged:
 * {@link SnapshotUtxoLsm#reset} (truncate the overlay runs + return the query view to the base —
 * the same call the {@code FullNodeMain} resume reconciliation makes on a divergent checkpoint)
 * then {@link SettledSinkReplay#rebuild} (fold the local chain from the base forward through the
 * same core follow sink the boot fast-restart uses). Feeding the core sink re-derives <em>only</em>
 * the UTxO: every other stateful sink (the σ {@code LedgerStateTracker}, governance) skips a block
 * at or before its current point, and it stays at the re-anchor's new tip, so the deep-rollback's
 * own σ/gov handling is untouched. The UTxO sink is reset to the base first so its per-point
 * idempotency guard lets the re-fold advance it forward again.
 *
 * <p><b>Idempotent + narrowly triggered.</b> {@link #rederiveIfBelowFrontier} is a no-op unless the
 * rollback target is strictly below the flushed frontier captured before the rollback — a normal
 * in-window reorg (whose ancestor is at or above the frontier) is fully repaired by the volatile
 * truncate and never pays the re-fold. The re-fold cost is bounded (base → tip on local disk) and
 * the event is rare (a {@code >k} re-anchor onto a trusted seed).
 *
 * <p><b>Threading.</b> Invoked from {@link ChainDbReorgExecutor} immediately after the {@code
 * synchronized} {@link ReorgCoordinator#reorg} on the same follow thread (under the follower's
 * selection monitor), so no concurrent selection/reorg races it; each step it calls ({@code
 * sink.rollbackTo}, {@code overlay.reset}, and each {@code sink.applyBlock} inside {@link
 * SettledSinkReplay}) is individually {@code synchronized} on its own sink, exactly as the follow
 * path's own apply/rollback are. Lock-free N2C query readers may observe the transiently-rebuilding
 * view during the (bounded) re-fold — an availability blip, strictly better than the permanent
 * corruption it repairs.
 */
public final class DeepReanchorRederive implements ChainDbReorgExecutor.DeepReanchorGuard {

  private static final System.Logger LOG = System.getLogger(DeepReanchorRederive.class.getName());

  /** The live query view + settled overlay whose runs carry the (corruptible) folded state. */
  private final SnapshotUtxoLsm overlay;

  /**
   * The UTxO sink to reset to {@code base} before the re-fold, so its per-point idempotency guard
   * lets {@link SettledSinkReplay} advance it forward again (the production {@link
   * MultiForkUtxoSink}; typed as {@link BlockSink} — only {@link BlockSink#rollbackTo} is needed).
   */
  private final BlockSink utxoSink;

  /** The reset applied to the UTxO sink; defaults to {@link BlockSink#rollbackTo}. */
  private final java.util.function.Consumer<LedgerPoint> utxoReset;

  /**
   * The core follow sink to re-fold the local chain through (the pre-observer composed sink the
   * boot {@link SettledSinkReplay} uses). Includes {@link #utxoSink}; the other stateful sinks skip
   * their already-applied blocks, so only the reset UTxO re-derives.
   */
  private final BlockSink coreSink;

  private final ChainDb chainDb;

  /**
   * The snapshot/genesis anchor the overlay extends — where the re-derive resets to and folds from.
   */
  private final LedgerPoint base;
  private final BlockSink orderingSink;

  /**
   * F5: opened around the re-fold, which reapplies the adopted chain. The Leios certificate gate
   * does not act on verdicts inside it, as upstream's {@code ReapplyVal} skips the certificate
   * check: the σ tracker sits at the tip, past the committees of the re-folded CertRBs. A no-op by
   * default (no Leios fold sink). It returns the action that closes the scope.
   */
  private volatile java.util.function.Supplier<Runnable> reapplyScope = () -> () -> {};

  public DeepReanchorRederive(
      SnapshotUtxoLsm overlay,
      BlockSink utxoSink,
      BlockSink coreSink,
      ChainDb chainDb,
      LedgerPoint base) {
    this(
        overlay, utxoSink, utxoSink == null ? null : utxoSink::rollbackTo, coreSink, chainDb, base);
  }

  /** As above with an explicit UTxO-sink reset (the Leios sink keeps its certificate evidence). */
  public DeepReanchorRederive(
      SnapshotUtxoLsm overlay,
      BlockSink utxoSink,
      java.util.function.Consumer<LedgerPoint> utxoReset,
      BlockSink coreSink,
      ChainDb chainDb,
      LedgerPoint base) {
    this(overlay, utxoSink, utxoReset, coreSink, chainDb, base, null);
  }

  /**
   * As above, with the adoption coordinator whose ordering lock is held across the whole re-derive
   * (ZD10 review): it keeps {@code adoptLocal}'s and every reorg's sink apply from interleaving
   * with the rebuild's feed. It does NOT stop {@code ForgeLoop} appending to the chain store (that
   * needs only the chainDb monitor), so the shortfall check compares against the tip read before
   * the rebuild, not the live tip. Null (any other sink, a test) takes no lock.
   */
  public DeepReanchorRederive(
      SnapshotUtxoLsm overlay,
      BlockSink utxoSink,
      java.util.function.Consumer<LedgerPoint> utxoReset,
      BlockSink coreSink,
      ChainDb chainDb,
      LedgerPoint base,
      BlockSink orderingSink) {
    this.orderingSink = orderingSink;
    this.overlay = overlay;
    this.utxoSink = utxoSink;
    this.utxoReset = utxoReset;
    this.coreSink = coreSink;
    this.chainDb = chainDb;
    this.base = base;
  }

  /** F5: the scope the re-fold runs in ({@link #reapplyScope}); {@code null} keeps the no-op. */
  void setReapplyScope(java.util.function.Supplier<Runnable> scope) {
    if (scope != null) {
      this.reapplyScope = scope;
    }
  }

  /**
   * The ordering lock for the re-derive: the coordinator's adoption lock (the one {@code
   * adoptLocal} and every reorg's sink phase take) or a no-op. Lock order (E21): this monitor, then
   * the adoption lock, then the chainDb monitor briefly. The adoption lock is never held while
   * calling here: the reorg's scope closes before the executor calls the guard, and nothing that
   * holds the adoption lock takes this monitor, so there is no cycle.
   */
  private BlockSink.AdoptionScope ordering() {
    return orderingSink instanceof AdoptionSinkCoordinator c
        ? c.orderingLock()
        : BlockSink.AdoptionScope.NONE;
  }

  @Override
  public long settledFrontierSlot() {
    return overlay == null ? Long.MIN_VALUE : overlay.highestFlushedSlot();
  }

  @Override
  public synchronized boolean rederiveIfBelowFrontier(LedgerPoint ancestor, long frontierBefore) {
    if (overlay == null
        || utxoSink == null
        || coreSink == null
        || chainDb == null
        || base == null) {
      return false; // not the off-heap LSM path — the corruption class cannot arise
    }
    if (ancestor == null || ancestor.slot() >= frontierBefore) {
      // The rollback stayed at or above the settled frontier — the volatile truncate already
      // repaired the live view; nothing was baked into the settled runs that needs undoing.
      return false;
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "↻ [deep-reanchor] rollback target slot %d is BELOW the settled UTxO frontier slot %d —"
                + " the"
                + " volatile truncate cannot value-undo the folded runs; re-deriving the live UTxO"
                + " from"
                + " the local chain store (base slot %d → tip), the in-node equivalent of a"
                + " genesis"
                + " resync (RCA utxo-reorg-view-corruption option 3)",
            ancestor.slot(), frontierBefore, base.slot()));
    // Reset the UTxO to the base (both the sink's volatile window and the overlay's settled runs),
    // then re-fold the canonical local chain forward. Reuses the startup re-derive primitives
    // verbatim; feeding the core sink advances only the reset UTxO (the σ/gov trackers, left at the
    // re-anchor's new tip, skip every re-delivered block by their own per-point idempotency guard).
    // ZD59: the chain pruner's floor is the overlay's durable resume point, NOT this base (a floor
    // at the base would keep every block since the snapshot forever and defeat history
    // truncation). A fold from the base therefore needs (base, resume] and a pruned store no
    // longer holds it. Detect that BEFORE truncating anything and fail loudly instead of folding a
    // gapped suffix onto the base (a silently wrong UTxO). Same sole call path as the shortfall
    // below: a trusted deep re-anchor under the settled frontier, never a boot.
    // ZD10 review: hold the adoption lock from the gap check through the shortfall check, so a
    // concurrent adoptLocal/reorg sink apply cannot interleave with the rebuild's feed.
    try (BlockSink.AdoptionScope ordered = ordering()) {
      Optional<String> gap = baseGap(chainDb, base);
      if (gap.isPresent()) {
        LOG.log(
            System.Logger.Level.ERROR,
            "✗ [deep-reanchor] cannot re-derive the live UTxO: "
                + gap.get()
                + " — a resync from the snapshot is needed (ZD59)");
        NodeFatal.fail(
            Thread.currentThread().getName() + " (deep re-anchor re-derive)",
            new IllegalStateException("deep re-anchor re-derive impossible: " + gap.get()));
        return false;
      }
      // ZD10 review: the tip the rebuild targets, read under the lock BEFORE the rebuild. The lock
      // does not stop ForgeLoop appending to the chain store (only adoptLocal's sink apply waits
      // for it), so a later live tip may be a forged block the sinks have not applied yet; that is
      // a canonical extension its own adoptLocal applies after the lock, not a shortfall.
      Optional<LedgerPoint> target =
          chainDb.tip().map(t -> new LedgerPoint(t.slotNo(), t.hash()));
      utxoReset.accept(base); // drop the multi-fork UTxO sink's volatile window back to the base
      overlay.reset(base); // truncate the settled overlay runs + return the query view to the base
      long folded;
      Runnable endReapply = reapplyScope.get();
      try {
        // The rebuild runs under this method's ordering lock (re-entrant) and through the boot
        // repair: no repair fires here because utxoReset put the sink at the base, and the
        // shortfall check below still guards a walk that stops early.
        folded = SettledSinkReplay.rebuild(chainDb, coreSink, base);
      } finally {
        endReapply.run();
      }
      Optional<String> shortfall = foldShortfall(coreSink, target);
      if (shortfall.isPresent()) {
        // SettledSinkReplay degrades to a partial fold (it stops at the first block that fails to
        // re-fold and returns normally), and the runs were already truncated above: the live UTxO
        // now ends short of the chain. Say so, and do not report a heal that did not happen.
        LOG.log(
            System.Logger.Level.ERROR,
            String.format(
                "✗ [deep-reanchor] PARTIAL re-derive: folded %d local block(s) but %s — the live"
                    + " UTxO"
                    + " is missing the tail of the canonical chain; a resync from the snapshot is"
                    + " needed to restore it",
                folded, shortfall.get()));
        // ZD10: node-fatal (exit 70), as upstream's LedgerDB that cannot replay to the tip. A node,
        // and above all a producer, must not keep running on a UTxO known to end short of its
        // chain:
        // it forges invalid blocks and diverges silently. The runs were already truncated above, so
        // there is no state to fall back to; the restart resumes from the on-disk state and the
        // ERROR above names the resync. Reached ONLY from a trusted deep re-anchor whose target is
        // below the settled frontier (MultiPeerFollower.reAnchorToTrustedPeer, the sole
        // allowDeepRollback caller, then the `ancestor.slot() < frontierBefore` guard above) and
        // only when the replay stopped short — never on a normal boot or an in-window reorg.
        // Unarmed
        // (a test JVM, a tool) NodeFatal.fail only logs and returns.
        NodeFatal.fail(
            Thread.currentThread().getName() + " (deep re-anchor re-derive)",
            new IllegalStateException(
                "deep re-anchor re-derive left the live UTxO short of the chain: "
                    + shortfall.get()));
        return false;
      }
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "✓ [deep-reanchor] re-derived the live UTxO from %d local block(s) — the funded"
                  + " outputs"
                  + " the"
                  + " orphaned fold had dropped are restored on the canonical chain",
              folded));
      return true;
    }
  }

  /**
   * Why a fold from {@code base} cannot be complete because the local chain store no longer holds
   * the blocks right above it (history truncation pruned them), or empty when it can (ZD59). The
   * oldest retained block must either sit at or below the base, or have the base as its parent; for
   * a genesis base the store must still hold block 0. An empty store or an undecodable header
   * cannot be judged and is not reported.
   */
  static Optional<String> baseGap(ChainDb chainDb, LedgerPoint base) {
    Optional<StoredBlock> first;
    try {
      first = chainDb.next(null);
    } catch (RuntimeException unreadable) {
      LOG.log(
          System.Logger.Level.WARNING,
          "[deep-reanchor] pruned-prefix check skipped: the chain store's first block is"
              + " unreadable ("
              + unreadable
              + "); relying on the post-fold shortfall check (ZD59)");
      return Optional.empty();
    }
    if (first.isEmpty()) {
      return Optional.empty();
    }
    boolean genesisBase = base.slot() == 0L && java.util.Arrays.equals(base.hash(), new byte[32]);
    if (genesisBase) {
      return chainDb.holdsGenesis()
          ? Optional.empty()
          : Optional.of(
              "the chain store is front-pruned (oldest retained block "
                  + first.get().blockNo()
                  + ") and the fold would start at genesis");
    }
    if (first.get().slotNo() <= base.slot()) {
      return Optional.empty();
    }
    byte[] parent;
    try {
      parent =
          com.zw3rk.bean.network.protocols.chainsync.BlockHeader.decode(first.get().header())
              .prevHash();
    } catch (RuntimeException undecodable) {
      // Not fatal, deliberately: a stored header of an era or shape BlockHeader cannot decode is
      // possible on a healthy store, and the gap check is advisory in that case. A truncated fold
      // is still caught afterwards by foldShortfall (exit 70). But never silent: say that the
      // check was skipped and why.
      LOG.log(
          System.Logger.Level.WARNING,
          "[deep-reanchor] pruned-prefix check skipped: the oldest retained block's header (slot "
              + first.get().slotNo()
              + ") does not decode ("
              + undecodable
              + "); relying on the post-fold shortfall check (ZD59)");
      return Optional.empty();
    }
    if (parent == null || parent.length == 0 || java.util.Arrays.equals(parent, base.hash())) {
      // An empty parent names no block (origin / unknown), so adjacency cannot be judged.
      return Optional.empty();
    }
    return Optional.of(
        String.format(
            "the oldest retained block (slot %d) does not extend the fold base (slot %d): the"
                + " blocks between them were pruned",
            first.get().slotNo(), base.slot()));
  }

  /**
   * Why the re-derive did not reach the chain store tip, or empty when it did (or when the sink
   * reports no applied point, so completeness cannot be judged). The replay swallows a per-block
   * fold failure and returns the count so far, so only the sink's applied point against the store
   * tip tells a complete fold from a truncated one.
   */
  static Optional<String> foldShortfall(BlockSink sink, ChainDb chainDb) {
    return foldShortfall(
        sink, chainDb.tip().map(t -> new LedgerPoint(t.slotNo(), t.hash())));
  }

  /** As above, against the tip the rebuild targeted rather than the (possibly later) live tip. */
  static Optional<String> foldShortfall(BlockSink sink, Optional<LedgerPoint> tip) {
    Optional<LedgerPoint> applied = sink.appliedPoint();
    if (applied.isEmpty() || tip.isEmpty()) {
      return Optional.empty();
    }
    if (applied.get().slot() == tip.get().slot()) {
      // Same slot: it must be the same block. A slot-only check passed a sink that folded a
      // different (orphaned) block at the tip's slot (ZD10).
      if (java.util.Arrays.equals(applied.get().hash(), tip.get().hash())) {
        return Optional.empty();
      }
      return Optional.of(
          String.format(
              "the sink ended at slot %d on a different block than the chain tip (%s vs %s)",
              applied.get().slot(),
              java.util.HexFormat.of().formatHex(applied.get().hash()),
              java.util.HexFormat.of().formatHex(tip.get().hash())));
    }
    if (applied.get().slot() > tip.get().slot()) {
      return Optional.empty();
    }
    return Optional.of(
        String.format(
            "the sink stopped at slot %d, below the chain tip slot %d",
            applied.get().slot(), tip.get().slot()));
  }
}
