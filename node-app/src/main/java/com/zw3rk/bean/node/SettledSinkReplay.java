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
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.StorageException;
import java.util.Arrays;
import java.util.Optional;

/**
 * Boot-time <b>fast restart</b> for the snapshot path: replay the LOCAL settled chain into the live
 * follow sink at disk speed, so a restarted producer advances its UTxO + σ from the on-disk {@link
 * ChainDb} rather than network-re-following the whole post-snapshot residue
 * (lode/research/consensus/fast-restart-rca.md).
 *
 * <p><b>Why this exists.</b> On a snapshot-bootstrapped node with a live ledger tracker, {@link
 * OverlayResumePolicy} <em>fresh-folds</em> the UTxO from the snapshot (#157: the σ / delegation /
 * reward state is snapshot-seeded and NOT persisted, so resuming the UTxO overlay ahead of it would
 * desync σ and false-reject canonical blocks — the #149 wedge). The fresh fold is correct, but
 * {@code FullNodeMain} then let the network follow re-fetch every block in {@code [snapshot, tip]}:
 * {@code NodeFollower}'s resume never starts ahead of the sink, so with the sink reset to the
 * snapshot it {@code findIntersect}s at the snapshot and pulls the whole residue over the wire at
 * ~23 slots/s — ~28 minutes every restart (live: the mainnet producer, 2026-07-20). Yet that
 * residue is <b>already on local disk</b>: {@code ChainDb}'s settler drains every block {@code > k}
 * deep into the {@link com.zw3rk.bean.storage.ImmutableDb}, so {@code [snapshot+1, tip−k]} is
 * a contiguous, durable, reorg-immune chain (the settled tip the {@code #78} nonce checkpoint keys
 * off).
 *
 * <p><b>What it does.</b> Before the follow starts, fold that local chain through the composed
 * follow sink — the snapshot-path analog of {@link FromGenesisCertStateReplay} (#117, which does
 * the same for the from-genesis {@code LedgerStateTracker}). It is:
 *
 * <ul>
 *   <li><b>fold-only</b> — the local blocks are already settled / validated, so no re-validation
 *       (no witness / phase-1 / header checks): just the state fold the follow would perform;
 *   <li><b>idempotent per point</b> — each stateful sink skips a block at or before its current
 *       point ({@code SnapshotUtxoLsm}, {@code LedgerStateTracker}), so blocks at or below the
 *       snapshot are no-ops and the follow re-applying the volatile tail does no double-fold;
 *   <li><b>UTxO + σ in lockstep</b> — feeding the ONE composed core state sink advances the UTxO
 *       overlay and the σ tracker together, in chain order, byte-identically to the network fold —
 *       so the #157 invariant (the UTxO is never ahead of σ) holds by construction;
 *   <li><b>memory-bounded</b> — the UTxO sink auto-flushes settled layers into its runs and the
 *       tracker journal is capped at {@code k}, so an ~10^3–10^5-block replay stays flat.
 * </ul>
 *
 * <p>After the replay the sink's applied point is the chain-store tip, so {@code NodeFollower}'s
 * resume returns that tip and the follow fetches only blocks above it — never re-fetching what is
 * already on local disk.
 *
 * <p><b>Scope — and the volatile window (fast-restart RCA part 2).</b> It runs at boot, before the
 * follow, and walks the WHOLE local chain store ({@code next(null)} → {@code atNumber(n+1)}, which
 * spans the settled {@link com.zw3rk.bean.storage.ImmutableDb} <em>and</em> the volatile
 * fragment). So how far it advances the sink depends on what the chain store holds:
 *
 * <ul>
 *   <li>With the {@code ChainDb} volatile-fragment sidecar (production — {@code
 *       db/<net>/volatile-fragment}), the ≤{@code k} volatile window is reloaded from disk on open,
 *       so the store is the full {@code [snapshot, tip]} chain and this replay advances the sink to
 *       the <b>volatile (pre-restart) tip</b>. The follow then re-fetches only blocks minted during
 *       downtime — the last-{@code k} window is no longer network-re-followed (RCA part 2 eliminates
 *       the ~36-min mainnet restart cost that {@code #18} left in the volatile window).
 *   <li>Without a sidecar (or when the reload discarded a stale one) the volatile fragment is empty,
 *       so the store is the settled {@code [snapshot, tip−k]} residue and this advances the sink to
 *       the settled tip; the follow re-fetches the last-{@code k} volatile tail from the network
 *       (the {@code #18} behaviour — still no re-follow of the settled residue).
 * </ul>
 *
 * A fresh snapshot boot with no prior chain folds nothing; the network follow (or the opt-in {@code
 * TurboResidueBoot} bulk-fetch, for a genuinely non-local residue) then fetches the residue over the
 * wire as before. This never edits or depends on the {@code node/sync/} turbo path.
 */
