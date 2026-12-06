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
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.consensus.GenesisVrfReplay;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.BlockProducer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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

  private static final System.Logger LOG = System.getLogger(FromGenesisEpochNonce.class.getName());

  private final GenesisVrfReplay replay; // the proven η-fold engine, seeded at η₀
  private final LongSupplier tipSlot; // the live chain-tip absolute slot (< 0 ⇒ no block yet)
  private long lastFoldedSlot = Long.MIN_VALUE; // idempotency guard (re-delivery)
  private long foldedBlocks = 0L;
  private final EpochSchedule epochs;

  /**
   * Adopted slots whose VRF contribution was not folded, mapped to that block's stability window.
   * {@link #UNKNOWN_STABILITY_WINDOW} means the bytes had no era word: the hole vetoes. A decoded
   * era word keeps that era's window even when the rest of the block does not parse.
   *
   * <p>K-ETASWALLOW: slots of adopted blocks whose VRF contribution is NOT in the fold — a fold
   * that threw, or a post-Byron era the fold cannot read. A hole in epoch e leaves η for epochs ≤ e
   * exact (they froze from earlier blocks) but taints every η after e, so {@link #forEpoch} refuses
   * those until a store refold closes the hole. Kept rather than thrown: this sink sits inside the
   * all-or-nothing {@code CompositeBlockSink}, and a deterministic fold failure that rejected the
   * block would wedge adoption on every re-delivery (and fail the boot rebuild).
   */
  private final TreeMap<Long, Long> holes = new TreeMap<>();

  /**
   * ZD158: the hash of the block recorded as the hole at each slot, so a re-delivery of THAT block
   * is skipped silently while a different block at the same slot is still a CON-16 divergence.
   * Holes recorded without a block (front-prune, refused read) have no entry: any block at such a
   * slot is skipped as before.
   */
  private final TreeMap<Long, byte[]> holeHashes = new TreeMap<>();

  /** No era word. {@link #holeVetoes} treats the hole as tainting rather than assuming Conway. */
  private static final long UNKNOWN_STABILITY_WINDOW = -1L;

  /** A hole was recorded on the live path; the next live block retries a store refold once. */
  private boolean healPending = false;

  /**
   * #198b: refold η from the local canonical chain at every epoch rollover, and forge with THAT.
   * Default on; {@code -Dcardano.bean.eta.boundaryReconcile=false} opts out.
   */
  public static final String BOUNDARY_RECONCILE_PROPERTY = "cardano.bean.eta.boundaryReconcile";

  /**
   * P3-B: run the epoch-boundary store reconciliation on a background thread instead of the
   * block-adoption thread. Default on; {@code
   * -Dcardano.bean.fromgenesis.boundaryReconcileAsync=false} restores the synchronous behaviour.
   */
  public static final String BOUNDARY_RECONCILE_ASYNC_PROPERTY =
      "cardano.bean.fromgenesis.boundaryReconcileAsync";

  /**
   * The shared single-thread daemon worker for background η reconciliations — one at a time,
   * never on a block-adoption thread, never holding any {@link FromGenesisEpochNonce} monitor
   * while scanning the store.
   */
  private static final ExecutorService RECONCILE_EXECUTOR =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "bean-eta-reconcile");
            t.setDaemon(true);
            t.setUncaughtExceptionHandler(NodeFatal.HANDLER);
            return t;
          });

  /** The last epoch whose rollover ran a reconciliation ({@code MIN_VALUE} = none yet). */
  private long lastReconciledEpoch = Long.MIN_VALUE;

  /**
   * The in-flight (or last completed) background reconciliation. Replaced under the monitor on
   * every async submit; {@link #awaitReconcile} waits for the current one.
   */
  private volatile CompletableFuture<Void> lastReconcile =
      CompletableFuture.completedFuture(null);

  /**
   * True while {@link #rebuild} / {@link #refoldFromStore} drive {@link #applyBlock} in bulk. The
   * boundary reconciliation must not fire from inside a refold — it would recurse once per epoch
   * boundary in the chain (O(epochs x chain) at boot, and unbounded recursion during a refold).
   */
  private boolean bulkFolding = false;

  /**
   * One undo step per applied block (#198): the fold state <em>before</em> the block, so {@link
   * #rollbackTo} can restore exactly the state at a reorg's common ancestor. Bounded by {@link
   * #maxHistory} — reorgs are ≤ k <b>blocks</b> deep (the {@code ChainDb.switchToFork} bound), so
   * 2k+16 steps is ample; each step is a handful of references (PraosNonces is immutable/shared).
   */
  private record Step(
      long slot, byte[] blockHash, GenesisVrfReplay.State prev, long prevLastFoldedSlot) {
    Step {
      blockHash = blockHash == null ? null : blockHash.clone();
    }
  }

  /**
   * CON-16: the block hash folded at each slot in the undo window, so the idempotency guard can
   * tell an idempotent re-delivery (same hash) from a conflicting block at an already-folded slot
   * without a rollback (different hash). Bounded exactly like {@link #steps} (pruned together,
   * cleared on refold/rollback past the point).
   */
  private final TreeMap<Long, byte[]> foldedHashes = new TreeMap<>();

  /** CON-16: conflicting blocks seen at already-folded slots without a rollback (alarm count). */
  private long divergentBlocks;

  /** CON-16: how many conflicting same-or-earlier-slot blocks arrived without a rollback. */
  public synchronized long divergentBlocks() {
    return divergentBlocks;
  }

  private final java.util.ArrayDeque<Step> steps = new java.util.ArrayDeque<>();
  private final int maxHistory;

  /**
   * The local chain store, captured by {@link #rebuild} — the deep-rollback fallback (#198): a
   * rollback below the undo-log's floor (only the operator-trusted LF-2 re-anchor exceeds k)
   * refolds the whole (already-switched) chain from here. Null until rebuild; then a too-deep
   * rollback goes loud and the η is served unchanged (never silently corrupted).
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
    this.epochs = epochs;
    this.tipSlot = tipSlot;
    // P3-B: the background verifier rebuilds an identical probe replay from the store, so the
    // seed/params must survive construction.
    this.initialNonceBytes = initialNonce == null ? null : initialNonce.clone();
    this.securityParam = securityParam;
    this.activeSlotCoeff = activeSlotCoeff;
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

  /** P3-B: the η₀ seed + fold params the background verifier rebuilds its probe replay from. */
  private final byte[] initialNonceBytes;

  private final long securityParam;
  private final double activeSlotCoeff;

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
    FromGenesisEpochNonce self = this;
    return new BlockProducer.FollowEpochNonce() {
      @Override
      public byte[] forEpoch(long epoch) {
        return self.forEpoch(epoch);
      }

      @Override
      public boolean isEmptyChainPastHorizon(long slot) {
        return self.isEmptyChainPastHorizon(slot);
      }

      @Override
      public boolean logEmptyChainPastHorizonOncePerEpoch(long slot, long epoch) {
        return self.logEmptyChainPastHorizonOncePerEpoch(slot, epoch);
      }
    };
  }

  /**
   * The ledger-view forecast horizon on an empty chain: {@code ceil(3k/f)} slots after system
   * start. Upstream's forge loop forecasts the ledger view first and exits the slot with {@code
   * TraceNoLedgerView} once the slot is at or past {@code maxFor = addSlots swindow
   * (succWithOrigin tipSlot)} — on an empty chain the tip is {@code Origin}, {@code
   * succWithOrigin Origin = 0}, and {@code swindow = ceil(3k/f)} — so slots {@code [0, N)} forge
   * and slots {@code >= N} refuse.
   */
  public synchronized long forecastHorizon() {
    return replay.tpraosBabbageStabilityWindow();
  }

  /**
   * Whether the fold is still the pristine η₀ seed with nothing adopted — the only state in
   * which the forecast-horizon gate applies. Any folded contribution or recorded hole disables
   * it, and a full unwind back to genesis re-enables it (the gate compares the fold <em>state</em>,
   * not a block counter).
   */
  public synchronized boolean isEmptyChain() {
    return holes.isEmpty() && replay.state().equals(initialState);
  }

  /**
   * Whether {@code slot} is one upstream would refuse on this (empty) chain: still empty and at
   * or past {@link #forecastHorizon()}. Non-empty chains never refuse here (unchanged behaviour).
   */
  public synchronized boolean isEmptyChainPastHorizon(long slot) {
    return isEmptyChain() && slot >= forecastHorizon();
  }

  /** The throttled past-horizon refusal line (pure, so the exact wording is unit-testable). */
  public static String emptyChainPastHorizonMessage(long slot, long horizon) {
    return String.format(
        "⚒️ cannot forge: empty chain past the forecast horizon (slot %d >= ceil(3k/f)=%d after"
            + " system start); arm producers within %d slots of system start",
        slot, horizon, horizon);
  }

  /** The epoch the past-horizon refusal was last logged for ({@code MIN_VALUE} = none yet). */
  private long lastHorizonLogEpoch = Long.MIN_VALUE;

  /**
   * Log the past-horizon refusal once per epoch (not per slot). Returns whether a line was
   * logged.
   */
  public synchronized boolean logEmptyChainPastHorizonOncePerEpoch(long slot, long epoch) {
    if (epoch == lastHorizonLogEpoch) {
      return false;
    }
    lastHorizonLogEpoch = epoch;
    LOG.log(
        System.Logger.Level.WARNING,
        emptyChainPastHorizonMessage(slot, forecastHorizon()));
    return true;
  }

  // ---- BlockSink (stays current with the live follow) -----------------------------------------

  /**
   * CON-16: whether {@code point} needs no fold because it is already folded. A re-delivered block
   * is idempotent only when its hash matches the hash folded at its slot; a conflicting block at an
   * already-folded slot without an intervening {@link #rollbackTo} is a divergence alarm (counted +
   * logged), never folded — folding it would double-count a VRF contribution into the
   * evolving/candidate nonce and corrupt η, while silently ignoring it (the old slot-only guard)
   * hides the conflict.
   *
   * @return true when the block must be skipped (idempotent or divergent)
   */
  private boolean holeBlockMatches(long slot, byte[] hash) {
    byte[] recorded = holeHashes.get(slot);
    return recorded == null || Arrays.equals(recorded, hash);
  }

  private boolean alreadyFolded(LedgerPoint point) {
    if (point.slot() > lastFoldedSlot) {
      return false;
    }
    byte[] known = foldedHashes.get(point.slot());
    if (known != null && Arrays.equals(known, point.hash())) {
      return true; // idempotent re-delivery of the folded block
    }
    if (known == null
        && holes.containsKey(point.slot())
        && holeBlockMatches(point.slot(), point.hash())) {
      // ZD158: a K-ETASWALLOW hole block has no folded hash by construction (it was adopted but
      // never folded), so its re-delivery on a reconnect is not an equivocation. Skip it exactly
      // as before, without the false CON-16 count/alarm; the store refold owns healing the hole.
      // Only the SAME block is exempt: a different block at the hole slot is a real equivocation.
      return true;
    }
    divergentBlocks++;
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "⚠ from-genesis η: conflicting block at already-folded slot %d without a rollback"
                + " — not folded (η keeps the adopted block's contribution); %d divergence(s)"
                + " (CON-16)",
            point.slot(), divergentBlocks));
    return true;
  }

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    // Idempotency: the follow can re-deliver an already-folded block (catch-up→live overlap, batch
    // re-fetch). Re-folding would double-count its VRF contribution into the evolving/candidate
    // nonce. Skip anything already folded — same slot AND same hash (CON-16).
    if (alreadyFolded(point)) {
      return;
    }
    if (healPending && !bulkFolding && chainDbForRefold != null) {
      // K-ETASWALLOW: one heal attempt per new hole, on the next live block — by now the hole's
      // block is committed, and its STORED bytes may fold where the delivered bytes did not.
      healPending = false;
      healFromStore();
      if (alreadyFolded(point)) {
        return; // the refold already folded this block from the store
      }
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
        // A recognised-but-not-parsed era. Byron (arms 0-1) has no VRF and contributes nothing to
        // the Praos nonce, so skipping it is exact. Shelley..Babbage (arms 2-6) DO contribute, and
        // this fold cannot read them (that needs GenesisVrfReplay's TPraos path): a hole, not a
        // silent skip (K-ETASWALLOW). A Dijkstra/Conway-from-genesis chain (magic-164) never hits
        // either.
        if (block.eraIndex() > BYRON_MAIN_ARM) {
          recordHole(
              point.slot(),
              stabilityWindowFor(block.eraIndex()),
              "an unparsed era (cardanoBlock arm " + block.eraIndex() + ")",
              point.hash());
        }
        return;
      }
      BlockHeader h = block.header();
      // #198: capture the pre-apply state so a reorg's rollbackTo can restore it exactly (the
      // PeerHeaderValidator undo-log pattern), then fold.
      GenesisVrfReplay.State prev = replay.state();
      long prevLastFolded = lastFoldedSlot;
      replay.advanceTrustedPraos(block.eraIndex(), h.slot(), h.prevHash(), h.vrfOutput());
      steps.addLast(new Step(point.slot(), point.hash(), prev, prevLastFolded));
      foldedHashes.put(point.slot(), point.hash() == null ? null : point.hash().clone());
      while (steps.size() > maxHistory) {
        Step dropped = steps.removeFirst(); // drop the oldest; reorgs never roll back past k blocks
        foldedHashes.remove(dropped.slot());
      }
      lastFoldedSlot = point.slot();
      foldedBlocks++;
      maybeReconcileAtEpochRollover();
    } catch (RuntimeException e) {
      // A trusted, already-followed block should always decode/fold. It stays adopted, so its
      // missing contribution is recorded as a hole that vetoes the η it taints (K-ETASWALLOW)
      // instead of being logged and forgotten. Do not advance lastFoldedSlot (the follow may
      // re-deliver).
      OptionalInt era = leadingEraWord(rawBlock);
      if (era.isPresent() && era.getAsInt() <= BYRON_MAIN_ARM) {
        // Byron has no Praos VRF. Same posture as an unparsed Byron block: not a hole.
      } else if (era.isPresent()) {
        recordHole(point.slot(), stabilityWindowFor(era.getAsInt()), e.toString(), point.hash());
      } else {
        recordHole(point.slot(), UNKNOWN_STABILITY_WINDOW, e.toString(), point.hash());
      }
    }
  }

  /**
   * The {@code cardanoBlock} era word, when the bytes are an array whose first item is that word.
   * Empty when decode would fail before the era word (no array, or no small tag).
   */
  private static OptionalInt leadingEraWord(byte[] rawBlock) {
    if (rawBlock == null) {
      return OptionalInt.empty();
    }
    try {
      CborReader reader = new CborReader(MemorySegment.ofArray(rawBlock));
      if (reader.peekMajorType() == 6) {
        reader = new CborReader(reader.readCborInCbor());
      }
      reader.readArrayHeader();
      return OptionalInt.of(new StrictCborReader(reader).readSmallTag(255));
    } catch (RuntimeException ignored) {
      return OptionalInt.empty();
    }
  }

  /** Byron's main-block arm; arms at or below it carry no Praos nonce contribution. */
  private static final int BYRON_MAIN_ARM = 1;

  private void recordHole(long slot, long stabilityWindow, String why) {
    recordHole(slot, stabilityWindow, why, null);
  }

  private void recordHole(long slot, long stabilityWindow, String why, byte[] blockHash) {
    boolean isNew = holes.putIfAbsent(slot, stabilityWindow) == null;
    if (isNew && blockHash != null) {
      holeHashes.put(slot, blockHash.clone());
    }
    if (!bulkFolding) {
      healPending = true;
    }
    if (isNew) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠ from-genesis η: block at slot %d (epoch %d) is adopted but NOT folded into the"
                  + " nonce chain (%s). η for epochs after %d is VETOED for forging until a store"
                  + " refold heals it — %d unfolded block(s) (K-ETASWALLOW)",
              slot, epochs.epochOf(slot), why, epochs.epochOf(slot), holes.size()));
    }
  }

  /** Refold the store to close the holes; say whether it worked. */
  private void healFromStore() {
    if (chainDbForRefold == null || !chainDbForRefold.holdsGenesis()) {
      // CON7-3: without the genesis prefix a refold cannot reproduce the canonical state — the
      // refold would clear the front-prune hole, fold a prefix-less chain, and serve a wrong η.
      // Leave the hole (and its forging veto) in place.
      return;
    }
    int before = holes.size();
    refoldFromStore();
    if (holes.isEmpty()) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "✓ from-genesis η: store refold healed %d unfolded block(s) — forging on η resumes"
                  + " (K-ETASWALLOW)",
              before));
    } else {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠ from-genesis η: store refold left %d unfolded block(s) (first at slot %d) — η"
                  + " after epoch %d stays vetoed (K-ETASWALLOW)",
              holes.size(), holes.firstKey(), epochs.epochOf(holes.firstKey())));
    }
  }

  /** The number of adopted blocks whose VRF contribution is missing from η (K-ETASWALLOW). */
  public synchronized int unfoldedBlocks() {
    return holes.size();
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
    holes.tailMap(target, false).clear(); // K-ETASWALLOW: those blocks are rolled away
    holeHashes.tailMap(target, false).clear();
    foldedHashes.tailMap(target, false).clear(); // CON-16: re-apply re-folds (and re-records)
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
    foldedHashes.clear();
    holes.clear(); // re-recorded by the refold if a stored block still cannot fold
    holeHashes.clear();
    boolean outer = bulkFolding;
    bulkFolding = true;
    Optional<StoredBlock> first = Optional.empty();
    try {
      Optional<StoredBlock> cursor = readBlockOrRecordHole(() -> chainDbForRefold.next(null), 0L);
      first = cursor;
      while (cursor.isPresent()) {
        StoredBlock b = cursor.get();
        applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
        final long next = b.blockNo() + 1;
        cursor = readBlockOrRecordHole(() -> chainDbForRefold.atNumber(next), next);
      }
    } finally {
      bulkFolding = outer;
    }
    recordFrontPrunedHole(first, chainDbForRefold);
  }

  /**
   * CON7-3: a store that no longer holds the genesis prefix (snapshot-bootstrapped or pruned)
   * cannot reproduce the canonical nonce — every block before its oldest is an unrecorded VRF
   * contribution. Record the front-prune as a hole so η past it stays vetoed for forging instead of
   * silently serving a prefix-less nonce.
   */
  private void recordFrontPrunedHole(Optional<StoredBlock> first, ChainDb chainDb) {
    if (first.isPresent() && (first.get().blockNo() != 0 || !chainDb.holdsGenesis())) {
      recordHole(
          0L,
          UNKNOWN_STABILITY_WINDOW,
          "front-pruned store starts at block " + first.get().blockNo());
    }
  }

  private Optional<StoredBlock> readBlockOrRecordHole(
      java.util.function.Supplier<Optional<StoredBlock>> read, long blockNo) {
    try {
      return read.get();
    } catch (RuntimeException refused) {
      long holeSlot = lastFoldedSlot < 0 ? 0L : lastFoldedSlot + 1;
      recordHole(
          holeSlot,
          UNKNOWN_STABILITY_WINDOW,
          "settled block " + blockNo + " read refused (" + refused + ")");
      return Optional.empty();
    }
  }

  /**
   * #198b — the epoch-rollover reconciliation.
   *
   * <p>η is the one consensus input where a single silent arithmetic slip costs <b>every</b> block
   * for a whole epoch: the producer's VRF proofs are computed against it, no bean layer validates
   * an incoming header's VRF (the follow-path posture is monitor-only), so a drifted η is invisible
   * locally while the network rejects 100% of our forges. That is not hypothetical — it is the #198
   * epoch-17 wipeout, and it recurred on magic-164 at the 118→119 boundary (0 of 41 forges adopted
   * across epochs 119-121, while the same node followed the canonical chain perfectly and its votes
   * were accepted).
   *
   * <p>The incremental fold is an optimisation; the straight-line fold of the chain bean has
   * actually adopted is the definition. So at each rollover we recompute from the store and forge
   * with that, which makes the whole class of incremental drift self-healing regardless of its
   * mechanism. A divergence is logged loudly with both nonces — that log line is the evidence
   * needed to isolate the remaining incremental bug, which this does NOT pretend to fix.
   *
   * <p>Cost, measured on the live magic-164 producer: 4.0s for 115 424 blocks, once per 6h epoch.
   */
  private void maybeReconcileAtEpochRollover() {
    if (bulkFolding || chainDbForRefold == null || !chainDbForRefold.holdsGenesis()) {
      // CON7-3: reconciling against a front-pruned store would "correct" the live fold toward a
      // prefix-less refold — the wrong canonical state. The rebuild-time hole already vetoes
      // forging; healing and reconciliation stay out until a genesis-holding store is wired.
      return;
    }
    long cur = replay.currentEpoch();
    if (lastReconciledEpoch == Long.MIN_VALUE) {
      lastReconciledEpoch = cur; // first fold after a rebuild — already store-exact
      return;
    }
    if (cur <= lastReconciledEpoch) {
      return;
    }
    lastReconciledEpoch = cur;
    if (!holes.isEmpty()) {
      healFromStore(); // K-ETASWALLOW: a hole is a known drift — heal regardless of the opt-out
      return;
    }
    if (!Boolean.parseBoolean(System.getProperty(BOUNDARY_RECONCILE_PROPERTY, "true"))) {
      return;
    }
    byte[] beforeEta = valueOf(replay.epochNonce());
    byte[] beforeNext = valueOf(replay.nextEpochNonce());
    long beforeFolded = foldedBlocks;
    if (!Boolean.parseBoolean(System.getProperty(BOUNDARY_RECONCILE_ASYNC_PROPERTY, "true"))) {
      long startNanos = System.nanoTime();
      refoldFromStore();
      long millis = (System.nanoTime() - startNanos) / 1_000_000L;
      logSyncReconcileOutcome(cur, beforeEta, beforeNext, beforeFolded, millis);
      return;
    }
    // P3-B: off the block-adoption critical path — the caller holds this monitor; snapshot the
    // comparison inputs and verify on the shared daemon. The store scan below runs WITHOUT this
    // monitor; only a detected divergence re-acquires it to heal.
    ChainDb chainDb = chainDbForRefold;
    CompletableFuture<Void> done = new CompletableFuture<>();
    lastReconcile = done;
    RECONCILE_EXECUTOR.submit(
        () -> runAsyncReconcile(cur, beforeEta, beforeNext, beforeFolded, chainDb, done));
  }

  /**
   * P3-B: the background half of the epoch-boundary reconciliation. Refolds a fresh, local {@link
   * GenesisVrfReplay} from the store — the exact same seed/params and {@link ChainDb} iteration as
   * {@link #refoldFromStore()} — without holding this engine's monitor, then compares the
   * store-derived nonce against the live fold's snapshot. A divergence still in the same epoch
   * heals the live replay via {@link #refoldFromStore()}; an already-advanced epoch (or a match)
   * only logs.
   */
  private void runAsyncReconcile(
      long cur,
      byte[] beforeEta,
      byte[] beforeNext,
      long beforeFolded,
      ChainDb chainDb,
      CompletableFuture<Void> done) {
    long startNanos = System.nanoTime();
    try {
      GenesisVrfReplay probe =
          new GenesisVrfReplay(initialNonceBytes, epochs, securityParam, activeSlotCoeff);
      long probeFolded = 0L;
      Optional<StoredBlock> cursor;
      try {
        cursor = chainDb.next(null);
      } catch (RuntimeException refused) {
        cursor = Optional.empty();
      }
      while (cursor.isPresent()) {
        StoredBlock b = cursor.get();
        if (foldIntoProbe(probe, b.body())) {
          probeFolded++;
        }
        final long next = b.blockNo() + 1;
        try {
          cursor = chainDb.atNumber(next);
        } catch (RuntimeException refused) {
          cursor = Optional.empty();
        }
      }
      long millis = (System.nanoTime() - startNanos) / 1_000_000L;
      byte[] afterEta = valueOf(probe.epochNonce());
      byte[] afterNext = valueOf(probe.nextEpochNonce());
      if (java.util.Arrays.equals(beforeEta, afterEta)
          && java.util.Arrays.equals(beforeNext, afterNext)) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "✓ from-genesis η reconciled at the epoch %d rollover — live fold matches the"
                    + " store (%d block(s), %dms, async) η=%s",
                cur, probeFolded, millis, describe(afterEta)));
        return;
      }
      synchronized (this) {
        if (replay.currentEpoch() != cur) {
          // The chain has already rolled on — the snapshot is stale, nothing to heal.
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "✓ from-genesis η reconciled at the epoch %d rollover — live fold matches the"
                      + " store (%d block(s), %dms, async) η=%s",
                  cur, probeFolded, millis, describe(afterEta)));
          return;
        }
        refoldFromStore();
        byte[] healedEta = valueOf(replay.epochNonce());
        byte[] healedNext = valueOf(replay.nextEpochNonce());
        long healMillis = (System.nanoTime() - startNanos) / 1_000_000L;
        if (!java.util.Arrays.equals(beforeEta, healedEta)
            || !java.util.Arrays.equals(beforeNext, healedNext)) {
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "⚠ from-genesis η DIVERGED at the epoch %d rollover — the live fold drifted from"
                      + " the canonical chain and every forge this epoch would have been rejected."
                      + " Corrected from the store in %dms (%d → %d block(s)). live η=%s store"
                      + " η=%s | live next-η=%s store next-η=%s (#198b)",
                  cur,
                  healMillis,
                  beforeFolded,
                  foldedBlocks,
                  describe(beforeEta),
                  describe(healedEta),
                  describe(beforeNext),
                  describe(healedNext)));
        } else {
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "✓ from-genesis η reconciled at the epoch %d rollover — live fold matches the"
                      + " store (%d block(s), %dms, async) η=%s",
                  cur, foldedBlocks, healMillis, describe(healedEta)));
        }
      }
    } finally {
      done.complete(null);
    }
  }

  /**
   * Fold one stored block into a background probe replay — the success path of {@link #applyBlock}
   * (BlockView decode, Byron skip, Praos VRF fold) without touching live holes/steps/cursors. A
   * block the live refold would skip (unparsed non-Byron era, undecodable bytes, fold throw)
   * contributes nothing here either, so the probe η equals the refold η.
   *
   * @return true when the block's VRF contribution folded
   */
  private static boolean foldIntoProbe(GenesisVrfReplay probe, byte[] rawBlock) {
    BlockView block;
    try {
      block = BlockView.decode(rawBlock);
    } catch (RuntimeException ignored) {
      return false;
    }
    if (!block.isParsed()) {
      return false;
    }
    try {
      BlockHeader h = block.header();
      probe.advanceTrustedPraos(block.eraIndex(), h.slot(), h.prevHash(), h.vrfOutput());
      return true;
    } catch (RuntimeException ignored) {
      return false;
    }
  }

  /**
   * The synchronous (#198b) reconcile outcome log — the exact DIVERGED/✓ lines. The caller holds
   * this monitor; {@code before*} is the pre-refold live snapshot.
   */
  private void logSyncReconcileOutcome(
      long cur, byte[] beforeEta, byte[] beforeNext, long beforeFolded, long millis) {
    byte[] afterEta = valueOf(replay.epochNonce());
    byte[] afterNext = valueOf(replay.nextEpochNonce());
    if (!java.util.Arrays.equals(beforeEta, afterEta)
        || !java.util.Arrays.equals(beforeNext, afterNext)) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠ from-genesis η DIVERGED at the epoch %d rollover — the live fold drifted from the"
                  + " canonical chain and every forge this epoch would have been rejected."
                  + " Corrected from the store in %dms (%d → %d block(s)). live η=%s store η=%s |"
                  + " live next-η=%s store next-η=%s (#198b)",
              cur,
              millis,
              beforeFolded,
              foldedBlocks,
              describe(beforeEta),
              describe(afterEta),
              describe(beforeNext),
              describe(afterNext)));
    } else {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "✓ from-genesis η reconciled at the epoch %d rollover — live fold matches the store"
                  + " (%d block(s), %dms) η=%s",
              cur, foldedBlocks, millis, describe(afterEta)));
    }
  }

  /**
   * Test barrier: blocks until the latest background reconciliation (if any) completes. Returns
   * immediately when no async reconciliation is in flight — e.g. the synchronous opt-out path or
   * an epoch without a rollover.
   */
  void awaitReconcile() {
    try {
      lastReconcile.get(60, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted waiting for async η reconciliation", e);
    } catch (Exception e) {
      throw new AssertionError("async η reconciliation failed", e);
    }
  }

  private static byte[] valueOf(com.zw3rk.bean.ledger.conway.Nonce nonce) {
    byte[] v = nonce == null ? null : nonce.value();
    return v == null ? null : v.clone();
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
    // CON-16: reset the fold cursor before the bulk walk so every stored block folds (and
    // re-records its hash) — on a fresh engine this is a no-op; without it a re-rebuild would
    // guard-skip the already-folded prefix and serve an η missing those contributions.
    replay.restore(initialState);
    lastFoldedSlot = Long.MIN_VALUE;
    foldedBlocks = 0L;
    steps.clear();
    foldedHashes.clear();
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "↻ from-genesis: rebuilding the Praos epoch nonce η from the local chain (%d"
                + " block(s))…",
            total));
    boolean outer = bulkFolding;
    bulkFolding = true; // #198b: a boot rebuild is store-exact by construction — never reconcile
    Optional<StoredBlock> first = Optional.empty();
    try {
      Optional<StoredBlock> cursor = readBlockOrRecordHole(() -> chainDb.next(null), 0L);
      first = cursor;
      while (cursor.isPresent()) {
        StoredBlock b = cursor.get();
        applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
        final long next = b.blockNo() + 1;
        cursor = readBlockOrRecordHole(() -> chainDb.atNumber(next), next);
      }
    } finally {
      bulkFolding = outer;
    }
    recordFrontPrunedHole(first, chainDb);
    lastReconciledEpoch = replay.currentEpoch();
    if (!holes.isEmpty()) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠ from-genesis: η rebuilt with %d unfolded block(s) (first at slot %d) — η after"
                  + " epoch %d is vetoed for forging (K-ETASWALLOW)",
              holes.size(), holes.firstKey(), epochs.epochOf(holes.firstKey())));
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
    if (holeVetoes(epoch)) {
      // K-ETASWALLOW: η for this epoch is missing an adopted block's VRF contribution, or lab is
      // not the real last block of the previous epoch. A block forged with it is rejected
      // network-wide; skipping the slot costs only the slot.
      return null;
    }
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
    // Empty chain: the ticked nonce is the η₀ fixed point for EVERY epoch — upstream's tick
    // runs on the boolean isNewEpoch transition (one step however many empty epochs are
    // skipped) and computes candidate ⭒ lastEpochBlock = η₀ ⭒ neutral = η₀ — so the producer
    // forges any inside-horizon slot with η₀ exactly like cardano-node. Past-horizon slots
    // never reach here: the producer's horizon gate refuses them per slot (TraceNoLedgerView
    // parity) before asking.
    if (holes.isEmpty() && replay.state().equals(initialState)) {
      return replay.epochNonce().value();
    }
    // A further-future or already-passed epoch: unknowable from the fold ⇒ null (the producer skips
    // the slot rather than forge a stale/undefined-η block — better a missed slot than a reject).
    return null;
  }

  /**
   * Whether a hole taints {@code epoch}.
   *
   * <p>A hole in epoch {@code e} changes η of {@code e+1} only when its VRF would have entered the
   * candidate, {@code hole + window < firstSlot(e+1)} — the same test as {@code
   * PraosNonces.applyContribution}. The window is the era's: {@code ceil(3k/f)} for Shelley through
   * Babbage, {@code ceil(4k/f)} for Conway and Dijkstra. An unknown arm vetoes; it is not treated
   * as Conway. A hole that is the last folded or adopted block of {@code e} also vetoes, because
   * {@code tickEpoch} publishes {@code lab} as {@code lastEpochBlock}. Every later epoch stays
   * vetoed: {@code tickEpoch} carries {@code evolving}.
   */
  private boolean holeVetoes(long epoch) {
    if (holes.isEmpty()) {
      return false;
    }
    long holeEpoch = epochs.epochOf(holes.firstKey());
    if (epoch <= holeEpoch) {
      return false;
    }
    if (epoch > holeEpoch + 1) {
      return true;
    }
    long firstNext = epochs.firstSlotOf(holeEpoch + 1);
    long lastObserved = lastObservedSlot(holeEpoch);
    for (var hole : holes.entrySet()) {
      if (epochs.epochOf(hole.getKey()) != holeEpoch) {
        continue;
      }
      if (taintsCandidate(hole.getKey(), hole.getValue(), firstNext)
          || hole.getKey() >= lastObserved) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether the missing block would have entered the candidate. {@code window < 0} is an undecoded
   * arm and vetoes. Otherwise {@code hole + window < firstNext}, matching {@code slot +
   * stabilityWindow < firstSlotNextEpoch}.
   */
  private static boolean taintsCandidate(long hole, long window, long firstNext) {
    if (window < 0) {
      return true;
    }
    if (hole >= firstNext) {
      return false;
    }
    return firstNext - hole > window;
  }

  /** The fold's stability window for {@code eraIndex}, or unknown when the arm is not an era. */
  private long stabilityWindowFor(int eraIndex) {
    return Era.forBlockArm(eraIndex)
        .map(
            era ->
                switch (era) {
                  case BYRON, SHELLEY, ALLEGRA, MARY, ALONZO, BABBAGE ->
                      replay.tpraosBabbageStabilityWindow();
                  case CONWAY, DIJKSTRA -> replay.conwayStabilityWindow();
                })
        .orElse(UNKNOWN_STABILITY_WINDOW);
  }

  /**
   * Latest folded or adopted slot in {@code epoch}, or {@link Long#MIN_VALUE} when none. Folded
   * slots come from the undo log, which still holds them while the tip has moved into a later
   * epoch. A later block that has aged out of the log can only make this smaller, which vetoes
   * rather than serves.
   */
  private long lastObservedSlot(long epoch) {
    long last = Long.MIN_VALUE;
    for (Step step : steps) {
      if (epochs.epochOf(step.slot()) == epoch && step.slot() > last) {
        last = step.slot();
      }
    }
    for (long hole : holes.keySet()) {
      if (epochs.epochOf(hole) == epoch && hole > last) {
        last = hole;
      }
    }
    return last;
  }

  /**
   * The projected η of the epoch after {@link #currentEpoch} for the {@code --leadership-ical}
   * emitter. CON2-1: gated on the same two predicates as {@link #forEpoch(long)} for {@code cur +
   * 1} — {@code null} across an unverified chain gap ({@link #holeVetoes}) or while the candidate
   * has not frozen yet — matching {@link LiveEpochNonce#nextEpochNonce()}. The emitter latches on
   * the first non-null value, so serving a provisional or hole-vetoed η here would freeze a wrong
   * next-epoch schedule in place.
   */
  @Override
  public synchronized byte[] nextEpochNonce() {
    if (holeVetoes(replay.currentEpoch() + 1) || !replay.nextEpochNonceFrozen()) {
      return null;
    }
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
