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

import com.zw3rk.bean.consensus.GenesisVrfReplay;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.forge.BlockProducer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * The {@link EpochNonceView} (and producer {@link BlockProducer.FollowEpochNonce}) for the
 * <b>single-peer from-genesis producer</b> path with <em>no Mithril snapshot</em> — e.g. the
 * magic-164 Leios testnet (#119).
 *
 * <p><b>The bug it fixes.</b> Without a snapshot there is no {@link HeaderMonitor}, so the
 * from-genesis producer used to forge with the genesis <em>neutral</em> nonce (and {@link
 * SeedEpochNonceView} fed the same neutral η to the leadership schedule). But the network's real
 * epoch-N η is the accumulated Praos chain nonce — η₀ (the initial nonce) evolved each epoch from
 * the blocks' VRF outputs — which is <b>not</b> neutral past epoch 0. A block whose VRF proof is
 * computed over the wrong η is rejected by the network, so a from-genesis bean could never get a
 * block <em>adopted</em>. This engine reconstructs the real η from the followed chain.
 *
 * <p><b>How.</b> It wraps the proven from-genesis nonce engine {@link GenesisVrfReplay} — seeded at
 * η₀ and folding each block's VRF output through the exact ouroboros-consensus rule (epoch tick →
 * contribution fold → candidate freeze, era-aware 3k/f vs 4k/f window) — driven <em>fold-only</em>
 * ({@link GenesisVrfReplay#advanceTrusted}; the local store's blocks are already validated). It is
 * both:
 *
 * <ul>
 *   <li>a {@link BlockSink} added to the live follow sink, so the nonce stays current with every
 *       followed (and self-forged) block; and
 *   <li>rebuilt on boot from the durable local chain ({@link #rebuild}) — because the durable UTxO
 *       overlay makes the live follow <em>resume from the tip</em>, so a from-genesis node must
 *       re-fold the historical VRF contributions the resuming follow would miss (the nonce twin of
 *       #117's {@link FromGenesisCertStateReplay}).
 * </ul>
 *
 * <p><b>Reorg handling — rollback-correct (#198).</b> The fold keeps a bounded undo-log (one step
 * per applied block) and {@link #rollbackTo} restores the state as of the rollback point — exactly
 * the {@link PeerHeaderValidator} contract — so the {@code ReorgCoordinator}'s rollback + winning
 * branch re-apply reproduces the canonical chain's η. An earlier revision made {@code rollbackTo} a
 * forward-only no-op, reasoning that the η forged with was frozen deeper than any reorg — but the
 * <em>still-evolving candidate</em> a reorg perturbs <b>becomes the next epoch's η when it
 * freezes</b>: a reorg inside the candidate window (before the ⌈4k/f⌉ freeze slot) left the losing
 * branch's VRF contributions folded forever while the idempotency guard dropped the winning
 * branch's blocks at slots ≤ the losing tip. That corrupted the live magic-164 producer's η₁₇ (14
 * in-window reorgs, 63 forged-then-orphaned own blocks) — every epoch-17 VRF proof was invalid
 * against the network's η and all 187 post-boundary forges were orphaned. A rollback deeper than
 * the undo-log (only the operator-trusted deep re-anchor, LF-2) falls back to a full refold of the
 * already-switched local chain. A re-delivered block at or before the last folded slot with no
 * intervening rollback is still skipped (idempotency), so catch-up→live overlap never double-folds.
 *
 * <p>Thread-safe by a single monitor: the follow thread folds ({@link #applyBlock}); the producer
 * and schedule-emitter threads read η. Low contention (one fold per block, one read per slot).
 */
public final class FromGenesisEpochNonce implements EpochNonceView, BlockSink {

  private static final System.Logger LOG =
      System.getLogger(FromGenesisEpochNonce.class.getName());

  private final GenesisVrfReplay replay; // the proven η-fold engine, seeded at η₀
  private final LongSupplier tipSlot; // the live chain-tip absolute slot (< 0 ⇒ no block yet)
  private long lastFoldedSlot = Long.MIN_VALUE; // idempotency guard (re-delivery)
  private long foldedBlocks = 0L;

  /**
   * One undo step per applied block (#198): the fold state <em>before</em> the block, so {@link
   * #rollbackTo} can restore exactly the state at a reorg's common ancestor. Bounded by {@link
   * #maxHistory} — reorgs are ≤ k <b>blocks</b> deep (the {@code ChainDb.switchToFork} bound), so
   * 2k+16 steps is ample; each step is a handful of references (PraosNonces is immutable/shared).
   */
  private record Step(long slot, GenesisVrfReplay.State prev, long prevLastFoldedSlot) {}

  private final java.util.ArrayDeque<Step> steps = new java.util.ArrayDeque<>();
  private final int maxHistory;

  /**
   * The local chain store, captured by {@link #rebuild} — the deep-rollback fallback (#198): a
   * rollback below the undo-log's floor (only the operator-trusted LF-2 re-anchor exceeds k) refolds
   * the whole (already-switched) chain from here. Null until rebuild; then a too-deep rollback goes
   * loud and the η is served unchanged (never silently corrupted).
   */
  private ChainDb chainDbForRefold;

  /**
   * @param initialNonce η₀ — the chain's initial nonce, {@code Blake2b256(shelley-genesis bytes)}
   *     ({@code TPraosVrf.initialNonce}); seeds the epoch-0 nonce.
   * @param epochs the from-genesis epoch schedule ({@code EpochSchedule.fromGenesis}) — also the
   *     slot↔epoch mapping handed to the underlying replay
   * @param securityParam k (from the shelley genesis)
   * @param activeSlotCoeff f (from the shelley genesis) — together with k fixes the {@code 4k/f}
   *     freeze window
   * @param tipSlot the live chain-tip absolute slot; a value {@code < 0} means no block yet
   */
  public FromGenesisEpochNonce(
      byte[] initialNonce,
      EpochSchedule epochs,
      long securityParam,
      double activeSlotCoeff,
      LongSupplier tipSlot) {
    this.replay = new GenesisVrfReplay(initialNonce, epochs, securityParam, activeSlotCoeff);
    this.tipSlot = tipSlot;
    // Undo depth: reorgs are bounded by k BLOCKS (ChainDb.switchToFork); 2k+16 steps is ample and
    // tiny (each step shares the immutable PraosNonces). #198.
    this.maxHistory = (int) Math.min(Integer.MAX_VALUE, 2 * securityParam + 16);
    this.initialState = replay.state(); // the η₀ seed — the deep-rollback refold's reset point
    // P4a: an immutable η₀ snapshot taken BEFORE any fold, so the settled-checkpoint builder can
    // fold the settled chain from genesis without disturbing (or racing) this engine's own cursor.
    this.genesisNonces = replay.nonces();
  }

  /** The η₀-seeded fold state captured at construction (the refold fallback's reset point). */
  private final GenesisVrfReplay.State initialState;

  /** η₀ as a full {@link com.zw3rk.bean.ledger.conway.PraosNonces}, captured pre-fold. */
  private final com.zw3rk.bean.ledger.conway.PraosNonces genesisNonces;

  /**
   * The chain's genesis Praos nonce state (η₀ in every slot), captured at construction and never
   * mutated. P4a: the seed the settled-checkpoint fold starts from — {@link #praosNonces()} is the
   * state at the engine's <em>current</em> fold cursor, which is not a point any checkpoint can
   * name.
   */
  public com.zw3rk.bean.ledger.conway.PraosNonces genesisNonces() {
    return genesisNonces;
  }

  /** The producer's η source view of this engine — {@code forEpoch} with the same contract. */
  public BlockProducer.FollowEpochNonce followSource() {
    return this::forEpoch;
  }

  // ---- BlockSink (stays current with the live follow) -----------------------------------------

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    // Idempotency: the follow can re-deliver an already-folded block (catch-up→live overlap, batch
    // re-fetch). Re-folding would double-count its VRF contribution into the evolving/candidate
    // nonce. Skip anything at or before the last folded slot — it was folded on first delivery.
    if (point.slot() <= lastFoldedSlot) {
      return;
    }
    try {
      // Decode via BlockView — the SAME decoder #117's CertState replay uses, proven on these exact
      // ChainDb blocks. It (a) strips the BlockFetch tag-24 wrapper that FETCHED blocks are stored
      // with (bean's own FORGED blocks are stored bare; SegwitBlock.decode handled only the bare
      // form, so on magic-164 ~every fetched Dijkstra block threw "malformed era block"), and (b)
      // parses the Dijkstra arm-8 ranking block. Crucially BlockView's header reader is LENIENT —
      // it
      // reads header_body fields positionally without asserting exactly 10 — so it tolerates a
      // Leios
      // EB-ANNOUNCING RB whose header_body appends announcement fields after the standard 10 (the
      // strict consensus PraosHeader.decode rejects those as TPraos-15; that left ~9% of magic-164
      // blocks unfolded). The nonce only needs the certified VRF output (field 5) + slot +
      // prev-hash,
      // all at fixed positions, so fold from the already-decoded header.
      BlockView block = BlockView.decode(rawBlock);
      if (!block.isParsed()) {
        // A recognised-but-not-parsed era (Byron..Babbage). A Dijkstra/Conway-from-genesis chain
        // (magic-164) never hits this; a multi-era from-genesis chain with a pre-Conway prefix
        // would
        // need the TPraos path (GenesisVrfReplay's genesis-sync domain). Skip without advancing.
        return;
      }
      BlockHeader h = block.header();
      // #198: capture the pre-apply state so a reorg's rollbackTo can restore it exactly (the
      // PeerHeaderValidator undo-log pattern), then fold.
      GenesisVrfReplay.State prev = replay.state();
      long prevLastFolded = lastFoldedSlot;
      replay.advanceTrustedPraos(block.eraIndex(), h.slot(), h.prevHash(), h.vrfOutput());
      steps.addLast(new Step(point.slot(), prev, prevLastFolded));
      while (steps.size() > maxHistory) {
        steps.removeFirst(); // drop the oldest; reorgs never roll back past k blocks
      }
      lastFoldedSlot = point.slot();
      foldedBlocks++;
    } catch (RuntimeException e) {
      // A trusted, already-followed block should always decode/fold; a failure here would silently
      // skew the nonce, so make it loud. Do not advance lastFoldedSlot (the follow may re-deliver).
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠ from-genesis η: could not fold block at slot %d into the nonce chain: %s",
              point.slot(), e));
    }
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    // #198 rollback-correct: restore the fold to the state as of the rollback point (the reorg's
    // common ancestor) by unwinding the undo-log, exactly like PeerHeaderValidator.rollbackTo — the
    // ReorgCoordinator then re-applies the winning branch, whose blocks (including any at slots ≤
    // the losing tip) fold because lastFoldedSlot rewinds with the state. Without this, a reorg
    // inside the candidate window corrupted the NEXT epoch's η (the live leios ep17 0/187-adopted
    // incident): losing contributions stayed folded, overlapping-slot winners were guard-skipped.
    long target = point.slot();
    if (lastFoldedSlot <= target) {
      return; // at/behind the rollback point already — nothing folded above it
    }
    while (!steps.isEmpty() && steps.peekLast().slot() > target) {
      Step s = steps.removeLast();
      replay.restore(s.prev());
      lastFoldedSlot = s.prevLastFoldedSlot();
    }
    if (lastFoldedSlot > target) {
      // Rollback deeper than the undo-log (only the operator-trusted LF-2 deep re-anchor exceeds
      // k). The ChainDb has already switched to the winning chain, so a full refold of the local
      // store reproduces the canonical state; without a store reference (pre-rebuild), go loud —
      // never serve a silently-corrupt η.
      if (chainDbForRefold != null) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠ from-genesis η: rollback to slot %d exceeds the undo-log floor (last folded"
                    + " %d) — refolding the full local chain (#198)",
                target, lastFoldedSlot));
        refoldFromStore();
      } else {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠ from-genesis η: rollback to slot %d exceeds the undo-log floor (last folded"
                    + " %d) and no chain store is wired — η may be stale until the next rebuild"
                    + " (#198)",
                target, lastFoldedSlot));
      }
    }
  }

  /** Reset to the η₀ seed and refold the whole (already-switched) local chain (#198). */
  private void refoldFromStore() {
    replay.restore(initialState);
    lastFoldedSlot = Long.MIN_VALUE;
    foldedBlocks = 0L;
    steps.clear();
    Optional<StoredBlock> cursor = chainDbForRefold.next(null);
    while (cursor.isPresent()) {
      StoredBlock b = cursor.get();
      applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
      cursor = chainDbForRefold.atNumber(b.blockNo() + 1);
    }
  }

  /** A passive observer imposes no resume constraint — the UTxO overlay owns the follow point. */
  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return Optional.empty();
  }

  /**
   * Rebuild the nonce chain from the durable local store (oldest → tip), folding every block.
   *
   * <p>The from-genesis twin of {@link FromGenesisCertStateReplay#rebuild}: the durable UTxO
   * overlay makes the live follow resume from the tip, so without this the engine would start at η₀
   * and only fold the resume tail — yielding a wrong epoch nonce (missing all historical
   * contributions). A no-op on a true cold boot (empty store): the live follow then folds forward
   * from origin.
   *
   * @return the number of blocks folded
   */
  public synchronized long rebuild(ChainDb chainDb) {
    this.chainDbForRefold = chainDb; // #198: the deep-rollback refold fallback's store
    long total = chainDb.size();
    if (total == 0) {
      return 0L;
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "↻ from-genesis: rebuilding the Praos epoch nonce η from the local chain (%d"
                + " block(s))…",
            total));
    Optional<StoredBlock> cursor = chainDb.next(null);
    while (cursor.isPresent()) {
      StoredBlock b = cursor.get();
      applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
      cursor = chainDb.atNumber(b.blockNo() + 1);
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "✓ from-genesis: epoch nonce η rebuilt from %d block(s) — epoch %d η=%s",
            foldedBlocks, replay.currentEpoch(), describe(forEpoch(replay.currentEpoch()))));
    return foldedBlocks;
  }

  private static String describe(byte[] eta) {
    if (eta == null) {
      return "(unreached)";
    }
    return eta.length == 0 ? "neutral" : java.util.HexFormat.of().formatHex(eta);
  }

  // ---- EpochNonceView (the producer's + emitter's η source) -----------------------------------

  @Override
  public synchronized long currentEpoch() {
    // The epoch the fold has reached. On a from-genesis chain the genesis epoch (0) and η₀ are
    // known
    // from the start, so this is a real epoch immediately — never Long.MIN_VALUE.
    return replay.currentEpoch();
  }

  @Override
  public synchronized byte[] forEpoch(long epoch) {
    long cur = replay.currentEpoch();
    // The epoch the fold's last block sits in: its η is live.
    if (epoch == cur) {
      return replay.epochNonce().value();
    }
    // #137: the wall-clock epoch the PRODUCER evaluates is frequently one ahead of the last folded
    // block's epoch — the "boundary window": bean has crossed into epoch cur+1 (in wall-clock time,
    // or after a restart's re-catch-up) but has not yet folded a block that lands in it, because
    // blocks are sparse (f=0.05 on magic-164). The epoch-(cur+1) η is ALREADY FINAL in that window:
    // its candidate froze ⌈4k/f⌉ slots before the boundary. The old code returned null for cur+1,
    // so
    // EVERY early-epoch leader slot was force-vetoed with no_eta (the dominant 75.9% led-slot
    // outcome
    // on the live magic-164 producer) — even though the emitter already builds that epoch's
    // schedule
    // from nextEpochNonce(). Serve the frozen next-epoch η here too so the producer can forge those
    // slots, gating on the freeze exactly as the emitter does (LeadershipScheduleEmitter's
    // #110/#111 next-epoch gate) so a not-yet-stable candidate is never forged with.
    if (epoch == cur + 1 && replay.nextEpochNonceFrozen()) {
      return replay.nextEpochNonce().value();
    }
    // A further-future or already-passed epoch: unknowable from the fold ⇒ null (the producer skips
    // the slot rather than forge a stale/undefined-η block — better a missed slot than a reject).
    return null;
  }

  @Override
  public synchronized byte[] nextEpochNonce() {
    return replay.nextEpochNonce().value();
  }

  /**
   * The full {@link com.zw3rk.bean.ledger.conway.PraosNonces} the fold has reached (epoch /
   * evolving / candidate / lab / lastEpochBlock) at the current tip. This is the seed the
   * multi-peer follow needs to stand up its per-peer header validators from-genesis (there is no
   * snapshot to load them from): the SAME trusted nonce state the producer forges over, so the
   * validators accept exactly the chain the producer builds on. Snapshot on a synchronized read —
   * the follow thread keeps folding, so callers must use the returned immutable record, not
   * re-query mid-decision.
   */
  public synchronized com.zw3rk.bean.ledger.conway.PraosNonces praosNonces() {
    return replay.nonces();
  }

  @Override
  public long networkTipSlot() {
    long slot = tipSlot.getAsLong();
    return slot < 0 ? Long.MIN_VALUE : slot;
  }
}