public final class SettledSinkReplay {

  private static final System.Logger LOG = System.getLogger(SettledSinkReplay.class.getName());

  /** Emit a progress line every this many folded blocks (a mainnet residue is ~10^3–10^4 blocks). */
  private static final long PROGRESS_EVERY = 20_000L;

  private SettledSinkReplay() {}

  /**
   * Fold every locally-stored block strictly above {@code resumeFrom} (in chain order) through
   * {@code sink}, advancing the live UTxO + σ from the local {@link ChainDb} to the chain-store tip.
   * Returns the number of blocks folded (0 when there is nothing above {@code resumeFrom} to replay
   * — a fresh snapshot boot, or an already-caught-up / pure-relay sink).
   *
   * <p>Iterates by contiguous block number across the settled + volatile stores ({@link
   * ChainDb#next} then {@link ChainDb#atNumber}), one read per block — a pure read of the trusted
   * local store; the live follow has not started, so no concurrent writer touches the sink. Blocks
   * up to and including {@code resumeFrom} in chain order are skipped without decoding them (an
   * older snapshot's residue below the current base is not re-folded); see {@link #aboveResume} for
   * the one block at {@code resumeFrom}'s slot that is folded.
   *
   * @param chainDb the durable chain store (settled {@link com.zw3rk.bean.storage.ImmutableDb}
   *     + the — at boot, empty — volatile fragment)
   * @param sink the composed core follow sink (UTxO → governance → enactors → σ tracker); MUST be
   *     the pre-observer sink so a historical-block replay emits no forge-adoption / announcement
   *     side effects
   * @param resumeFrom the sink's current applied point — the snapshot the #157 fresh-fold reset to
   */
  public static long rebuild(ChainDb chainDb, BlockSink sink, LedgerPoint resumeFrom) {
    return rebuild(chainDb, sink, resumeFrom, SyncTimers.OFF);
  }

  /**
   * As above, bracketed for {@code timers} (fast-sync plan W0, {@code -Dcardano.bean.sync.timers}):
   * the end of the replay prints the per-phase summary. This serial driver decodes inside the
   * sinks, so its lines have no {@code decode} phase. The fold is the same with timers on or off.
   */
  public static long rebuild(
      ChainDb chainDb, BlockSink sink, LedgerPoint resumeFrom, SyncTimers timers) {
    java.util.Objects.requireNonNull(timers, "timers (use SyncTimers.OFF)");
    if (chainDb == null || sink == null || resumeFrom == null) {
      return 0L;
    }
    long total = chainDb.size();
    if (total == 0) {
      return 0L; // a fresh snapshot boot with no prior settled chain; the follow fetches the residue
    }
    long t0 = System.nanoTime();
    long folded = 0L;
    timers.replayStarted();
    try {
      folded = replay(chainDb, sink, resumeFrom, total);
      return folded;
    } finally {
      timers.replayEnded();
      logSummary("serial", folded, System.nanoTime() - t0);
    }
  }

  /**
   * The one always-on line a fast-restart replay prints when it ends (restart-cost measurement:
   * the "&gt;400 s leader gap" deploy rule has to be sized to this). Operators read it with
   * {@code grep '\[replay-summary\]' <node log>}; with {@code -Dcardano.bean.sync.timers=true}
   * the per-phase split and the heap peak follow in the {@code [sync-timers] replay total} line.
   */
  static String summaryLine(String driver, long blocks, long wallNanos) {
    double seconds = wallNanos / 1e9;
    return String.format(
        java.util.Locale.ROOT,
        "[replay-summary] driver=%s blocks=%d wall=%.1fs blocks/s=%.1f",
        driver,
        blocks,
        seconds,
        seconds > 0 ? blocks / seconds : 0.0);
  }

  static void logSummary(String driver, long blocks, long wallNanos) {
    LOG.log(System.Logger.Level.INFO, summaryLine(driver, blocks, wallNanos));
  }

  private static long replay(ChainDb chainDb, BlockSink sink, LedgerPoint resumeFrom, long total) {
    long folded = 0L;
    boolean announced = false;
    // next(null) yields the oldest block we hold (the settled store first), then we walk forward by
    // contiguous block number to the chain-store tip. This is called at BOOT, before the follow. With
    // the volatile-fragment sidecar reloaded (RCA part 2) the store is the full [snapshot+1, tip]
    // chain, so this advances the sink to the VOLATILE tip and the follow re-fetches only downtime
    // blocks; without it the store is the settled [snapshot+1, tip−k] residue (the settled tip the
    // #78 nonce checkpoint keys off) and the follow re-follows the last-k tail. Either way we fold
    // exactly what is on local disk — never re-fetching it from the network.
    Optional<StoredBlock> cursor = readOrStop(() -> chainDb.next(null), -1L);
    if (refusesGenesisSuffix(chainDb, resumeFrom, cursor)) {
      return 0L;
    }
    // Restart-wedge repair (live 2026-12-01): roll a jumped-ahead sink back before the walk.
    // The caller holds the adoption ordering lock across this whole replay, so no forge can
    // interleave a second jump between the rollback and the window fold.
    Optional<LedgerPoint> preRepair = sink.appliedPoint();
    boolean repaired = repairJumpedSink(sink, resumeFrom);
    boolean metResume = false; // the walk has passed resumeFrom itself
    while (cursor.isPresent()) {
      StoredBlock b = cursor.get();
      boolean above = aboveResume(b, resumeFrom, metResume);
      metResume = metResume || isResumePoint(b, resumeFrom);
      if (above) {
        if (!announced) {
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "↻ fast-restart: replaying the local settled chain [slot %d → tip] into the live"
                      + " UTxO/σ (up to %d block(s) on disk) — no network re-follow of the settled"
                      + " residue (#157 fresh-fold, from disk)",
                  resumeFrom.slot(), total));
          announced = true;
        }
        try {
          // b.body() is the bare cardanoBlock arm — the exact bytes the follow feeds applyBlock,
          // which decodes it and folds Conway (+ Dijkstra) txs; the sink's per-point idempotency
          // guard makes an at-or-below-current block a no-op.
          sink.applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
          folded++;
          if (folded % PROGRESS_EVERY == 0) {
            LOG.log(
                System.Logger.Level.INFO,
                String.format(
                    "↻ fast-restart: replayed %d local settled block(s) (at slot %d)…",
                    folded, b.slotNo()));
          }
        } catch (RuntimeException applyFailed) {
          // A settled block failed to re-fold — never wedge the boot. Stop here; the sink is left at
          // the last good point (the composite sink rolls the failed block back), and the network
          // follow resumes FORWARD from there — still far ahead of the snapshot, degrading to the
          // prior network re-follow only for the residual tail.
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "⚠ fast-restart: local replay stopped at slot %d after %d block(s) — the follow"
                      + " resumes forward from here: %s",
                  b.slotNo(), folded, applyFailed));
          break;
        }
      }
      final long next = b.blockNo() + 1;
      cursor = readOrStop(() -> chainDb.atNumber(next), next);
    }
    // A repaired walk that stopped below its pre-repair point made things worse: fail closed
    // instead of serving a silently wrong ledger (the follow would resume forward from there).
    failShortfallIfBelow(sink, preRepair, repaired);
    if (folded > 0) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "✓ fast-restart: advanced the live UTxO/σ by %d local settled block(s) to slot %s —"
                  + " the follow resumes at the tip, fetching only the volatile tail",
              folded,
              sink.appliedPoint().map(p -> Long.toString(p.slot())).orElse("<tip>")));
    }
    return folded;
  }

  /**
   * Restart-wedge repair (live 2026-12-01): a fold that lands above {@code resumeFrom} BEFORE the
   * boot replay runs — the producer forging on the settled tip while the CertState/η rebuild is
   * still going — jumps the sink's applied point past the window this walk re-applies. Every
   * window block then sits at or below the sink's point, so the per-point idempotency guard skips
   * all of them and records no ancestor checkpoints; the multi-peer ledger gate then holds every
   * peer fork at the settled tip for ever ({@code HELD_UNJUDGED}, "REFUSING adoption") while the
   * forge gate refuses to extend a behind chain — a permanent wedge. Roll the sink back to {@code
   * resumeFrom} and let the walk fold the window forward instead: the blocks are all on local disk,
   * so the walk ends at the same POINT — and now with the window's diffs and checkpoints, which
   * the skip path was missing (its end state was the checkpoint plus the forge diff only).
   * Best effort:
   * a sink that cannot honour the rollback keeps the old skip behaviour rather than wedging the
   * boot. Callers hold the adoption ordering lock across the repair and the walk (see {@link
   * SnapshotBoot}), so a live forge cannot interleave a second jump between the rollback and the
   * window fold; without the lock the repair would only narrow the race.
   *
   * <p>Package-visible: {@link ParallelSettledReplay} applies the same guard.
   *
   * @return whether a rollback was needed and attempted — even when the rollback itself threw
   *     (a sink like {@code NonceFoldSink} rolls the ledger back before its monitor refuses, so the
   *     walk still re-folds from the resume point and converges). The walk must then verify it got
   *     back past the pre-repair point; see {@link #failShortfallIfBelow}.
   */
  static boolean repairJumpedSink(BlockSink sink, LedgerPoint resumeFrom) {
    Optional<LedgerPoint> applied = sink.appliedPoint();
    if (applied.isEmpty() || applied.get().slot() < resumeFrom.slot()) {
      return false; // the sink is below the resume point: the walk folds forward as usual
    }
    if (applied.get().slot() == resumeFrom.slot()
        && Arrays.equals(applied.get().hash(), resumeFrom.hash())) {
      return false; // the sink is exactly at the resume point: nothing to repair
    }
    // At a higher slot — or the same slot with a different hash (a sibling the forge settled on
    // while the CertState rebuild was still going): roll back so the window re-folds below.
    try {
      sink.rollbackTo(resumeFrom);
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "↻ fast-restart: the live sink jumped ahead to slot %d before the replay (a pre-replay"
                  + " fold) — rolled it back to the resume point at slot %d and re-folding the"
                  + " window forward so the ancestor checkpoints exist",
              applied.get().slot(), resumeFrom.slot()));
      return true;
    } catch (RuntimeException repairFailed) {
      // The rollback threw, but the sink may already be rolled back (NonceFoldSink rolls its
      // delegate first and only then refuses): the walk below re-folds from the resume point
      // either way and converges, and the shortfall check still guards a walk that stops early.
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠ fast-restart: rolling the jumped-ahead sink (slot %d) back to the resume point"
                  + " at slot %d threw — the walk still re-folds from the resume point: %s",
              applied.get().slot(), resumeFrom.slot(), repairFailed));
      return true;
    }
  }

  /**
   * Fail closed when a repair made things worse: the walk stopped (an apply threw mid-window) with
   * the sink below the point it held before the rollback. The follow would otherwise resume
   * forward from there, silently missing the window's diffs — the same silent corruption the
   * repair exists to prevent. Mirrors {@link DeepReanchorRederive}'s shortfall handling: loud log
   * plus {@link com.zw3rk.bean.network.mux.NodeFatal}, so the supervisor restarts into a fresh
   * replay instead of serving a wrong ledger. A walk that never repaired keeps its graceful
   * stop-and-resume-forward degradation (no repair, nothing to be worse than).
   */
  static void failShortfallIfBelow(
      BlockSink sink, Optional<LedgerPoint> preRepair, boolean repaired) {
    if (!repaired || preRepair.isEmpty()) {
      return;
    }
    Optional<LedgerPoint> post = sink.appliedPoint();
    // Below the pre-repair point — or stuck at its slot with a different hash (a same-slot
    // sibling the walk never got past): the window did not re-fold. A completed walk always ends
    // above the pre-repair slot, so the hash arm adds no false positives.
    if (post.isEmpty()
        || post.get().slot() < preRepair.get().slot()
        || (post.get().slot() == preRepair.get().slot()
            && !Arrays.equals(post.get().hash(), preRepair.get().hash()))) {
      LOG.log(
          System.Logger.Level.ERROR,
          String.format(
              "✗ fast-restart: the repaired replay stopped with the sink at slot %s, below its"
                  + " pre-repair point at slot %d — the window did not re-fold and the ledger"
                  + " would serve a silently wrong UTxO. Failing closed so the supervisor"
                  + " restarts into a fresh replay.",
              post.map(p -> Long.toString(p.slot())).orElse("<empty>"),
              preRepair.get().slot()));
      com.zw3rk.bean.network.mux.NodeFatal.fail(
          "fast-restart replay",
          new IllegalStateException(
              "repaired replay shortfall: sink at slot "
                  + post.map(p -> Long.toString(p.slot())).orElse("<empty>")
                  + ", pre-repair point at slot "
                  + preRepair.get().slot()));
    }
  }

  /**
   * ZD66 — whether a replay must be refused because it would fold a front-pruned suffix onto the
   * genesis seed. A {@code RESET_TO_GENESIS} repair resets the overlay to the all-zero genesis point
   * and replays the local store; on a retention-pruned store (oldest retained block is not block 0,
   * {@link ChainDb#holdsGenesis()} false) every retained block sits above the seed by slot, so the
   * suffix would be applied onto the empty genesis UTxO and serve a silently corrupt set. Same rule
   * as the CertState replay (STO25-1) and the η checkpointer: refuse, warn, leave the seed. A real
   * snapshot/checkpoint resume point is never the genesis seed, so is unaffected.
   *
   * <p>Package-private: {@link ParallelSettledReplay} applies the same guard.
   */
  static boolean refusesGenesisSuffix(
      ChainDb chainDb, LedgerPoint resumeFrom, Optional<StoredBlock> first) {
    boolean seedIsGenesis =
        resumeFrom.slot() == 0L && Arrays.equals(resumeFrom.hash(), new byte[32]);
    if (!seedIsGenesis || first.isEmpty()) {
      return false;
    }
    if (first.get().blockNo() == 0L && chainDb.holdsGenesis()) {
      return false;
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "⚠ fast-restart: refusing to replay a front-pruned local chain onto the genesis UTxO"
                + " (oldest retained block %d, holdsGenesis=%s) — the suffix would be folded onto"
                + " an empty seed and serve a corrupt UTxO; the overlay stays at genesis",
            first.get().blockNo(), chainDb.holdsGenesis()));
    return true;
  }

  /**
   * Whether {@code b}, met while walking the store in chain order, lies strictly above {@code
   * resumeFrom}. {@code metResume} says the walk has already passed {@code resumeFrom} itself.
   *
   * <p>A higher slot is above. So is any block after {@code resumeFrom} in the store, even at the
   * same slot: a Byron epoch-boundary block and the main block after it share one slot (the (EBB,
   * main) transition alone may reuse it, ouroboros-consensus
   * Byron/Ledger/HeaderValidation.hs:48-52), and the chain rule folds that main block as the
   * transition after the boundary block (cardano-ledger a8202cd7f3
   * eras/byron/chain/executable-spec/src/Byron/Spec/Chain/STS/Rule/Chain.hs:137-167; the same at
   * cardano-ledger-conway-1.22.1.0). A slot test alone dropped it when resuming from the EBB. A
   * resume point the store does not hold (an unstored snapshot base, origin) is never met, and
   * blocks at or below its slot stay skipped as before.
   *
   * <p>Package-private: {@link ParallelSettledReplay} applies the same filter.
   */
  static boolean aboveResume(StoredBlock b, LedgerPoint resumeFrom, boolean metResume) {
    return metResume || b.slotNo() > resumeFrom.slot();
  }

  /** Whether {@code b} is {@code resumeFrom} itself: the same slot and header hash. */
  static boolean isResumePoint(StoredBlock b, LedgerPoint resumeFrom) {
    return b.slotNo() == resumeFrom.slot() && Arrays.equals(b.hash(), resumeFrom.hash());
  }

  /**
   * Read one block from the local chain store, treating a {@link StorageException} as "the local
   * chain ends here" rather than letting it abort the boot (S-IMM-CRC).
   *
   * <p>Since the settled store verifies a record's content against the identity it is indexed under
   * ({@code ImmutableDb.SettledContentVerifier}), a media-decay bit flip now <em>refuses</em> the
   * read instead of handing the rotted bytes to {@code applyBlock} — which is the whole point: that
   * is how a corrupt {@code TxOut} used to enter the live UTxO, reach a run, and become spendable.
   * But a refusal must not wedge the node: this replay is a disk-speed shortcut, and its documented
   * degradation is exactly "stop here, the follow resumes forward from the last good point". So a
   * refusal is logged loudly and ends the replay, the same way an apply failure already does; the
   * network then supplies the block the disk can no longer vouch for.
   *
   * <p>Package-private: {@link ParallelSettledReplay} walks the same store the same way and takes
   * the same decision, so there is one implementation of it, not two.
   */
  static Optional<StoredBlock> readOrStop(
      java.util.function.Supplier<Optional<StoredBlock>> read, long blockNo) {
    try {
      return read.get();
    } catch (StorageException refused) {
      // The refusal names the block's hash and slot and the reason (WS77): bytes that no longer
      // match their identity (media decay, a torn write), or a block an earlier build stored that
      // this build's decoder refuses (WS75-REVIEW F6).
      LOG.log(
          System.Logger.Level.ERROR,
          String.format(
              "⚠ fast-restart: the local chain store REFUSED block %s. The replay stops here;"
                  + " re-sync this store to clear it: %s",
              blockNo < 0 ? "<first>" : Long.toString(blockNo), refused.getMessage()));
      return Optional.empty();
    }
  }
}
