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
package com.zw3rk.bean.consensus.utxo;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.PlutusLanguageTag;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.StockCbor;
import com.zw3rk.bean.ledger.conway.StockTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Semaphore;

/**
 * The node's UTxO seen over N2C: the snapshot's UTxO kept current by the blocks the node follows.
 * The immutable snapshot is the off-heap {@link RawUtxoStore} <b>base</b>; the settled (≥k-deep)
 * post-snapshot creates and spends live in an {@link LsmUtxoStore} <b>overlay</b> whose memtable is
 * periodically flushed to disk, so the overlay's heap stays bounded (ADR-0022). The <b>volatile</b>
 * (&lt;k) window is held as an immutable {@link LedgerHandle} chain of per-block diff layers over a
 * {@link SettledStore} fall-through (overlay → base) — the L2.3 cutover (ADR-0023): a rollback
 * drops layers (no value-undo) and the settled prefix folds into the overlay runs at the flush
 * cadence.
 *
 * <p>A lookup walks the volatile layers newest→oldest, then the overlay (a {@link
 * UtxoLookup.Present} post-snapshot output wins, a {@link UtxoLookup.Tombstone} means spent), then
 * the base. The overlay holds raw Conway TxOut bytes straight from the block — byte-identical to
 * what the base re-encodes — so query results are byte-exact with a stock node. The follow loop is
 * the sole writer (apply/rollback are serialized); N2C query threads read the {@code volatile head}
 * concurrently (each handle is immutable, so a reader sees a consistent snapshot).
 */
public final class SnapshotUtxoLsm implements LiveUtxo {

  /**
   * The default rollback window for the convenience constructors — <b>mainnet's</b> k.
   *
   * <p>K-KPARAM residual: k is per-network, and the snapshot wiring still takes this default. That
   * errs on the safe side — on a smaller-k network it only over-retains volatile layers, because
   * the committed store (bounded by the network's real k) refuses any roll deeper than that. A
   * caller that wants the exact window passes its own {@code maxHistory} to the explicit
   * constructor.
   */
  private static final int DEFAULT_MAX_HISTORY = ConsensusConstants.MAINNET_SECURITY_PARAM_K;

  /** Flush the overlay's settled prefix to disk every this many applied blocks. */
  private static final int FLUSH_EVERY = 500;

  private static final int CHECKPOINT_VERSION = 1;
  private static final int CHECKPOINT_ARITY = 2;
  private static final int POINT_ARITY = 2;
  private static final int POINT_HASH_BYTES = 32;
  private static final int MAX_CHECKPOINT_BYTES = 1024;

  /**
   * AD15: the checkpoint-lineage sidecar's filename suffix — a {@link #pointFile} sibling. It is a
   * SEPARATE file (not a field of the checkpoint envelope) so a build that predates it reads the
   * unchanged {@code [1, point]} checkpoint and never sees it (downgrade-safe), and a checkpoint
   * written by such a build simply has no sidecar (no lineage, so not proven). Content: {@code [1,
   * [point, ...]]}, oldest to newest, the LAST point being the checkpoint's own point.
   */
  private static final String LINEAGE_SUFFIX = ".lineage";

  /** Sidecar read bound: 4400 points of about 45 bytes is about 200 KB; 1 MiB leaves ample room. */
  private static final int MAX_LINEAGE_BYTES = 1 << 20;

  /** Sidecar write bound: the newest this many points of a lineage are persisted (2 k + margin). */
  public static final int MAX_LINEAGE_POINTS = 4400;

  /**
   * The restore-intent marker's filename suffix — a {@link #pointFile} sibling in the SAME
   * directory (never the LSM run dir). Present on disk exactly while a below-frontier restore has
   * begun but the durable runs + checkpoint have not yet re-converged (DEF-2 window (b)): a reopen
   * that sees it must discard the overlay, because the memtable-only restore evaporated with the
   * process while the checkpoint at the ORPHANED frontier still passes the {@link #loadCheckpoint}
   * consistency guard (slot == highestFlushedSlot holds for the stale pair too).
   */
  private static final String RESTORE_MARKER_SUFFIX = ".restore";

  /**
   * The length above which cardano-ledger's {@code encodeMap} switches from a definite map header
   * to the indefinite form ({@code Cardano.Ledger.Binary.Encoding.Encoder}) — confirmed
   * byte-for-byte against a stock cardano-node 11.0.1's LSQ goldens (#98 I6) and already applied to
   * the staking replies by {@code StakingQueryCodec.writeMapHeader}. Mirrored here so the {@code
   * UTxO} map a {@code query utxo} reply carries is byte-exact at any size.
   */
  private static final int LENGTH_THRESHOLD = 23;

  private final Path
      tables; // the snapshot UTxO-HD table, scanned by-address; null without a snapshot
  private final int networkId;
  // Snapshot-encoding-v3 CompactValue rep layout for direct tables scans (see MaryCompactValue);
  // derived from the sibling state version header at construction, legacy when there is none.
  private final boolean compactValueV3;
  private final RawUtxoStore base; // immutable snapshot base (off-heap); null in base-less tests
  private final LsmUtxoStore overlay; // settled post-snapshot creates + base-spend tombstones
  private final LedgerPoint basePoint; // the snapshot point this overlay extends (null if none)
  private final Path pointFile; // checkpoint of the durable (flushed) resume point; null disables
  private final int maxHistory;
  private final int flushEvery; // applied blocks between settled-prefix folds

  /** The settled backing (overlay over base/tables) the volatile {@link #head} falls through to. */
  private final SettledStore settled;

  /** HC21: the open point pins over {@link #settled} and their undo logs. */
  private final UtxoPinRegistry pins;

  /**
   * The volatile (&lt;k) window: an immutable chain of per-block diff layers over {@link #settled}.
   */
  private volatile LedgerHandle head;

  /**
   * PERF-10: bumped at the end of every mutator ({@code apply}, {@code rollbackTo}, {@code
   * realignTo}, {@code checkpointResume}). It is the cache key for {@link #byAddress}: the answer
   * to a UTxO query cannot change while this has not.
   */
  private volatile long storeGeneration;

  /**
   * PERF-10: the last {@link #byAddress} answer, valid only for the exact address set it was asked
   * for and only while {@link #storeGeneration} is unchanged.
   *
   * <p>Single-entry on purpose. It matches the shape that produced the 2026-08-28 profile — one
   * client polling its own addresses between blocks — and a miss simply does what the method always
   * did, so alternating queries degrade to the old cost rather than to something worse. A real
   * by-address index (ADR-0011 / ADR-0022 L3) is a separate, larger piece of work.
   */
  private record ByAddressAnswer(long generation, byte[] addressSetCbor, byte[] encoded) {}

  private volatile ByAddressAnswer byAddressCache;

  /** The points of the volatile blocks, oldest→newest, kept 1:1 with {@link #head}'s layers. */
  private final Deque<LedgerPoint> volatilePoints = new ArrayDeque<>();

  /** The chain point the live overlay is current at. */
  private volatile LedgerPoint currentPoint;

  /**
   * AD15: the lineage recovered from the checkpoint sidecar at open (oldest to newest, last == the
   * checkpoint point), trimmed by {@link #realignTo} and emptied by a reset/discard. Boot-time
   * state only: it is the proof that an ahead checkpoint's chain contains the chain store's tip.
   */
  private volatile List<LedgerPoint> recoveredLineage = List.of();

  /**
   * F2: the EXACT number of currently-unspent outputs in the live view (volatile layers over the
   * settled backing) — upstream's {@code ledgerTableSize} for the {@code LedgerMetrics} trace.
   * Maintained, never walked per sample: every mutation adjusts it by the membership transition
   * each touched key undergoes ({@code +1} for absent→live, {@code -1} for live→spent, {@code 0}
   * otherwise), computed from the pre-image the mutator already captures. A fold only relocates
   * keys between the volatile window and the settled runs, so the live total is unchanged by it; a
   * rollback drops the rolled-back layers' deltas; a below-frontier restore subtracts the replayed
   * folds' deltas; a reset or a restart re-seeds by walking {@link #forEachLiveOutput} once.
   * Mutated only under this instance's monitor (the single-writer discipline); read lock-free by
   * the trace sampler (a {@code volatile} long reads atomically). The seed walk at the end of
   * construction covers every resume branch (checkpoint resume, marker-heal discard, fresh store).
   * Zero unless the counter runs (see {@link #countLive}) — not a real count then.
   */
  private volatile long liveUtxoCount;

  /**
   * F2 gate: the exact live-count is seeded and maintained only when the LedgerMetrics trace is
   * installed at boot. With the trace off there is no seed walk and no per-block counting; {@code
   * liveView().size()} falls back to the pre-F2 approximate (base size + overlay memtable size),
   * exactly as on master. Fixed at construction: production passes {@code
   * LocliTraceHookup.installed() != null}, which StorageStage finalises before the live store is
   * built and which the sampler start independently requires — so a running sampler always reads a
   * maintained count, never the fallback.
   */
  private final boolean countLive;

  /**
   * F2: the per-layer net deltas the live view above the settled backing is composed of, keyed by
   * the layer's point (points, not slots: same-slot siblings on different forks must not collide).
   * Populated by every apply ({@link #applyDiff} and the adoptHandle-mode report {@link
   * #noteAppliedLayer}), consumed by folds ({@link #recordFoldedUndo} moves them into the undo log
   * with the pre-images) and shed by rollbacks, realigns, persists and resets — the same lifecycle
   * as {@link #volatileUndo}. All access under this instance's monitor.
   */
  private final Map<LedgerPoint, Long> volatileDeltas = new HashMap<>();

  /** The highest block whose changes are durably flushed into the overlay's runs (resume point). */
  private volatile LedgerPoint settledPoint;

  private int sinceFlush;

  /**
   * <b>Below-frontier rollback support (single-peer path only; RCA candidate (a)).</b> The volatile
   * {@link #head} layers give value-undo-free rollback for the &lt;k window (drop layers), but a
   * block that has already FOLDED into the settled overlay runs cannot be reverted that way. Honest
   * Praos never rolls back past the fold frontier (it is ≥ {@link #maxHistory} = k deep), but the
   * single-peer follower used to silently NO-OP such a rollback and freeze the live view: {@link
   * #currentPoint} stayed at the pre-rollback tip, so the {@link #applyDiff} idempotency guard
   * dropped every re-applied block of the winning branch
   * (`lode/research/storage/utxo-reorg-view-corruption.md`). We fix it with a bounded, in-memory
   * undo-log — the epoch-nonce engine's pattern adapted to the two-tier UTxO. It is <b>not</b> the
   * production Leios path (that drives {@code MultiForkUtxoSink}, whose rollback is separate); here
   * it hardens the direct-{@code SnapshotUtxoLsm} sink against a rollback below its own fold
   * frontier.
   *
   * <p>{@link #volatileUndo} holds, per still-volatile block, the value each key it touches had
   * <em>before</em> that block ({@link LedgerHandle#lookup} at apply time = the value at the parent
   * point, which equals the settled value just before the block folds, since every earlier block
   * folds first). When a block folds it moves to {@link #undoLog}; a below-frontier rollback
   * replays those newest→oldest to restore the settled backing to its state at the target.
   * In-memory only (a restart resumes from the durable checkpoint with a fresh log, exactly like
   * the η engine) and bounded to {@link #undoBound} folds. All access is under this instance's
   * monitor (single writer), so plain collections suffice.
   */
  /**
   * F2: a folded block's pre-images plus the net live-count delta that fold contributed. The delta
   * is the same membership-transition sum the apply recorded, so a below-frontier replay subtracts
   * exactly what the fold added — even when several replayed folds touched one key.
   */
  private record FoldUndo(LedgerPoint point, Map<UtxoKey, UtxoLookup> prior, long delta) {}

  /**
   * Did this overlay actually fold {@code point}? Hash-exact, unlike the slot test in {@link
   * #applyDiff}: a folded block is either still a volatile layer or still carries its pre-image in
   * the undo log, and those are the only places an earlier point can legitimately have come from.
   */
  private boolean alreadyApplied(LedgerPoint point) {
    for (LedgerPoint p : volatilePoints) {
      if (p.equals(point)) {
        return true;
      }
    }
    for (FoldUndo u : undoLog) {
      if (u.point().equals(point)) {
        return true;
      }
    }
    return point.equals(settledPoint) || point.equals(basePoint);
  }

  /**
   * Is {@code point} recent enough that {@link #alreadyApplied} can actually answer? Strictly above
   * the settled frontier (and the snapshot base) the rollback window is complete, so absence proves
   * novelty. At or below it the evidence is gone — deep catch-up re-delivery and a novel block look
   * identical, and crying wolf there would turn routine re-sync into a crash loop.
   */
  private boolean withinRollbackWindow(LedgerPoint point) {
    LedgerPoint floor = settledPoint != null ? settledPoint : basePoint;
    return floor == null || point.slot() > floor.slot();
  }

  private final Deque<FoldUndo> undoLog = new ArrayDeque<>();

  /**
   * Pre-images of still-volatile blocks, keyed by slot; moved to {@link #undoLog} as each folds.
   */
  private final Map<Long, Map<UtxoKey, UtxoLookup>> volatileUndo = new HashMap<>();

  /** Folds retained in {@link #undoLog} — the deepest below-frontier rollback we can value-undo. */
  private final int undoBound;

  /**
   * Below-frontier-restore seqlock (T118): odd while {@link #restoreSettledBelowFrontier} is
   * replaying staged keys into the settled backing, even otherwise. The restore mutates the shared
   * settled backing key by key while the published (truncated or still-orphaned) {@link #head}
   * stays readable, so a lock-free multi-key query racing it could mix restored values for replayed
   * keys with orphaned values for not-yet-replayed keys. Lock-free readers therefore spin while the
   * epoch is odd and re-check it after their query, retrying on change — so every served answer is
   * wholly pre-rollback or wholly post-rollback, never a half-restored mix. Bumped only by the
   * single writer ({@link #rollbackTo}, which is synchronized); monotonic, so the ABA wrap that
   * would defeat the post-query check is unreachable.
   */
  private volatile long restoreEpoch;

  /**
   * ZD119/ZD28: true once a below-frontier restore (or a reset's truncate) has begun mutating the
   * settled backing and then failed. The backing is then half-restored and the published head no
   * longer matches it, so {@link #awaitRestoreQuiescent} refuses lock-free readers. Cleared only by
   * a successful below-frontier restore or a successful {@link #reset}; never by a later apply, and
   * never set by a failure before the first mutation (e.g. the restore-intent marker write).
   */
  private volatile boolean restoreIncomplete;

  private static final System.Logger LOG = System.getLogger(SnapshotUtxoLsm.class.getName());

  /**
   * Observability for the restore gate (consensus has no metrics registry): true while a failed
   * below-frontier restore or reset leaves the backing half-restored. Persisting is refused for
   * that whole time, each refusal logs a WARNING, so the state is visible on the shutdown and
   * periodic checkpoint cadence.
   */
  public boolean isRestoreIncomplete() {
    return restoreIncomplete;
  }

  /**
   * Gate for every durable settle ({@link #persist}, {@link #persistUpTo}, {@link
   * #checkpointResume}, {@link #checkpoint}). While {@link #restoreIncomplete} the backing holds a
   * half-restored mix, so folding/flushing it or publishing a checkpoint would bless it, and
   * {@link #checkpoint}'s marker delete would disarm the heal. Refusing leaves the restore marker
   * on disk, so the next open takes the boot-time marker path in the constructor (discard the
   * overlay, restart from the base point). A reset-time failure writes no marker of its own, so
   * the gate publishes one (best effort) at the last settled point.
   *
   * @return true when the caller must return without writing anything.
   */
  private boolean refuseWhileRestoreIncomplete(String what) {
    if (!restoreIncomplete) {
      return false;
    }
    if (pointFile != null && !restoreMarkerPresent() && settledPoint != null) {
      try {
        writeRestoreMarker(settledPoint);
      } catch (RuntimeException e) {
        LOG.log(System.Logger.Level.WARNING, "could not publish the UTxO restore marker: " + e);
      }
    }
    LOG.log(
        System.Logger.Level.WARNING,
        "UTxO store has an incomplete restore: refusing " + what + "; the restore marker is kept"
            + " so the next start discards the overlay and rebuilds from the base point");
    return true;
  }

  /**
   * Test seam (DEF-2 window (a)): invoked once per staged key inside {@link
   * #restoreSettledBelowFrontier}'s apply loop, so a test can inject a mid-restore failure and
   * prove a retried rollback still restores EVERY key (stage-then-commit — the throw precedes the
   * pop). Null in production. Precedent: {@code LsmUtxoStore.scanLiveCaptureGapHookForTest}.
   */
  Runnable restoreReplayKeyHookForTest;

  /**
   * Test seam (ZD28): invoked in {@link #reset} after the settled backing is truncated and before
   * the new head is published, so a test can widen the window a lock-free reader could tear in.
   * Null in production.
   */
  Runnable resetTruncatedHookForTest;

  /**
   * Test seam (S-UTXO-STAGE): invoked with the settle slot immediately before the overlay flush in
   * {@link SnapshotSettled#flush}, so a test can make the <b>failure-capable</b> step of a fold
   * ({@link LedgerHandle#foldThrough}, which flushes through here) throw exactly where a real
   * mmap/IO failure does — rather than at a stand-in call site. Null in production. Precedent:
   * {@link #restoreReplayKeyHookForTest}.
   */
  java.util.function.LongConsumer settledFlushHookForTest;

  /**
   * Test-only observability (S-UTXO-STAGE): how many points are still in the volatile window. A
   * fold that throws must leave this untouched — the blocks are not settled, so they are still
   * volatile. Package-visible so a regression test can pin it directly instead of reaching into the
   * private field via reflection (cf. {@code GovernanceTracker#retainedDeltaEntryCount}).
   */
  synchronized int volatileWindowSizeForTest() {
    return volatilePoints.size();
  }

  /**
   * Test-only observability (S-UTXO-STAGE): how many folds the undo log retains. A fold that throws
   * must add nothing here — an entry for a block that was never folded is a phantom, and it evicts
   * a real one at the {@link #undoBound}.
   */
  synchronized int undoLogSizeForTest() {
    return undoLog.size();
  }

  /** Test seam (HC21): the single-peer path's current head, to pin it directly. */
  LedgerHandle headForTest() {
    return head;
  }

  /**
   * Full construction: an off-heap base + overlay, resuming from {@code pointFile} if present. Every
   * convenience overload defaults to {@code countLive = false} (no seed walk, no per-block
   * counting); only a caller that emits LedgerMetrics opts in via the explicit-flag constructor.
   */
  public SnapshotUtxoLsm(
      Path tables,
      int networkId,
      RawUtxoStore base,
      LsmUtxoStore overlay,
      LedgerPoint basePoint,
      int maxHistory,
      int flushEvery,
      Path pointFile) {
    this(tables, networkId, base, overlay, basePoint, maxHistory, flushEvery, pointFile, false);
  }

  /**
   * Full construction with the F2 live-count gate. {@code countLive} seeds and maintains the exact
   * tip-UTxO count; {@code false} skips the seed walk and all per-block counting (the trace-off
   * boot: no walk, no counting, master-approximate sizes).
   */
  public SnapshotUtxoLsm(
      Path tables,
      int networkId,
      RawUtxoStore base,
      LsmUtxoStore overlay,
      LedgerPoint basePoint,
      int maxHistory,
      int flushEvery,
      Path pointFile,
      boolean countLive) {
    this.tables = tables;
    this.networkId = networkId;
    this.compactValueV3 = tables != null && SnapshotLoader.tablesEncodingV3(tables);
    this.base = base;
    this.overlay = overlay;
    this.basePoint = basePoint;
    this.maxHistory = maxHistory;
    this.flushEvery = flushEvery;
    this.pointFile = pointFile;
    this.countLive = countLive;
    // Retain undo for up to a full extra k of folds below the frontier — far beyond any reorg the
    // ChainDb (which gates the single-peer rollback) accepts; bounded, so heap stays predictable.
    this.undoBound = maxHistory;
    // Overlay-over-base: keep tombstones that shadow a base value during compaction — else a spent
    // base UTxO is resurrected when its tombstone reaches the overlay's oldest level (the base, not
    // that level, is the true bottom). See LsmUtxoStore.BaseFloor.
    if (base != null) {
      overlay.setBaseFloor((txId, ix) -> base.get(txId, ix).isPresent());
    }
    this.settled = new SnapshotSettled();
    this.pins = new UtxoPinRegistry(settled);
    this.head = LedgerHandle.base(settled);
    this.settledPoint = basePoint;
    this.currentPoint = basePoint;
    if (pointFile != null) {
      if (restoreMarkerPresent()) {
        // DEF-2 window (b): an interrupted below-frontier restore left the durable runs at the
        // ORPHANED fork's state (the memtable-only undo evaporated with the process) while the
        // checkpoint still satisfies the loadCheckpoint guard — slot == highestFlushedSlot holds
        // for the stale pair too. The marker is the taint witness: heal with the same fail-closed
        // discard as an invalid checkpoint, then clear it (a stale marker must never survive a
        // boot — the double-boot harnesses re-boot over the same directories).
        discardOverlayAfterInvalidCheckpoint();
        try {
          deleteRestoreMarker();
        } catch (IOException e) {
          // Leave the marker: the next boot repeats the (idempotent) heal. Never crash the boot —
          // the in-memory state is already healthy (pristine overlay at the base point).
        }
      } else if (Files.isRegularFile(pointFile, LinkOption.NOFOLLOW_LINKS)) {
        loadCheckpoint();
      } else if (overlay.runCount() != 0 || overlay.highestFlushedSlot() != -1) {
        // Durable runs without a checkpoint have no authenticated ledger point. Serving them
        // under basePoint would expose future creates/spends as snapshot state. A fresh empty
        // persistent overlay has no such state and needs no checkpoint yet.
        discardOverlayAfterInvalidCheckpoint();
      }
    }
    // F2: seed the exact live count for the resumed state (the volatile window is empty here,
    // so this equals the settled count) — but only when the trace is installed at boot. With the
    // trace off there is no walk here and no per-block counting later.
    // Covers every resume branch above: checkpoint resume, marker-heal discard, fresh store.
    if (countLive) {
      seedLiveUtxoCount();
    }
  }

  /**
   * F2: recount the live view once — restart, reset and marker-heal seeding. The only full walk. It
   * mirrors {@link #forEachLiveOutput}'s set logic key-for-key (snapshot base minus overlaid
   * spends, plus settled creates, plus the volatile net) but never decodes a TxOut: the count is a
   * map-entry count (upstream's {@code ledgerTableSize} semantics), and decoding here would break
   * the store's per-query fault isolation — an unconvertible output must fail only the queries that
   * want it, never construction or the sampler (see the by-address/N2C regression tests). On
   * convertible data the counter test proves this recount equals the decoding walk at every step.
   * Callers hold this instance's monitor (or are still constructing, unshared).
   */
  private void seedLiveUtxoCount() {
    if (overlay == null && base == null && tables == null) {
      liveUtxoCount = 0; // no backing at all: the live view is the empty volatile window
      return;
    }
    liveUtxoCount = recountLive();
  }

  /**
   * F2: the decode-free live-entry count behind {@link #seedLiveUtxoCount}. Same enumeration as
   * {@link #forEachLiveOutput}, counting keys instead of decoding values.
   */
  private long recountLive() {
    Map<UtxoKey, UtxoLookup> net = head.volatileNet();
    long[] count = {0};
    if (tables != null) {
      scanTable(
          (input, value) -> {
            UtxoKey key = new UtxoKey(input.txId(), input.index());
            if (!(overlay.lookup(input.txId(), input.index()) instanceof UtxoLookup.Absent)
                || net.containsKey(key)) {
              return;
            }
            count[0]++;
          });
    } else if (base != null) {
      base.forEach(
          (txId, ix, value) -> {
            UtxoKey key = new UtxoKey(txId, ix);
            if (!(overlay.lookup(txId, ix) instanceof UtxoLookup.Absent) || net.containsKey(key)) {
              return;
            }
            count[0]++;
          });
    }
    overlay.scanLive(
        (key, txOut) -> {
          if (net.containsKey(new UtxoKey(Arrays.copyOf(key, 32), ixOf(key, 32)))) {
            return;
          }
          count[0]++;
        });
    net.forEach(
        (k, v) -> {
          if (v instanceof UtxoLookup.Present) {
            count[0]++;
          }
        });
    return count[0];
  }

  /**
   * F2: the exact live-count of the tip UTxO — the maintained {@link #liveUtxoCount}. Read
   * lock-free by the {@code LedgerMetrics} sampler; the mempool's validation base ({@link
   * #liveView}) reports it through {@code Map.size()}. Exact only while {@link #countLive} runs:
   * with the trace off at boot this stays zero, which is not a real count.
   */
  public long liveUtxoCount() {
    return liveUtxoCount;
  }

  /**
   * F2: the membership transition one applied block effects on the live set: {@code +1} for a key
   * the block creates over an absent pre-image, {@code -1} for a key it spends that was live,
   * {@code 0} otherwise (re-put of a live key, re-spend of a spent one, spend of a missing key).
   * The pre-image is the value at the parent point — the state below the layer — so idempotent
   * re-application (realign re-follow) scores {@code 0} exactly.
   */
  static long layerDelta(Map<UtxoKey, UtxoLookup> diff, Map<UtxoKey, UtxoLookup> preImage) {
    long delta = 0;
    for (Map.Entry<UtxoKey, UtxoLookup> e : diff.entrySet()) {
      boolean postLive = e.getValue() instanceof UtxoLookup.Present;
      boolean preLive = preImage.get(e.getKey()) instanceof UtxoLookup.Present;
      delta += (postLive ? 1L : 0L) - (preLive ? 1L : 0L);
    }
    return delta;
  }

  /**
   * F2: report a block the adoptHandle-mode follower applied to its selected fork (the {@link
   * com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink} path, which never calls {@link #applyDiff}). The parent
   * handle supplies the pre-images, exactly as {@link #applyDiff} captures them; the delta joins
   * {@link #volatileDeltas} under the block's point, so later drops, folds and restores account for
   * it like a directly applied layer. The adopted live view already contains the layer (the sink
   * publishes after applying), so the count moves by the delta. Single-writer: the sink calls this
   * synchronously with its apply, before publishing.
   */
  public synchronized void noteAppliedLayer(
      LedgerPoint point, LedgerHandle parent, Map<UtxoKey, UtxoLookup> diff) {
    // F2: no per-block counting with the trace off — only the cache invalidation below runs.
    if (countLive) {
      Map<UtxoKey, UtxoLookup> preImage = new HashMap<>(Math.max(4, diff.size() * 2));
      for (UtxoKey k : diff.keySet()) {
        preImage.put(k, parent.lookup(k));
      }
      long delta = layerDelta(diff, preImage);
      liveUtxoCount += delta;
      volatileDeltas.put(point, delta);
    }
    invalidateQueryCaches();
  }

  /**
   * F2: drop every recorded layer delta above {@code slot}, returning the shed sum. Shared by
   * rollbacks, realigns and the adoptHandle-mode drop report — the live view above the target
   * leaves the count, whatever drove the truncation.
   */
  private long shedVolatileDeltasAbove(long slot) {
    long shed = 0;
    Iterator<Map.Entry<LedgerPoint, Long>> it = volatileDeltas.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<LedgerPoint, Long> e = it.next();
      if (e.getKey().slot() > slot) {
        shed += e.getValue();
        it.remove();
      }
    }
    return shed;
  }

  /**
   * F2: drop the reported layers above {@code slot} from the live count (the adoptHandle-mode half
   * of a rollback/realign — the sink truncated its selected fork, the settled backing is
   * untouched). Mirrors the volatile shed {@link #rollbackTo} performs on its own window.
   */
  public synchronized void noteLayersDroppedAbove(long slot) {
    // F2: no per-block counting with the trace off (the delta map stays empty).
    if (countLive) {
      liveUtxoCount -= shedVolatileDeltasAbove(slot);
    }
    invalidateQueryCaches();
  }

  /**
   * F2: consume the reported layers at or below {@code slot} (the adoptHandle-mode half of a fold —
   * the sink settled its selected fork's prefix into the shared runs, which relocates those keys
   * without changing the live set). The live total is unchanged; the entries leave {@link
   * #volatileDeltas} so a later drop cannot subtract them twice.
   */
  public synchronized void noteLayersFolded(long slot) {
    // F2: no per-block counting with the trace off (the delta map stays empty).
    if (countLive) {
      volatileDeltas.keySet().removeIf(p -> p.slot() <= slot);
    }
    invalidateQueryCaches();
  }

  /** Production construction with the default flush cadence. */
  public SnapshotUtxoLsm(
      Path tables,
      int networkId,
      RawUtxoStore base,
      LsmUtxoStore overlay,
      LedgerPoint basePoint,
      int maxHistory,
      Path pointFile) {
    this(tables, networkId, base, overlay, basePoint, maxHistory, FLUSH_EVERY, pointFile);
  }

  /** Production construction with the default rollback window (k) and flush cadence. */
  public SnapshotUtxoLsm(
      Path tables,
      int networkId,
      RawUtxoStore base,
      LsmUtxoStore overlay,
      LedgerPoint basePoint,
      Path pointFile) {
    this(tables, networkId, base, overlay, basePoint, DEFAULT_MAX_HISTORY, FLUSH_EVERY, pointFile);
  }

  /** Test/embedding convenience: a base + overlay, no persistence, default rollback window. */
  public SnapshotUtxoLsm(Path tables, int networkId, RawUtxoStore base, LsmUtxoStore overlay) {
    this(tables, networkId, base, overlay, null, DEFAULT_MAX_HISTORY, FLUSH_EVERY, null);
  }

  /**
   * F2 gate for store builders that cannot see the trace holder (e.g. {@code SnapshotUtxoStores} in
   * node-diagnostics): a base + overlay + point with the explicit count switch ({@code true} seeds
   * and maintains the exact count; {@code false}, the default of every other overload, is off).
   */
  public SnapshotUtxoLsm(
      Path tables,
      int networkId,
      RawUtxoStore base,
      LsmUtxoStore overlay,
      LedgerPoint basePoint,
      Path pointFile,
      boolean countLive) {
    this(
        tables,
        networkId,
        base,
        overlay,
        basePoint,
        DEFAULT_MAX_HISTORY,
        FLUSH_EVERY,
        pointFile,
        countLive);
  }

  /**
   * The settled UTxO beneath the volatile {@link LedgerHandle}: the overlay's settled runs over the
   * immutable snapshot ({@code base}, or a direct {@code tables} scan when no base was built).
   * Reads are overlay-first; writes (the folds {@link LedgerHandle#foldThrough} settles) go to the
   * overlay — the snapshot is immutable.
   */
  private final class SnapshotSettled implements SettledStore {
    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      UtxoLookup over = overlay.lookup(txId, ix);
      if (!(over instanceof UtxoLookup.Absent)) {
        return over; // a settled create (Present) or settled spend (Tombstone) is authoritative
      }
      if (base != null) {
        return base.get(txId, ix)
            .<UtxoLookup>map(UtxoLookup.Present::new)
            .orElse(UtxoLookup.ABSENT);
      }
      if (tables != null) {
        byte[][] found = {null};
        Transaction.Input want = new Transaction.Input(txId, ix);
        scanTable(
            (input, value) -> {
              if (found[0] == null && input.equals(want)) {
                found[0] =
                    MemPackTxOut.toConwayTxOut(
                        value, networkId, PlutusLanguageTag.SnapshotEra.DIJKSTRA, compactValueV3);
              }
            });
        return found[0] != null ? new UtxoLookup.Present(found[0]) : UtxoLookup.ABSENT;
      }
      return UtxoLookup.ABSENT;
    }

    // PERF-10: the adoptHandle-mode follower folds its selected fork straight into the overlay
    // through this seam, without going through SnapshotUtxoLsm's own mutators — so the query memo
    // has to be invalidated here too, or a fold could move an entry between layers behind a
    // cached answer.
    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {
      pins.settledWriteOutsideFold(); // HC21: an unattributed write invalidates the pins
      overlay.put(txId, ix, value, slot);
      // PERF-13: AFTER the mutation, never before. Bumping first publishes a new generation while
      // the old contents are still live, so a query racing the last write of a fold can cache a
      // spent output as live UNDER THE CURRENT generation and serve it until the next block.
      invalidateQueryCaches();
    }

    @Override
    public void delete(byte[] txId, long ix, long slot) {
      pins.settledWriteOutsideFold();
      overlay.delete(txId, ix, slot);
      invalidateQueryCaches(); // after the mutation — see put()
    }

    @Override
    public UtxoRun flush(long slot) throws IOException {
      if (settledFlushHookForTest != null) {
        settledFlushHookForTest.accept(slot);
      }
      return overlay.flush(slot);
    }

    @Override
    public long highestFlushedSlot() {
      return overlay.highestFlushedSlot();
    }

    // HC21: every fold into this store goes through LedgerHandle#foldThrough, which drives these;
    // the pins' undo logs record their priors in beforeFoldWrites, before the first write.
    @Override
    public long beginFold(long settledSlot) {
      return pins.beginFold(settledSlot);
    }

    @Override
    public void beforeFoldWrites(long settledSlot, Map<UtxoKey, Long> sourceSlots) {
      pins.beforeFoldWrites(settledSlot, sourceSlots);
    }

    @Override
    public void endFold(long settledSlot) {
      pins.endFold(settledSlot);
    }
  }

  // ------------------------------------------------------------------ serving

  /**
   * {@code GetUTxOByTxIn}: the outputs at the queried inputs ({@code Set TxIn} = {@code [txid,
   * ix]}).
   */
  public byte[] byTxIn(byte[] txInSetCbor) {
    Set<Transaction.Input> wanted = decodeTxInSet(txInSetCbor);
    if (wanted.isEmpty()) {
      return encodeUtxoMap(Map.of());
    }
    // T118: retry across a racing below-frontier restore — a query that overlapped one may have
    // mixed restored values for replayed keys with orphaned values for not-yet-replayed keys.
    while (true) {
      long fence = awaitRestoreQuiescent();
      LedgerHandle h = head; // a consistent immutable snapshot for the whole query
      Map<Transaction.Input, byte[]> result = new LinkedHashMap<>();
      for (Transaction.Input w : wanted) {
        if (h.lookup(w.txIdReadOnly(), w.index()) instanceof UtxoLookup.Present p) {
          result.put(w, p.value());
        }
      }
      if (restoreEpoch == fence) {
        return encodeUtxoMap(result);
      }
    }
  }

  /**
   * Dedicated unchecked exception thrown when an N2C UTxO scan ({@link #wholeCbor} or {@link
   * #byAddress}) exceeds the configured byte budget (Z-UTXOWHOLE / W3-S300-2.1).
   */
  public static final class UtxoQueryLimitExceededException extends IllegalStateException {
    public UtxoQueryLimitExceededException(String message) {
      super(message);
    }
  }

  /** Single-flight gate so concurrent whole/address UTxO scans cannot multiply heap allocation. */
  private final Semaphore utxoScanSingleFlight = new Semaphore(1);

  /** By-address scan counters and log lines (the 2026-11-14 LSQ collapse instrumentation). */
  private final ByAddressScanMetrics byAddressMetrics = new ByAddressScanMetrics();

  /** The by-address scan counters, for tests and the offline collapse harness. */
  ByAddressScanMetrics.Stats byAddressStats() {
    return byAddressMetrics.snapshot();
  }

  static int defaultMaxUtxoQueryBytes() {
    Long configured = Long.getLong("cardano.bean.n2c.maxWholeUtxoBytes");
    if (configured != null) {
      return (int) Math.clamp(configured, 1L, Integer.MAX_VALUE - 8);
    }
    long maxHeap = Runtime.getRuntime().maxMemory();
    long heapRelative =
        maxHeap == Long.MAX_VALUE ? 64L * 1024 * 1024 : Math.max(16L * 1024 * 1024, maxHeap / 8);
    return (int) Math.min(heapRelative, 256L * 1024 * 1024);
  }

  /**
   * {@code GetUTxOByAddress}: the outputs paying any of the queried addresses ({@code Set Addr}).
   *
   * <p><b>Performance:</b> an O(n) scan of the snapshot base table plus the overlay's settled live
   * entries plus the volatile layers — there is no by-address index yet (a future external-indexer
   * projection, ADR-0011/0022 L3).
   */
  public byte[] byAddress(byte[] addressSetCbor) {
    return byAddress(addressSetCbor, defaultMaxUtxoQueryBytes(), null);
  }

  /**
   * As {@link #byAddress(byte[])}, dropping the query without a scan once {@code clientOpen}
   * reports the asking N2C connection closed ({@link ByAddressBatcher}).
   *
   * @throws ByAddressBatcher.QueryAbandonedException if the client went away first
   */
  @Override
  public byte[] byAddress(byte[] addressSetCbor, java.util.function.BooleanSupplier clientOpen) {
    return byAddress(addressSetCbor, defaultMaxUtxoQueryBytes(), clientOpen);
  }

  byte[] byAddress(byte[] addressSetCbor, int maxBytes) {
    return byAddress(addressSetCbor, maxBytes, null);
  }

  byte[] byAddress(
      byte[] addressSetCbor, int maxBytes, java.util.function.BooleanSupplier clientOpen) {
    // PERF-10: a repeat of the last answered query, with no mutation since, needs no scan. The
    // memo is stamped with the generation its scan read BEFORE scanning (scanByAddressBatch), so a
    // mutation that landed mid-scan leaves it stale-and-dead, never stale-and-served.
    long generation = storeGeneration;
    ByAddressAnswer cached = byAddressCache;
    byAddressMetrics.requested();
    if (cached != null
        && cached.generation() == generation
        && Arrays.equals(cached.addressSetCbor(), addressSetCbor)) {
      byAddressMetrics.cacheHit();
      if (cached.encoded().length > maxBytes) {
        throw new UtxoQueryLimitExceededException(
            "GetUTxOByAddress CBOR response exceeds " + maxBytes + "-byte limit");
      }
      return cached.encoded().clone(); // callers own their response buffer
    }
    AddressSet wanted = decodeAddressSet(addressSetCbor);
    if (wanted.isEmpty()) {
      return encodeUtxoMap(Map.of());
    }
    ByAddressBatcher.Request req =
        new ByAddressBatcher.Request(addressSetCbor, wanted, maxBytes, clientOpen);
    // Coalesced: queries waiting while a scan runs share the next one (LSQ collapse 2026-11-14).
    return byAddressBatcher.submit(req, this::scanByAddressBatch).clone();
  }

  /** Coalesces concurrent by-address queries into shared scans. */
  private final ByAddressBatcher byAddressBatcher = new ByAddressBatcher(byAddressMetrics);

  /** Tests and the harness: switch by-address batching on or off. */
  void coalesceByAddressForTest(boolean on) {
    byAddressBatcher.coalesce(on);
  }

  /**
   * Test hook: runs on the scanning thread at the start of every by-address scan pass, holding the
   * scan gate (so a test can stall a scan while others queue, or mutate the store mid-scan). Null in
   * production.
   */
  volatile Runnable byAddressScanHookForTest;

  /**
   * Test hook (HC21): runs in a pinned {@code wholeCbor} scan right after the pin's net is built,
   * holding the scan gate. Null in production.
   */
  volatile Runnable wholeScanHookForTest;

  /**
   * Tests: answer {@code queries} (each with its own {@code maxBytes}) in ONE batched scan (plus
   * one per round of budget deferrals), bypassing the queue and the memo. Each element of the
   * result is the request's answer bytes or the {@link RuntimeException} it failed with.
   */
  List<Object> byAddressBatchForTest(List<byte[]> queries, List<Integer> maxBytes) {
    List<ByAddressBatcher.Request> batch = new ArrayList<>();
    for (int i = 0; i < queries.size(); i++) {
      batch.add(
          new ByAddressBatcher.Request(
              queries.get(i), decodeAddressSet(queries.get(i)), maxBytes.get(i), null));
    }
    // Deferred requests (the batch byte budget) re-run as the next batch, as the batcher does.
    List<ByAddressBatcher.Request> todo = batch;
    while (!todo.isEmpty()) {
      scanByAddressBatch(todo);
      List<ByAddressBatcher.Request> next = new ArrayList<>();
      for (ByAddressBatcher.Request r : todo) {
        if (r.deferred) {
          r.deferred = false;
          next.add(r);
        }
      }
      todo = next;
    }
    List<Object> out = new ArrayList<>();
    for (ByAddressBatcher.Request r : batch) {
      out.add(r.failure != null ? r.failure : r.answer.clone());
    }
    return out;
  }

  /** Thrown inside a base scan once every request of the batch is over its byte budget. */
  private static final class AllOverBudget extends RuntimeException {
    private static final long serialVersionUID = 1L;
    static final AllOverBudget INSTANCE = new AllOverBudget();

    private AllOverBudget() {
      super(null, null, false, false);
    }
  }

  /**
   * One request's share of a batched scan: its outputs in scan order, its running byte charge, and
   * whether that charge ever exceeded its {@code maxBytes} — the exact accounting a lone scan does,
   * kept per request, so a batched answer (or its limit failure) is the lone answer. A share leaves
   * the scan early ("retires") when it goes over its limit, when an output it wanted cannot be
   * converted ({@link #failure}), or when it is deferred to keep the batch inside its byte budget.
   */
  private static final class ByAddressShare {
    final int index;
    Map<Transaction.Input, byte[]> result = new LinkedHashMap<>();
    final int maxBytes;
    long bytes;
    boolean over;
    boolean deferred;
    RuntimeException failure;

    ByAddressShare(int index, int maxBytes) {
      this.index = index;
      this.maxBytes = maxBytes;
    }

    boolean retired() {
      return over || deferred || failure != null;
    }
  }

  /**
   * The batch-wide accounting of one scan: shares not yet retired, and the answer bytes all live
   * shares hold together against {@link #budget}.
   *
   * <p><b>N2 (heap bound).</b> The single-flight gate exists so concurrent scans cannot multiply
   * answer heap; a batch must not undo that by building N maximal answers at once. The budget is
   * the largest {@code maxBytes} in the batch — what ONE lone answer may hold. A share whose charge
   * would push the batch past it is deferred: its partial result is dropped and it goes back to the
   * head of the queue for the next scan. The batch's first share is never deferred (every scan
   * finishes at least one request); when ITS growth crosses the budget, later shares are deferred,
   * newest first, until the total fits again. So a batch holds at most one request's maximum plus
   * one entry.
   */
  private static final class Remaining {
    int live;
    final long budget;
    long charged;
    long peak;
    private final ByAddressShare[] shares;

    Remaining(ByAddressShare[] shares, long budget) {
      this.shares = shares;
      this.live = shares.length;
      this.budget = budget;
    }

    void over(ByAddressShare s) {
      charged -= s.bytes;
      s.over = true;
      s.result = null;
      live--;
    }

    void fail(ByAddressShare s, RuntimeException e) {
      charged -= s.bytes;
      s.failure = e;
      s.result = null;
      live--;
    }

    void defer(ByAddressShare s) {
      charged -= s.bytes;
      s.deferred = true;
      s.result = null;
      live--;
    }

    /** Account {@code s}'s new charge; false (and {@code s} retired) if it cannot keep it. */
    boolean admit(ByAddressShare s, long delta) {
      charged += delta;
      if (charged <= budget) {
        peak = Math.max(peak, charged);
        return true;
      }
      if (s.index != 0) {
        defer(s);
        return false;
      }
      for (int i = shares.length - 1; i > 0 && charged > budget; i--) {
        if (!shares[i].retired()) {
          defer(shares[i]);
        }
      }
      peak = Math.max(peak, charged);
      return true;
    }
  }

  /**
   * One full scan answering every request of {@code batch} ({@link ByAddressBatcher.BatchScan}):
   * filter on the union of their address sets, partition each matching output to the requests that
   * want its address. Per request, the result, the byte accounting and the limit failure are those
   * of the lone scan this replaces (base snapshot outputs minus settled-overlay and volatile
   * spends, the overlay's settled creates minus volatile spends, the volatile creates; T118
   * restore-fence retry; PERF-10 memo of one answer when no mutation landed mid-scan). Requests
   * deferred by the batch byte budget ({@link Remaining}) are marked so the batcher re-queues them.
   */
  private void scanByAddressBatch(List<ByAddressBatcher.Request> batch) {
    // PERF-10: read the generation BEFORE scanning. A mutation that lands mid-scan bumps it, so the
    // entry this round stores is stamped with a generation no later query can ask for and is simply
    // never served — the cache can go stale-and-dead, never stale-and-served.
    long generation = storeGeneration;
    List<AddressSet> sets = new ArrayList<>(batch.size());
    long budget = 0;
    for (ByAddressBatcher.Request r : batch) {
      sets.add(r.wanted);
      budget = Math.max(budget, r.maxBytes);
    }
    AddressOwners owners = AddressOwners.of(sets);
    // T118: retry across a racing below-frontier restore — a scan that overlapped one may have
    // mixed restored settled values with orphaned ones, so a torn scan is re-run, never served.
    while (true) {
      long fence = awaitRestoreQuiescent();
      utxoScanSingleFlight.acquireUninterruptibly();
      try {
        Runnable hook = byAddressScanHookForTest;
        if (hook != null) {
          hook.run();
        }
        ByAddressShare[] shares = new ByAddressShare[batch.size()];
        for (int i = 0; i < shares.length; i++) {
          shares[i] = new ByAddressShare(i, batch.get(i).maxBytes);
        }
        Remaining remaining = new Remaining(shares, budget);
        try {
          scanByAddressInto(head.volatileNet(), owners, shares, remaining);
        } catch (AllOverBudget everyShareRetired) {
          // every share is retired; the rest of the scan cannot change an answer
        }
        if (restoreEpoch != fence) {
          continue; // a below-frontier restore landed mid-scan — re-run, never serve or cache
        }
        byAddressMetrics.batchCharged(remaining.peak);
        ByAddressBatcher.Request memo = null;
        for (int i = 0; i < shares.length; i++) {
          ByAddressBatcher.Request r = batch.get(i);
          ByAddressShare share = shares[i];
          shares[i] = null; // each result map is released as soon as it is encoded
          if (share.deferred) {
            r.deferred = true;
            continue;
          }
          if (share.over) {
            r.failure = overLimit(r.maxBytes);
            continue;
          }
          if (share.failure != null) {
            r.failure = share.failure; // only the requests that wanted the bad output fail (N3)
            continue;
          }
          try {
            byte[] encoded = encodeUtxoMap(share.result);
            if (encoded.length > r.maxBytes) {
              r.failure = overLimit(r.maxBytes);
            } else {
              r.answer = encoded;
              memo = r;
            }
          } catch (RuntimeException undecodable) {
            r.failure = undecodable; // an output that cannot be served fails its query loudly
          }
        }
        // Cache only when no mutation landed mid-scan: a bumped storeGeneration means the entry
        // would be stamped with a generation no later query can ask for (stale-and-dead at best),
        // so skip the store rather than poison the single-entry cache slot. One entry, as before:
        // the batch's last answer.
        if (memo != null && storeGeneration == generation) {
          // memo.answer is never handed out itself (byAddress returns a copy), so it is shared.
          byAddressCache =
              new ByAddressAnswer(generation, memo.addressSetCbor.clone(), memo.answer);
        }
        return;
      } finally {
        utxoScanSingleFlight.release();
      }
    }
  }

  private static UtxoQueryLimitExceededException overLimit(int maxBytes) {
    return new UtxoQueryLimitExceededException(
        "GetUTxOByAddress CBOR response exceeds " + maxBytes + "-byte limit");
  }

  /**
   * Charge {@code entryBytes} to {@code s}; false (and {@code s} retired) if that exceeds its own
   * limit — the lone scan's rule — or the batch budget ({@link Remaining#admit}).
   */
  private static boolean charge(ByAddressShare s, long entryBytes, Remaining remaining) {
    if (s.bytes + entryBytes > s.maxBytes) {
      s.bytes += entryBytes;
      remaining.charged += entryBytes;
      remaining.over(s);
      return false;
    }
    s.bytes += entryBytes;
    return remaining.admit(s, entryBytes);
  }

  /** Every share wanting {@code who}'s output fails with {@code e} (N3: not the whole batch). */
  private static void failOwners(
      int[] who, ByAddressShare[] shares, Remaining remaining, RuntimeException e) {
    for (int o : who) {
      if (!shares[o].retired()) {
        remaining.fail(shares[o], e);
      }
    }
  }

  /**
   * The scan body of {@link #scanByAddressBatch}, filling each request's share. {@code net} is the
   * net effect of the layers over the settled store: the live head's volatile window, or a pin's
   * layers and undo log ({@link #byAddressAt}).
   */
  private void scanByAddressInto(
      Map<UtxoKey, UtxoLookup> net,
      AddressOwners owners,
      ByAddressShare[] shares,
      Remaining remaining) {
    // Base snapshot outputs paying a wanted address, excluding any spent — by a settled overlay
    // tombstone or a volatile-layer tombstone.
    if (tables != null) {
      scanTable(
          (input, value) -> {
            // Filter on the address first: the tombstone lookups and the UtxoKey allocation below
            // are skipped for every entry that pays no wanted address.
            int[] who = owners.ownersOf(MemPackTxOut.addressOf(value, networkId));
            if (who == null) {
              return;
            }
            if (overlay.lookup(input.txId(), input.index()) instanceof UtxoLookup.Tombstone) {
              return;
            }
            if (net.get(new UtxoKey(input.txId(), input.index())) instanceof UtxoLookup.Tombstone) {
              return;
            }
            byte[] outBytes;
            try {
              outBytes =
                MemPackTxOut.toConwayTxOut(
                    value, networkId, PlutusLanguageTag.SnapshotEra.DIJKSTRA, compactValueV3);
            } catch (RuntimeException unconvertible) {
              failOwners(who, shares, remaining, unconvertible);
              outBytes = null;
            }
            if (outBytes != null) {
              for (int o : who) {
                ByAddressShare s = shares[o];
                if (!s.retired() && charge(s, 36L + outBytes.length, remaining)) {
                  s.result.put(input, outBytes);
                }
              }
            }
            if (remaining.live == 0) {
              throw AllOverBudget.INSTANCE;
            }
          });
    } else if (base != null) {
      // Snapshot-less "genesis" net (e.g. magic-164): the genesis funds live in the off-heap base,
      // not a `tables` map. Same tombstone exclusion and address filter as the tables path; the
      // base stores raw Conway TxOut bytes (no MemPack re-encoding).
      base.forEach(
          (txId, ix, value) -> {
            int[] who = owners.ownersOf(addressOfConway(value));
            if (who == null) {
              return;
            }
            if (overlay.lookup(txId, ix) instanceof UtxoLookup.Tombstone) {
              return;
            }
            if (net.get(new UtxoKey(txId, ix)) instanceof UtxoLookup.Tombstone) {
              return;
            }
            Transaction.Input input = new Transaction.Input(txId, ix);
            for (int o : who) {
              ByAddressShare s = shares[o];
              if (!s.retired() && charge(s, 36L + value.length, remaining)) {
                s.result.put(input, value);
              }
            }
            if (remaining.live == 0) {
              throw AllOverBudget.INSTANCE;
            }
          });
    }
    // Settled post-snapshot creates (the overlay's live runs), excluding any volatile-layer spend.
    // Never throw IllegalStateException inside overlay.scanLive (W3-S300-2.1): the visitor only
    // retires shares; the limit failures are raised after the scan.
    overlay.scanLive(
        (key, txOut) -> {
          if (remaining.live == 0) {
            return;
          }
          // Filter on the address first: the volatile-net lookup and the key copy below are skipped
          // for every live entry that pays no wanted address.
          int[] who = owners.ownersOf(addressOfConway(txOut));
          if (who == null) {
            return;
          }
          if (net.get(new UtxoKey(Arrays.copyOf(key, 32), ixOf(key, 32)))
              instanceof UtxoLookup.Tombstone) {
            return;
          }
          Transaction.Input input = null;
          for (int o : who) {
            ByAddressShare s = shares[o];
            if (!s.retired() && charge(s, 36L + txOut.length, remaining)) {
              if (input == null) {
                input = inputOfKey(key);
              }
              s.result.put(input, txOut);
            }
          }
        });
    // Volatile (un-settled) creates paying a wanted address. A fold landing between the head
    // snapshot above and the overlay scan duplicates those entries across both layers — charge only
    // the delta when the key is already present, so the overlap is not double-counted.
    net.forEach(
        (k, v) -> {
          if (v instanceof UtxoLookup.Present p) {
            int[] who = owners.ownersOf(addressOfConway(p.value()));
            if (who == null) {
              return;
            }
            Transaction.Input input = new Transaction.Input(k.txId(), k.ix());
            for (int o : who) {
              ByAddressShare s = shares[o];
              if (s.retired()) {
                continue;
              }
              byte[] prev = s.result.put(input, p.value());
              long entryBytes = 36L + p.value().length - (prev == null ? 0L : 36L + prev.length);
              if (s.bytes + entryBytes > s.maxBytes) {
                remaining.over(s);
              } else {
                s.bytes += entryBytes;
                remaining.admit(s, entryBytes);
              }
            }
          }
        });
  }

  /**
   * {@code GetUTxOWhole}: the <em>complete</em> live UTxO, in the stock node's container form
   * (WS82) — streamed from the base store and the small overlay/volatile layers in one pass, so
   * memory stays bounded to the one output buffer plus the overlay/volatile window, never a second
   * full in-memory copy of the whole UTxO. Upstream itself flags this query "only suitable for
   * debug/testing" (bean's own {@code NodeQueryState#utxoWholeCbor} javadoc), precisely because a
   * materialise-then-sort-then-encode pass — the shape {@link #byAddress} and {@link #byTxIn} use
   * for their (query-bounded) results — would scale with the <em>whole</em> chain's live UTxO, many
   * millions of entries on mainnet.
   *
   * <p>{@link RawUtxoStore#build} sorts its index by the 40-byte {@code txId ‖ ix-BE} key at build
   * time — exactly the {@code Ord TxIn} order {@code encodeMap} needs ({@link UtxoKey#compareTo}
   * documents the same order backs the memtable/run merge, so no new sort invariant is introduced
   * here). So {@link #base}'s {@link RawUtxoStore#forEach} is already a sorted stream; only the
   * overlay's settled post-snapshot creates and the still-volatile window — bounded by chain
   * activity since the snapshot plus the rollback window, never by the whole UTxO's size — are
   * collected first (into one small sorted structure), then merged against that sorted base stream:
   * a classic two-way merge, one pass over the base, O(1) extra work per base entry (an overlay
   * lookup plus a volatile-net lookup — the same per-entry cost {@link #byAddress}'s own
   * snapshot-less-base branch already pays).
   *
   * <p>{@code null} (served as the empty map by the dispatcher) when there is no base store to
   * enumerate — a bare {@code tables}-only test fixture. Every production boot (snapshot or
   * from-genesis, {@code SnapshotUtxoStores#build}) always builds a {@link RawUtxoStore} base,
   * whose stored values are raw Conway {@code TxOut} CBOR regardless of source ({@code
   * RawUtxoBootstrap#fromTables} converts each MemPack value with {@code
   * MemPackTxOut.toConwayTxOut} during the build; the from-genesis path writes raw Conway bytes
   * directly) — the same value shape {@link #byAddress}'s base-scan branch already assumes.
   */
  public byte[] wholeCbor() {
    return wholeCbor(defaultMaxUtxoQueryBytes());
  }

  byte[] wholeCbor(int maxBytes) {
    if (base == null) {
      return null;
    }
    // T118 (ZD29): the same fence as byTxIn/byAddress - a scan that overlapped a below-frontier
    // restore may mix restored settled values with orphaned ones, so it is re-run, never served.
    while (true) {
      long fence = awaitRestoreQuiescent();
      try {
        byte[] scanned = wholeCborScan(maxBytes, () -> head.volatileNet());
        if (restoreEpoch == fence) {
          return scanned;
        }
      } catch (UtxoQueryLimitExceededException overBudget) {
        if (restoreEpoch == fence) {
          throw overBudget;
        }
        // the overrun may itself be torn - re-scan rather than fail
      }
    }
  }

  /**
   * One live UTxO entry of the {@link #wholeCbor} merge, before any response encoding: the raw
   * stored Conway TxOut CBOR at exactly one TXIN-ordered key.
   */
  private interface LiveEntrySink {
    void entry(byte[] txId, long ix, byte[] value);
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): stream every live entry in TXIN order (the same fence loop and
   * merge as {@link #wholeCbor}, but with a per-entry callback instead of the cli-form response
   * encoding, so the splice can MemPack-pack each output with bounded heap). The visitor's
   * exception aborts the scan: a pack failure refuses the query (re-scanned first when a restore
   * raced, exactly like an over-budget {@link #wholeCbor}).
   */
  public void scanLiveEntries(SnapshotUtxoView.LiveEntryVisitor visitor) {
    if (base == null) {
      return;
    }
    // T118 (ZD29): the same fence as wholeCbor — a scan that overlapped a below-frontier restore
    // may mix restored settled values with orphaned ones, so it is re-run, never served.
    while (true) {
      long fence = awaitRestoreQuiescent();
      try {
        scanLiveEntriesOnce(visitor, () -> head.volatileNet());
        if (restoreEpoch == fence) {
          return;
        }
      } catch (RuntimeException packFailed) {
        if (restoreEpoch == fence) {
          throw packFailed;
        }
        // the pack failure may itself be torn - re-scan rather than fail
      }
    }
  }

  /** One fenced {@link #scanLiveEntries} pass over the live head's volatile net. */
  private void scanLiveEntriesOnce(
      SnapshotUtxoView.LiveEntryVisitor visitor,
      java.util.function.Supplier<Map<UtxoKey, UtxoLookup>> netSource) {
    utxoScanSingleFlight.acquireUninterruptibly();
    try {
      Map<UtxoKey, UtxoLookup> net = netSource.get();
      TreeMap<UtxoKey, byte[]> extra = buildExtra(net, Integer.MAX_VALUE);
      forEachMergedEntry(
          net, extra, (txId, ix, value) -> visitor.entry(txId, ix, value));
    } finally {
      utxoScanSingleFlight.release();
    }
  }

  /**
   * The overlay/volatile {@code extra} map {@link #wholeCborScan} encodes: the overlay's settled
   * live entries (excluding any volatile-layer spend) plus the volatile layer's own creates — one
   * small sorted structure, bounded by chain activity since the snapshot and the rollback window,
   * never by the whole UTxO. The byte cap is the cli-form response budget ({@code
   * Integer#MAX_VALUE} collects everything for the entry scan, whose own section budget lives with
   * the caller).
   */
  private TreeMap<UtxoKey, byte[]> buildExtra(Map<UtxoKey, UtxoLookup> net, int maxBytes) {
    // Never throw IllegalStateException inside overlay.scanLive (which retries up to 17 times on
    // IllegalStateException — W3-S300-2.1); count bytes inside the callback and throw after it.
    TreeMap<UtxoKey, byte[]> extra = new TreeMap<>();
    long[] extraBytes = {0L};
    overlay.scanLive(
        (key, value) -> {
          if (extraBytes[0] > maxBytes) {
            return;
          }
          UtxoKey k = new UtxoKey(Arrays.copyOf(key, 32), ixOf(key, 32));
          if (!(net.get(k) instanceof UtxoLookup.Tombstone)) {
            extraBytes[0] += 36L + value.length;
            if (extraBytes[0] <= maxBytes) {
              extra.put(k, value);
            }
          }
        });
    if (extraBytes[0] > maxBytes) {
      throw new UtxoQueryLimitExceededException(
          "GetUTxOWhole CBOR response exceeds " + maxBytes + "-byte limit");
    }
    net.forEach(
        (k, v) -> {
          if (v instanceof UtxoLookup.Present p) {
            // Same fold-race overlap as byAddress: charge only the delta on overwrite.
            byte[] prev = extra.put(k, p.value());
            long entryBytes = 36L + p.value().length - (prev == null ? 0L : 36L + prev.length);
            if (extraBytes[0] + entryBytes > maxBytes) {
              throw new UtxoQueryLimitExceededException(
                  "GetUTxOWhole CBOR response exceeds " + maxBytes + "-byte limit");
            }
            extraBytes[0] += entryBytes;
          }
        });
    return extra;
  }

  /**
   * The merged TXIN-order walk both {@link #wholeCborScan} and {@link #scanLiveEntriesOnce} serve:
   * the settled base interleaved with the newer overlay/volatile {@code extra} entries (newer
   * wins at an exact key), spends skipped. The merge cursor is the same one {@link #wholeCbor}
   * encodes.
   */
  private void forEachMergedEntry(
      Map<UtxoKey, UtxoLookup> net, TreeMap<UtxoKey, byte[]> extra, LiveEntrySink sink) {
    ExtraCursor extraCursor = new ExtraCursor(extra.entrySet().iterator());
    base.forEach(
        (txId, ix, value) -> {
          while (extraCursor.has() && compareKey(extraCursor.key(), txId, ix) < 0) {
            UtxoKey extraKey = extraCursor.key();
            sink.entry(extraKey.txId(), extraKey.ix(), extraCursor.value());
            extraCursor.advance();
          }
          if (extraCursor.has() && compareKey(extraCursor.key(), txId, ix) == 0) {
            // The overlay/volatile layer's own (newer) value at this exact key. A base key that
            // is merely spent never reaches `extra` (scanLive skips tombstones; only a
            // resurrection would land here, impossible under the UTxO insert-once invariant) —
            // kept as a defensive "newer layer wins" rule, not a case this can actually reach
            // today.
            UtxoKey extraKey = extraCursor.key();
            sink.entry(extraKey.txId(), extraKey.ix(), extraCursor.value());
            extraCursor.advance();
            return;
          }
          if (overlay.lookup(txId, ix) instanceof UtxoLookup.Tombstone
              || net.get(new UtxoKey(txId, ix)) instanceof UtxoLookup.Tombstone) {
            return; // spent since the snapshot
          }
          sink.entry(txId, ix, value);
        });
    while (extraCursor.has()) {
      UtxoKey extraKey = extraCursor.key();
      sink.entry(extraKey.txId(), extraKey.ix(), extraCursor.value());
      extraCursor.advance();
    }
  }

  /**
   * The {@link #wholeCbor} stream. {@code netSource} yields the net effect of the layers over the
   * settled store, read inside the scan gate: the live head's volatile window, or a pin's layers and
   * undo log ({@link #wholeCborAt}).
   */
  private byte[] wholeCborScan(
      int maxBytes, java.util.function.Supplier<Map<UtxoKey, UtxoLookup>> netSource) {
    utxoScanSingleFlight.acquireUninterruptibly();
    try {
      Map<UtxoKey, UtxoLookup> net = netSource.get(); // the layers' net effect over the settled store

      TreeMap<UtxoKey, byte[]> extra = buildExtra(net, maxBytes);

      CborWriter out = new CborWriter();
      StreamedMapWriter sink = new StreamedMapWriter(out, maxBytes);
      forEachMergedEntry(
          net, extra, (txId, ix, value) -> emitUtxo(sink, txId, ix, value));
      sink.finish();
      return out.toByteArray();
    } finally {
      utxoScanSingleFlight.release();
    }
  }

  /**
   * Compare a merge-cursor key against a base entry without allocating a {@link UtxoKey} for the
   * base side: the same unsigned-txId-then-numeric-ix order {@link UtxoKey#compareTo} implements.
   */
  private static int compareKey(UtxoKey a, byte[] txId, long ix) {
    int c = Arrays.compareUnsigned(a.txIdReadOnly(), txId);
    return c != 0 ? c : Long.compare(a.ix(), ix);
  }

  /** One {@code { [txid, ix] => txOut }} entry, in the stock node's encoding (WS80/WS82). */
  private static void emitUtxo(StreamedMapWriter sink, byte[] txId, long ix, byte[] value) {
    if (sink.headerWritten) {
      // Past the buffering bound the entry streams straight into the response writer: the key
      // and the stock-encoded value with no joint temporary (byte-identical to joining first).
      int before = sink.writer().size();
      sink.writeHeaderAndKey(txId, Math.toIntExact(ix));
      writeServedTxOut(sink.writer(), txId, ix, value);
      sink.recordEntryBytes(sink.writer().size() - before);
      return;
    }
    byte[] txOut = servedTxOut(txId, ix, value);
    sink.add(txId, Math.toIntExact(ix), txOut);
  }

  /**
   * A sorted, mutable-position cursor over {@link #wholeCbor}'s small {@code extra} structure — a
   * thin wrapper so the merge loop can {@link #advance()} it from inside {@link RawUtxoStore
   * #forEach}'s per-entry callback without an unchecked array-of-generics workaround.
   */
  private static final class ExtraCursor {
    private final Iterator<Map.Entry<UtxoKey, byte[]>> it;
    private Map.Entry<UtxoKey, byte[]> current;

    ExtraCursor(Iterator<Map.Entry<UtxoKey, byte[]>> it) {
      this.it = it;
      advance();
    }

    boolean has() {
      return current != null;
    }

    UtxoKey key() {
      return current.getKey();
    }

    byte[] value() {
      return current.getValue();
    }

    void advance() {
      current = it.hasNext() ? it.next() : null;
    }
  }

  /**
   * Streams an {@code encodeMap} container (WS82): definite up to {@link
   * com.zw3rk.bean.ledger.conway.StockCbor#LENGTH_THRESHOLD} entries, indefinite above —
   * without collecting every entry first. Buffers at most {@code LENGTH_THRESHOLD + 1} already-
   * encoded entries (bounded, independent of the map's eventual size) to decide the header form
   * before any byte reaches the output; every later entry is written straight through.
   */
  private static final class StreamedMapWriter {
    private final CborWriter out;
    private final int maxBytes;
    private final List<byte[]> buffered = new ArrayList<>(StockCbor.LENGTH_THRESHOLD + 1);
    private boolean indefinite;
    private boolean headerWritten;
    private long payloadBytes;
    private long entriesCount;

    StreamedMapWriter(CborWriter out, int maxBytes) {
      this.out = out;
      this.maxBytes = maxBytes;
    }

    /** {@code entry} is one complete, pre-encoded {@code key ‖ value} CBOR pair. */
    void add(byte[] entry) {
      admit(entry.length);
      if (headerWritten) {
        out.writeEncoded(entry);
        return;
      }
      buffer(entry);
    }

    /**
     * Add one {@code { [txid, ix] => txOut }} entry without first joining the pair: the key prefix
     * encodes to a few dozen bytes, and once the map header is written both parts stream straight
     * into {@code out} with no joint copy. Byte-identical to joining first — the same key bytes,
     * the same value bytes, the same limit check.
     */
    void add(byte[] txId, int ix, byte[] txOut) {
      if (headerWritten) {
        // Past the buffering bound the key streams straight out: no CborWriter, no key array.
        admit(keyEncodedLength(txId, ix) + txOut.length);
        out.writeArrayHeader(2).writeBytes(txId).writeUInt(ix); // TxIn key
        out.writeEncoded(txOut);
        return;
      }
      CborWriter key = new CborWriter(43);
      key.writeArrayHeader(2).writeBytes(txId).writeUInt(ix); // TxIn key
      byte[] keyBytes = key.toByteArray();
      admit(keyBytes.length + txOut.length);
      byte[] entry = Arrays.copyOf(keyBytes, keyBytes.length + txOut.length);
      System.arraycopy(txOut, 0, entry, keyBytes.length, txOut.length);
      buffer(entry);
    }

    /** The response writer entries stream into once {@link #headerWritten} is set. */
    CborWriter writer() {
      return out;
    }

    /**
     * Write one {@code [txid, ix]} entry key straight into the response writer (the header is
     * already written). Counts the entry exactly as {@link #admit} would; the matching {@link
     * #recordEntryBytes} call afterwards folds the written bytes (key and value) into the limit.
     */
    void writeHeaderAndKey(byte[] txId, int ix) {
      entriesCount++;
      out.writeArrayHeader(2).writeBytes(txId).writeUInt(ix); // TxIn key
    }

    /**
     * Fold {@code entryLen} freshly written bytes (a key plus its value) into the limit, throwing
     * exactly as {@link #admit} would. The response is discarded on overflow either way, so
     * checking after the write (the length is only known once the value is encoded) is equivalent
     * to checking before it.
     */
    void recordEntryBytes(int entryLen) {
      payloadBytes += entryLen;
      long projectedBytes = (entriesCount > StockCbor.LENGTH_THRESHOLD ? 2L : 1L) + payloadBytes;
      if (projectedBytes > maxBytes || out.size() > maxBytes) {
        throw new UtxoQueryLimitExceededException(
            "GetUTxOWhole CBOR response exceeds " + maxBytes + "-byte limit");
      }
    }

    /**
     * The encoded length of the {@code [txid, ix]} TxIn key {@link #add} writes, computed from the
     * canonical shortest-form boundaries {@code CborWriter} implements (so the limit check in
     * {@link #admit} decides exactly as if the key had been encoded).
     */
    private static int keyEncodedLength(byte[] txId, int ix) {
      return 1 + uintLength(txId.length) + txId.length + uintLength(ix);
    }

    private static int uintLength(long v) {
      if (Long.compareUnsigned(v, 24L) < 0) {
        return 1;
      }
      if (Long.compareUnsigned(v, 0xFFL) <= 0) {
        return 2;
      }
      if (Long.compareUnsigned(v, 0xFFFFL) <= 0) {
        return 3;
      }
      return Long.compareUnsigned(v, 0xFFFFFFFFL) <= 0 ? 5 : 9;
    }

    /** Count one entry of {@code entryLen} bytes, refusing the response past {@code maxBytes}. */
    private void admit(int entryLen) {
      entriesCount++;
      payloadBytes += entryLen;
      long projectedBytes = (entriesCount > StockCbor.LENGTH_THRESHOLD ? 2L : 1L) + payloadBytes;
      if (projectedBytes > maxBytes || out.size() + entryLen > maxBytes) {
        throw new UtxoQueryLimitExceededException(
            "GetUTxOWhole CBOR response exceeds " + maxBytes + "-byte limit");
      }
    }

    /** Hold one entry for the header decision, flushing to the indefinite form past the bound. */
    private void buffer(byte[] entry) {
      buffered.add(entry);
      if (buffered.size() > StockCbor.LENGTH_THRESHOLD) {
        out.beginIndefiniteMap();
        headerWritten = true;
        indefinite = true;
        buffered.forEach(out::writeEncoded);
        buffered.clear();
      }
    }

    /**
     * Close the container: a {@code break} for the indefinite form, nothing for the definite one.
     */
    void finish() {
      if (headerWritten) {
        if (indefinite) {
          out.writeBreak();
        }
      } else {
        out.writeMapHeader(buffered.size());
        buffered.forEach(out::writeEncoded);
      }
      if (out.size() > maxBytes) {
        throw new UtxoQueryLimitExceededException(
            "GetUTxOWhole CBOR response exceeds " + maxBytes + "-byte limit");
      }
    }
  }

  /**
   * PERF-10: invalidate {@link #byAddress}'s memo. Called at the end of every mutator, never at the
   * start: stamping a scan with a generation the store has already left is harmless (the entry is
   * dead), whereas publishing a new generation before the mutation finished would let a concurrent
   * scan cache a torn read under it.
   */
  private void invalidateQueryCaches() {
    storeGeneration++;
  }

  /**
   * T118: park a lock-free reader until no below-frontier restore is in flight, returning the
   * quiescent (even) {@link #restoreEpoch} the caller must re-check after its query. Restores are
   * short and rare (one synchronized rollback at a time), so a bounded spin here never starves; the
   * rollback thread itself never calls this (it OWNS the fence), so there is no self-deadlock — and
   * a test hook running inside the restore must not call a fenced reader either.
   */
  private long awaitRestoreQuiescent() {
    long epoch = restoreEpoch;
    int spins = 0;
    while ((epoch & 1) != 0) {
      if ((spins++ & 0xFF) == 0) {
        Thread.yield();
      } else {
        Thread.onSpinWait();
      }
      epoch = restoreEpoch;
    }
    if (restoreIncomplete) {
      throw new IllegalStateException(
          "UTxO view unavailable: a below-frontier restore failed part-way; retry rollbackTo");
    }
    return epoch;
  }

  // ------------------------------------------------------- HC21 point pins

  /**
   * HC21: pin the UTxO exactly at {@code point}, whose hash-exact immutable handle is {@code
   * handle} (from {@code MultiForkUtxoSink.handleAt}, under the sink's monitor). The pin keeps
   * answering {@code point} however this store settles afterwards: {@link UtxoPinRegistry} logs,
   * per pin, the pin's own answer for every key a later fold overwrites from a block above the
   * pin's threshold, before the write. Empty when the handle does not read through this store's
   * {@link #settledBacking()}, when a restore is incomplete, or when the settled store already
   * holds writes above {@code point} (the flushed frontier or a running fold is past it — e.g. the
   * runs a realign restart left ahead of the chain).
   */
  public Optional<UtxoPin> pin(LedgerPoint point, LedgerHandle handle) {
    if (point == null || handle == null || !handle.readsThrough(settled) || restoreIncomplete) {
      return Optional.empty();
    }
    return pins.register(this, point, handle);
  }

  /** HC21 metrics: the number of open pins. */
  public int pinCount() {
    return pins.count();
  }

  /** HC21 metrics: the undo-log entries all open pins hold together. */
  public long pinLogEntries() {
    return pins.logEntries();
  }

  /** HC21 metrics: an estimate of the heap those undo-log entries take, in bytes. */
  public long pinLogBytes() {
    return pins.logBytes();
  }

  /**
   * HC21 observability: the fold-written keys the pin registry has examined since construction,
   * cumulative. Zero while no fold ever wrote above an open pin's threshold — the "no pin, no log
   * work" property.
   */
  public long pinFoldKeysExamined() {
    return pins.keysExamined();
  }

  /**
   * HC21: the selected chain was cut back to {@code forkPoint} (a rollback or realign). Every pin
   * whose point lies above it is now off the chain the store will settle, so its threshold drops to
   * {@code forkPoint}'s slot: from then on every settled write above that slot is logged for it.
   */
  public void lowerPinThresholds(LedgerPoint forkPoint) {
    if (forkPoint != null) {
      pins.lowerThresholds(forkPoint);
    }
  }

  /** {@code GetUTxOByTxIn} at a pin: each queried key resolved through the pin, one by one. */
  byte[] byTxInAt(SettledUtxoPin pin, byte[] txInSetCbor) {
    pin.checkUsable();
    Set<Transaction.Input> wanted = decodeTxInSet(txInSetCbor);
    Map<Transaction.Input, byte[]> result = new LinkedHashMap<>();
    try {
      for (Transaction.Input w : wanted) {
        if (pin.exact(new UtxoKey(w.txIdReadOnly(), w.index())) instanceof UtxoLookup.Present p) {
          result.put(w, p.value());
        }
      }
    } catch (RuntimeException readFailed) {
      pin.checkUsable(); // a read torn by an invalidating reset reports the invalidation
      throw readFailed;
    }
    pin.checkUsable();
    return encodeUtxoMap(result);
  }

  /**
   * HC21 F8.3 / R3-2: how many times a pinned scan runs before it fails with {@link
   * UtxoPinScanContendedException}. A fold that logs new priors while a scan runs makes the scan
   * run again; under a steady fold (catch-up) that could go on for as long as blocks settled. No
   * attempt holds folds off (R3-2: a held fold stalls block adoption for one whole scan); between
   * attempts the scan backs off ({@link #PIN_SCAN_BACKOFF_MS} doubling), so a fold cadence slower
   * than the scan lets a later attempt through.
   */
  static final int PIN_SCAN_ATTEMPTS = 4;

  /** HC21 R3-2: the first back-off between pinned scan attempts, doubled after each. */
  static final long PIN_SCAN_BACKOFF_MS = 25;

  /**
   * {@code GetUTxOByAddress} at a pin: one lone scan (never coalesced with the live head's scans,
   * whose layers differ) over the settled store corrected by the pin's net, under the same
   * single-flight gate and the same per-request byte accounting as a live scan. Re-run when the
   * pin's undo log grew during the scan, so a fold racing the scan is never served; after {@link
   * #PIN_SCAN_ATTEMPTS} such runs it fails ({@link UtxoPinScanContendedException}).
   */
  byte[] byAddressAt(
      SettledUtxoPin pin,
      byte[] addressSetCbor,
      int maxBytes,
      java.util.function.BooleanSupplier clientOpen) {
    pin.checkUsable();
    AddressSet wanted = decodeAddressSet(addressSetCbor);
    if (wanted.isEmpty()) {
      return encodeUtxoMap(Map.of());
    }
    AddressOwners owners = AddressOwners.of(List.of(wanted));
    for (int attempt = 1; attempt <= PIN_SCAN_ATTEMPTS; attempt++) {
      if (clientOpen != null && !clientOpen.getAsBoolean()) {
        throw new ByAddressBatcher.QueryAbandonedException(
            "GetUTxOByAddress at a pinned point dropped: the client went away");
      }
      pin.checkUsable();
      byte[] answer = byAddressAttempt(pin, owners, maxBytes);
      if (answer != null) {
        return answer;
      }
      backOff(attempt);
    }
    throw contended("GetUTxOByAddress", pin);
  }

  /** R3-2: wait before the next pinned scan attempt (none after the last). */
  private static void backOff(int attempt) {
    if (attempt >= PIN_SCAN_ATTEMPTS) {
      return;
    }
    try {
      Thread.sleep(PIN_SCAN_BACKOFF_MS << (attempt - 1));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ByAddressBatcher.QueryAbandonedException("a pinned scan was interrupted");
    }
  }

  private static UtxoPinScanContendedException contended(String query, SettledUtxoPin pin) {
    return new UtxoPinScanContendedException(
        query
            + " at the pinned point "
            + pin.point()
            + ": a settle logged into the pin during each of "
            + PIN_SCAN_ATTEMPTS
            + " attempts; ask again");
  }

  /**
   * One pinned by-address scan; {@code null} when a fold logged new priors while it ran (the scan
   * may have seen its writes).
   */
  private byte[] byAddressAttempt(SettledUtxoPin pin, AddressOwners owners, int maxBytes) {
    long version = pin.logVersion();
    ByAddressShare share = new ByAddressShare(0, maxBytes);
    utxoScanSingleFlight.acquireUninterruptibly();
    try {
      Map<UtxoKey, UtxoLookup> net = pin.scanNet();
      // For a pin the test hook runs after the net is built: the window a racing fold lands in.
      Runnable hook = byAddressScanHookForTest;
      if (hook != null) {
        hook.run();
      }
      ByAddressShare[] shares = {share};
      try {
        scanByAddressInto(net, owners, shares, new Remaining(shares, maxBytes));
      } catch (AllOverBudget everyShareRetired) {
        // the one share is retired; the rest of the scan cannot change its answer
      }
    } catch (RuntimeException scanFailed) {
      pin.checkUsable();
      throw scanFailed;
    } finally {
      utxoScanSingleFlight.release();
    }
    if (pin.logVersion() != version) {
      return null; // a fold logged new priors mid-scan: the scan may have seen its writes
    }
    pin.checkUsable();
    if (share.over) {
      throw overLimit(maxBytes);
    }
    if (share.failure != null) {
      throw share.failure;
    }
    byte[] encoded = encodeUtxoMap(share.result);
    if (encoded.length > maxBytes) {
      throw overLimit(maxBytes);
    }
    return encoded;
  }

  /**
   * {@code GetUTxOWhole} at a pin: the {@link #wholeCbor} stream over the settled store corrected
   * by the pin's net; re-run when the pin's undo log grew during the scan, and failed ({@link
   * UtxoPinScanContendedException}) after {@link #PIN_SCAN_ATTEMPTS}. {@code null} without a base
   * store, as {@link #wholeCbor}.
   */
  byte[] wholeCborAt(SettledUtxoPin pin, int maxBytes) {
    pin.checkUsable();
    if (base == null) {
      return null;
    }
    for (int attempt = 1; attempt <= PIN_SCAN_ATTEMPTS; attempt++) {
      byte[] scanned = wholeAttempt(pin, maxBytes);
      if (scanned != null) {
        return scanned;
      }
      pin.checkUsable();
      backOff(attempt);
    }
    throw contended("GetUTxOWhole", pin);
  }

  /** One pinned whole-UTxO scan; {@code null} to re-run (see {@link #byAddressAttempt}). */
  private byte[] wholeAttempt(SettledUtxoPin pin, int maxBytes) {
    long version = pin.logVersion();
    byte[] scanned;
    try {
      scanned =
          wholeCborScan(
              maxBytes,
              () -> {
                Map<UtxoKey, UtxoLookup> net = pin.scanNet();
                Runnable hook = wholeScanHookForTest;
                if (hook != null) {
                  hook.run(); // the window a racing fold lands in
                }
                return net;
              });
    } catch (UtxoQueryLimitExceededException overBudget) {
      if (pin.logVersion() != version) {
        return null; // the overrun may itself be torn - re-scan rather than fail
      }
      pin.checkUsable();
      throw overBudget;
    } catch (RuntimeException scanFailed) {
      pin.checkUsable();
      throw scanFailed;
    }
    if (pin.logVersion() != version) {
      return null;
    }
    pin.checkUsable();
    return scanned;
  }

  // ------------------------------------------------------- block application

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    applyBlock(point, rawBlock, List.of());
  }

  /**
   * Apply a ranking block <b>together with the transactions of the Leios Endorser Block it
   * applies</b> ({@code endorserBlockTxBodies} — the raw Conway-shaped tx bodies the RB
   * announces/certifies, fetched by hash over the Leios protocol). This is the follow-path seam
   * that closes the from-genesis UTxO Leios gap (#129): on magic-164 a spend can live <em>only</em>
   * in an EB (present in no ranking block's {@code tx_bodies}), so applying the RB alone leaves the
   * input unspent and bean forges a double-spend — see {@link UtxoBlockDiff#of(ConwayBlockBody,
   * List)}. Callers that do not fetch EBs (e.g. {@code --leios-wire none}) pass an empty list and
   * get the prior RB-only behaviour exactly.
   */
  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    BlockView block = BlockView.decode(rawBlock);
    if (block.isConway() || block.isDijkstra()) {
      // Fold the block's Conway-shaped transactions. A Dijkstra arm-8 block is either the legacy
      // segregated ranking block (four Conway segments + two cert segments that carry no UTxO) or
      // the CIP-176 non-segregated body — ConwayShapedBody handles both, so query utxo is served on
      // a Dijkstra net (e.g. magic-164). The ranking block's OWN txs live here; the Endorser
      // Block's
      // txs arrive via the parameter above.
      apply(point, ConwayShapedBody.of(block), endorserBlockTxBodies);
    }
    // else: pre-Conway / unknown era — nothing to apply.
  }

  /**
   * Fast-restart parallel-replay seam (part 3): apply a block whose UTxO forward diff was
   * precomputed off the fold thread. When the precompute succeeded the diff is applied directly
   * (byte-identical to {@link #applyBlock} — the diff is the same {@link UtxoBlockDiff#of} map); a
   * {@code null} diff on a decoded carrier is a genuine pre-Conway / unknown-era no-op (matching
   * {@link #applyBlock}); a {@code !decoded} carrier re-decodes via {@link #applyBlock},
   * reproducing the serial path exactly.
   */
  @Override
  public void applyDecoded(com.zw3rk.bean.consensus.runtime.PreDecodedBlock pre) {
    if (!pre.decoded()) {
      applyBlock(pre.point(), pre.rawBlock(), pre.endorserBlockTxBodies());
      return;
    }
    if (pre.utxoDiff() != null) {
      applyDiff(pre.point(), pre.utxoDiff());
    }
  }

  /**
   * Apply a decoded block as a new volatile layer; settle the prefix that has fallen ≥k deep into
   * the overlay runs on the flush cadence (which keeps {@link #head}/{@link #volatilePoints}
   * bounded to the rollback window).
   */
  public synchronized void apply(LedgerPoint point, ConwayBlockBody body) {
    apply(point, body, List.of());
  }

  /**
   * Apply a decoded ranking block AND its Endorser Block's transactions as one volatile layer (the
   * EB spends/creates fold in after the RB's own — see {@link UtxoBlockDiff#of(ConwayBlockBody,
   * List)}). {@code endorserBlockTxBodies} is empty for a plain RB (or a caller that does not fetch
   * EBs), reproducing the prior single-argument behaviour byte-for-byte.
   */
  synchronized void apply(
      LedgerPoint point, ConwayBlockBody body, List<byte[]> endorserBlockTxBodies) {
    applyDiff(point, UtxoBlockDiff.of(body, endorserBlockTxBodies));
  }

  /**
   * Apply a <b>precomputed</b> forward diff (the fast-restart parallel-replay seam, part 3): the
   * exact {@link UtxoBlockDiff#of(ConwayBlockBody, List)} map the serial {@link #apply} would
   * build, decoded off the fold thread. Byte-identical to {@link #apply} — same idempotency guard,
   * same {@code head.apply}, same settle cadence — only the pure decode+hash of the diff was lifted
   * off this thread. Package-visible; {@link SnapshotUtxoLsm} publishes this via {@link
   * #applyDecoded}.
   */
  synchronized void applyDiff(LedgerPoint point, Map<UtxoKey, UtxoLookup> diff) {
    // Idempotent per point: ignore a block at or before the point we've already applied — this is
    // the catch-up→live overlap / batch re-fetch re-delivering blocks we already folded (the same
    // re-delivery that #G1 taught us to expect on the header path).
    LedgerPoint at = currentPoint;
    if (at != null && point.slot() <= at.slot()) {
      // DEF-3: the guard compares slots, but LedgerPoint carries a hash. A DIFFERENT block at the
      // CURRENT slot with no intervening rollbackTo is not re-delivery — it is a multi-leader slot
      // being folded without the fork switch that must precede it (a fork switch calls rollbackTo,
      // which moves currentPoint back below this slot, so the legitimate path never reaches here).
      // Silently discarding it would let a wrong tip persist unseen; fail loud instead.
      if (point.slot() == at.slot() && !point.equals(at)) {
        throw new IllegalStateException(
            "applyDiff: a different block at the current slot ("
                + point
                + " vs already-applied "
                + at
                + ") with no intervening rollbackTo — same-slot fork folded without a switch");
      }
      // The same hash-blindness one slot down. An EARLIER block is normally the catch-up→live
      // overlap re-delivering what we already folded, and that tolerance is load-bearing — but the
      // slot test alone cannot tell it from a block we have NEVER applied, whose spends and creates
      // are then lost for good while the chain advances over the hole. Measured on magic-164
      // 2026-09-15: the node sat at the correct tip with 974 UTxOs/2997.465571 ADA at one address
      // against the chain's 961/2963.219399, having never applied tx 7dd69ce2e576… of block 34685 —
      // it still held that tx's 3.511028 ADA input and lacked the 3.345967 ADA output (the
      // difference is exactly the 165061 fee). A certified EB later spent the output we did not
      // have, and the node has reported DISAGREEMENT ever since.
      //
      // Adjudicate with the state we already keep. Within the rollback window every point we
      // folded is in volatilePoints or still carries a pre-image in the undo log, so absence there
      // means novel. Below that window we genuinely cannot tell, so those stay skipped rather than
      // turning ordinary deep catch-up into a crash loop.
      if (point.slot() < at.slot() && withinRollbackWindow(point) && !alreadyApplied(point)) {
        throw new IllegalStateException(
            "applyDiff: a block at an earlier slot ("
                + point
                + ", current "
                + at
                + ") that this overlay never applied — not re-delivery but UTxO loss; a fork"
                + " switch must call rollbackTo before its blocks fold");
      }
      return;
    }
    // Pre-image capture for below-frontier rollback (see #undoLog): the value each touched key had
    // BEFORE this block. head.lookup here is the value at the parent point, which equals the
    // settled
    // value just before this block folds (every earlier block folds first), so replaying it
    // restores
    // the settled backing exactly. Cheap (a handful of lookups per block) and off the query path.
    Map<UtxoKey, UtxoLookup> preImage = new HashMap<>(Math.max(4, diff.size() * 2));
    for (UtxoKey k : diff.keySet()) {
      preImage.put(k, head.lookup(k));
    }
    // F2: the block's net live-count delta joins the count with the layer, keyed by point —
    // skipped entirely with the trace off (no per-block counting).
    if (countLive) {
      long delta = layerDelta(diff, preImage);
      volatileDeltas.put(point, delta);
      liveUtxoCount += delta;
    }
    head = head.apply(diff, point.slot());
    volatilePoints.addLast(point);
    volatileUndo.put(point.slot(), preImage);
    currentPoint = point;
    if (++sinceFlush >= flushEvery && volatilePoints.size() > maxHistory) {
      // S-UTXO-STAGE: decide the settle target by INSPECTION, then fold, then move the
      // bookkeeping. foldThrough is the failure-capable step (it flushes the overlay, and an
      // mmap/IO fault surfaces as UncheckedIOException); draining volatilePoints and moving the
      // pre-images into the undo-log BEFORE it meant a throw left the blocks recorded as folded
      // while they were still only volatile — phantom undo entries that evict real ones at the
      // undoBound, and a volatile window that can never settle them again. MultiForkUtxoSink's
      // persistUpTo already folds first; this is the same order.
      int settleCount = volatilePoints.size() - maxHistory;
      List<LedgerPoint> foldedNow = new ArrayList<>(settleCount); // oldest → newest, PEEKED
      Iterator<LedgerPoint> oldest = volatilePoints.iterator();
      for (int i = 0; i < settleCount; i++) {
        foldedNow.add(oldest.next()); // now ≥ k deep — settled, fold it into the runs
      }
      LedgerPoint settleUpTo = foldedNow.get(settleCount - 1);
      head = head.foldThrough(settleUpTo.slot()); // may throw — nothing has moved yet
      for (int i = 0; i < settleCount; i++) {
        volatilePoints.removeFirst();
      }
      recordFoldedUndo(foldedNow); // move the folded blocks' pre-images into the undo-log
      settledPoint = settleUpTo;
      try {
        overlay.compactOnce(); // bounded; a background compactor is a later refinement
      } catch (IOException e) {
        throw new UncheckedIOException("compacting the UTxO overlay failed", e);
      }
      // Only write the checkpoint when this fold actually advanced the durable frontier to this
      // point — i.e. the checkpoint slot equals the overlay's highestFlushedSlot (the exact {@link
      // #loadCheckpoint} consistency condition). Since Option C's persistUpTo can leave the flushed
      // frontier AHEAD of settledPoint after an ahead-runs realign, a fold BELOW that frontier must
      // not write a below-frontier (inconsistent) checkpoint — which would self-heal to genesis on
      // the next restart. It re-anchors memory (foldThrough above) but leaves the last consistent
      // checkpoint until the frontier converges. In normal operation settleUpTo is always above the
      // frontier, so this always writes (behaviour-preserving).
      if (settleUpTo.slot() == overlay.highestFlushedSlot()) {
        checkpoint(settledPoint);
      }
      sinceFlush = 0;
    }

    invalidateQueryCaches();
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    boolean volatileTarget = volatilePoints.stream().anyMatch(p -> p.equals(point));
    boolean settledTarget = settledPoint != null && point.equals(settledPoint);
    boolean baseTarget = basePoint != null && point.equals(basePoint);
    // A folded block is still restorable while its pre-image sits in the (contiguous, newest-first)
    // undo-log — so if the target is there, every fold above it is too and the value-undo is
    // complete.
    boolean foldedTarget = undoLog.stream().anyMatch(u -> u.point().equals(point));
    if (!volatileTarget && !settledTarget && !baseTarget && !foldedTarget) {
      return; // not a real point in our reach — a non-block slot, or a reorg deeper than the
      // undo-log (never honest Praos); the ChainDb is the authority there.
    }
    boolean belowFrontier = settledPoint != null && point.slot() < settledPoint.slot();
    // Rolling all the way back to the snapshot base BELOW the fold frontier is a whole-chain
    // re-anchor (massively > k): the correct state at the base IS the pristine snapshot, so
    // hard-reset
    // the overlay rather than value-undo every fold (which the undo-log may not reach that deep).
    if (baseTarget && !foldedTarget && !settledTarget && belowFrontier) {
      reset(point);
      return;
    }
    // Volatile window: drop every layer above the target (a chain walk) — this restores
    // spent-then-orphaned base/settled UTxOs and removes created-then-orphaned ones for the &lt;k
    // part. Computed first but published only once the settled backing below is whole again
    // (T118): publishing the truncated head before the below-frontier restore finished let
    // lock-free readers mix restored values for replayed keys with the orphaned branch's folded
    // values for not-yet-replayed keys.
    LedgerHandle truncated = head.truncateTo(point.slot());
    while (!volatilePoints.isEmpty() && volatilePoints.peekLast().slot() > point.slot()) {
      volatilePoints.removeLast();
    }
    volatileUndo.keySet().removeIf(slot -> slot > point.slot()); // shed orphaned pre-images
    // F2: shed the dropped layers' deltas — the live view above the target leaves the count.
    // Skipped with the trace off (no per-block counting; the delta map stays empty).
    if (countLive) {
      liveUtxoCount -= shedVolatileDeltasAbove(point.slot());
    }
    if (belowFrontier) {
      // Fence the restore for lock-free readers (T118): the epoch goes odd BEFORE the first
      // memtable write and even only after the truncated head is published, so a racing query
      // either spins or fails its post-query epoch check and retries — it never resolves a
      // half-restored settled backing against either head. On a throw the head stays unpublished
      // and the undo-log is intact (stage-then-commit), so a retried rollbackTo replays everything
      // (T14's failure recovery).
      restoreEpoch++;
      boolean restored = false;
      try {
        // F2: the replay restores the settled backing to its state at the target, so the
        // live count drops the replayed folds' contributions (their deltas leave the undo log).
        // With the trace off every recorded delta is zero, so this subtracts nothing.
        liveUtxoCount -= restoreSettledBelowFrontier(point);
        restored = true;
      } finally {
        if (restored) {
          head = truncated;
          restoreIncomplete = false;
        }
        // On a throw the gate was already raised by restoreSettledBelowFrontier iff the backing was
        // mutated (ZD119); a pre-mutation failure leaves the view intact and ungated.
        restoreEpoch++;
      }
    } else {
      head = truncated;
    }
    currentPoint = point;
    invalidateQueryCaches();
  }

  /**
   * Move the pre-images of the just-folded blocks into {@link #undoLog}, bounding it to {@link
   * #undoBound}. Called at every fold site ({@link #applyDiff}, {@link #persistUpTo}) so the log is
   * a faithful, contiguous record of the settled folds within the deepest restorable rollback.
   */
  private void recordFoldedUndo(List<LedgerPoint> foldedNow) {
    for (LedgerPoint bp : foldedNow) { // oldest → newest
      Map<UtxoKey, UtxoLookup> pre = volatileUndo.remove(bp.slot());
      // F2: the folded block's delta moves into the undo log with its pre-images (a
      // below-frontier replay subtracts exactly what the fold added). No pre-images (a fold of
      // layers the adoptHandle-mode follower applied, e.g. via persistUpTo) records nothing —
      // those folds are outside the value-undo window, as before. With the trace off there is
      // no delta bookkeeping at all: the value-undo still records (with a zero delta, never
      // consumed for counting when off) and the missing-delta checks are skipped.
      Long delta = countLive ? volatileDeltas.remove(bp) : null;
      if (pre != null) {
        if (delta == null && countLive) {
          throw new IllegalStateException(
              "recordFoldedUndo: no live-count delta for folded block " + bp);
        }
        undoLog.addLast(new FoldUndo(bp, pre, delta != null ? delta : 0L));
      } else if (delta != null) {
        throw new IllegalStateException(
            "recordFoldedUndo: live-count delta without pre-images for " + bp);
      }
    }
    while (undoLog.size() > undoBound) {
      undoLog.removeFirst(); // drop folds older than the deepest rollback we promise to value-undo
    }
  }

  /**
   * Undo the settled folds above {@code target} (newest→oldest), restoring each folded key to its
   * pre-fold value so the settled backing reads exactly its state at {@code target}, then re-anchor
   * {@link #settledPoint} there. The caller has guaranteed {@code target} is still in {@link
   * #undoLog} (or is the settled/volatile boundary), so the log covers every fold above it.
   *
   * <p><b>Stage-then-commit (DEF-2 window (a)).</b> The folds are PEEKED, never popped, until every
   * staged key has been applied: a throw while staging mutates nothing, and a throw mid-apply
   * leaves the undo-log intact, so a retried {@code rollbackTo} replays everything (the
   * already-applied prefix is idempotent). Popping first would lose the popped fold's remaining
   * keys forever — the retry would then "succeed" while serving a silently wrong UTxO.
   */
  /**
   * @return the live-count delta the replayed folds had contributed (their {@link FoldUndo}
   *     deltas), so the caller can subtract exactly what the folds added.
   */
  private long restoreSettledBelowFrontier(LedgerPoint target) {
    // Stage: collect the pre-images to replay, walking newest→oldest. A plain put lets a LATER put
    // (an OLDER fold) win for a key several folds touched — exactly the value the sequential
    // newest→oldest replay left last, i.e. the key's value at the target.
    Map<UtxoKey, UtxoLookup> staged = new LinkedHashMap<>();
    long replayedDelta = 0;
    int consumed = 0;
    for (Iterator<FoldUndo> it = undoLog.descendingIterator(); it.hasNext(); ) {
      FoldUndo u = it.next();
      if (u.point().slot() <= target.slot()) {
        break;
      }
      staged.putAll(u.prior());
      replayedDelta += u.delta();
      consumed++;
    }
    // DEF-2 window (b): before the first memtable write, durably publish the restore-intent
    // marker. The restore is memtable-only — a crash before the runs + checkpoint re-converge
    // leaves disk = pre-rollback runs + a checkpoint at the ORPHANED frontier, a pair the
    // loadCheckpoint guard cannot tell from a healthy resume; the marker makes the reopen heal
    // instead. A marker write failure aborts the rollback (safer than an unprotected restore).
    // A memory-only store (no pointFile) skips it — window (b) needs a durable reopen to matter.
    if (pointFile != null) {
      writeRestoreMarker(target);
    }
    // HC21: the restore rewrites folded keys back to the target with no block to attribute them to,
    // which no pin's undo log can follow — invalidate the pins before the first write.
    pins.invalidateAll("a below-frontier restore to " + target);
    // From here on the backing is mutated: a throw leaves it half-restored (ZD119).
    restoreIncomplete = true;
    // Apply: restoreSettled's three cases are decided AT APPLY TIME (the Absent branch consults
    // the live memtable), on the precomputed MAP — never re-derived per fold.
    for (Map.Entry<UtxoKey, UtxoLookup> e : staged.entrySet()) {
      if (restoreReplayKeyHookForTest != null) {
        restoreReplayKeyHookForTest.run();
      }
      restoreSettled(e.getKey(), e.getValue(), target.slot());
    }
    // Commit: every apply succeeded — only now consume the folds and re-anchor the frontier.
    for (int i = 0; i < consumed; i++) {
      undoLog.removeLast();
    }
    settledPoint = target;
    return replayedDelta;
  }

  /**
   * Restore the settled backing so a lookup of {@code k} yields {@code prior} again — the inverse
   * of a fold. A prior {@link UtxoLookup.Present} re-{@code put}s the value (shadowing the folded
   * run entry via the memtable, which always wins a lookup); a {@link UtxoLookup.Tombstone}
   * re-{@code delete}s (restores the earlier spend); a {@link UtxoLookup.Absent} (a folded create
   * being reverted) drops the entry if still unflushed, else tombstones it — a non-base tombstone
   * reads as absent everywhere and is dropped at oldest-level compaction by the base floor.
   */
  private void restoreSettled(UtxoKey k, UtxoLookup prior, long slot) {
    switch (prior) {
      case UtxoLookup.Present p -> overlay.put(k.txIdReadOnly(), k.ix(), p.value(), slot);
      case UtxoLookup.Tombstone t -> overlay.delete(k.txIdReadOnly(), k.ix(), slot);
      // S-FLUSH twin: spend through overlay.delete, which removes a memtable Present only when
      // it was written above the flushed frontier. This used to test memtable Present itself and
      // removeUnflushed it, but a Present can also sit over a copy in a run (a flush that
      // published its run without dropping the memtable), and removing it uncovered that copy.
      case UtxoLookup.Absent a -> overlay.delete(k.txIdReadOnly(), k.ix(), slot);
    }
  }

  /** The chain point the live overlay is current at. */
  public LedgerPoint currentPoint() {
    return currentPoint;
  }

  /**
   * Rewind the overlay's <b>applied point</b> back to {@code resumePoint} so a re-followed window
   * is actually re-applied rather than silently skipped (#74). On a restart the durable chain-store
   * tip can lag the overlay's persisted point — the volatile (&lt;k) blocks above the chain store's
   * tip were lost while the overlay checkpoint ran ahead. The follower then correctly re-follows
   * from the EARLIER (by slot) point, but {@link #apply}'s idempotency guard would skip every block
   * whose slot is ≤ the overlay's (ahead) {@link #currentPoint} — so the outputs created in that
   * window are never re-added (a real 10,000-ADA funding UTxO went missing from {@code query utxo}
   * this way, root-caused live on magic-164, 2026-06-25).
   *
   * <p>Realigning drops the volatile layers above {@code resumePoint} ({@link
   * LedgerHandle#truncateTo}, a chain walk — no value-undo) and resets {@link #currentPoint} to it,
   * so re-applying the window's blocks is not skipped. The durable settled runs are left untouched:
   * re-applying a window block re-{@code put}s its creates and re-tombstones its spends, both
   * idempotent in the LSM, so the runs converge to the same state. <b>This only ever moves the
   * applied point BACKWARD</b> — realigning to a point at or above the current tip is a no-op (it
   * must never advance forward, which would re-open the very gap it closes).
   *
   * @return {@code true} if the overlay had to rewind (it was ahead of {@code resumePoint}), so the
   *     caller can log that a gapped overlay was healed; {@code false} when nothing changed.
   */
  @Override
  public synchronized boolean realignTo(LedgerPoint resumePoint) {
    LedgerPoint at = currentPoint;
    if (resumePoint == null || at == null || resumePoint.slot() >= at.slot()) {
      return false; // never advance forward — only rewind a point that raced ahead
    }
    head = head.truncateTo(resumePoint.slot()); // drop the volatile layers above the resume point
    while (!volatilePoints.isEmpty() && volatilePoints.peekLast().slot() > resumePoint.slot()) {
      volatilePoints.removeLast();
    }
    volatileUndo.keySet().removeIf(slot -> slot > resumePoint.slot()); // shed dropped pre-images
    // F2: the dropped layers leave the live count (the settled runs are untouched).
    // Skipped with the trace off (no per-block counting; the delta map stays empty).
    if (countLive) {
      liveUtxoCount -= shedVolatileDeltasAbove(resumePoint.slot());
    }
    currentPoint = resumePoint;
    // AD15: the recovered lineage describes the chain up to the ahead checkpoint; the overlay now
    // sits at resumePoint, so keep only the ancestors through it.
    recoveredLineage =
        recoveredLineage.stream().filter(q -> q.slot() <= resumePoint.slot()).toList();
    // The settled point cannot exceed the live point any more than it did; if it raced ahead of the
    // resume point too (it was folded+flushed past the chain store's durable tip), pull it back so
    // the next flush re-folds from the resume point rather than believing it is already settled.
    if (settledPoint != null && settledPoint.slot() > resumePoint.slot()) {
      settledPoint = resumePoint;
    }
    invalidateQueryCaches();
    return true;
  }

  /** The durable resume point — the highest block flushed into the overlay's runs (or the base). */
  public LedgerPoint resumePoint() {
    return settledPoint;
  }

  /**
   * The shared settled backing (overlay over base/tables) — the anchor a multi-fork follower (an
   * {@code com.zw3rk.bean.storage.MultiForkUtxo}, L2.3 C1) roots its per-candidate {@link
   * LedgerHandle}s on, so every candidate reads the same settled UTxO beneath its volatile layers.
   */
  public SettledStore settledBacking() {
    return settled;
  }

  /**
   * The slot of the highest block whose changes are durably flushed into the settled LSM runs — the
   * frontier of the {@link #settledBacking()} a multi-fork gate validates certified EBs against
   * (#131). Monotonic (advanced only via {@code Math.max} on each flush); {@code -1} before
   * anything is flushed; reset to {@code -1} by {@link #reset}.
   *
   * <p><b>Deliberately distinct from {@link #resumePoint()} after a {@link #realignTo} rewind.</b>
   * {@code realignTo} is pointer-only: it pulls {@link #settledPoint} (and {@link #currentPoint})
   * back to the chain-store tip but LEAVES the durable runs at their ahead net state (no
   * value-undo). So after a {@code REALIGN_TO_TIP} restart {@code resumePoint().slot()} is the
   * (lower) tip while this reports the (higher) ahead flushed watermark — which is exactly the
   * frontier a certified EB at or below it would read its own already-folded spend against (the
   * #131 false-reject). The Leios EB fold ({@code EbFoldingBlockSink}) uses THIS value to skip Gate
   * B for those already-settled EBs; {@code resumePoint()} would under-report the frontier and
   * leave the bug unfixed across the realign window {@code (tip, checkpoint]}.
   */
  public long highestFlushedSlot() {
    return settled.highestFlushedSlot();
  }

  /**
   * Adopt {@code handle} as the live query view (L2.3 C2) — an O(1) chain-selection switch. A
   * multi-fork follower that owns the volatile window in a {@code MultiForkUtxo} publishes its
   * selected fork here after each selection pass. In that mode the follower (not {@link #apply})
   * drives the fold + anchor; the single-peer follow path keeps using {@link #applyBlock}/{@link
   * #rollbackTo} (do not mix the two on one node). The handle must share {@link #settledBacking()}.
   */
  public synchronized void adoptHandle(LedgerHandle handle) {
    this.head = handle;
    invalidateQueryCaches(); // a selection switch changes what every query answers
  }

  /**
   * <b>adoptHandle-mode durable seam (L2.3 A1).</b> Record {@code settled} as the durable resume
   * point and write the checkpoint over the overlay's runs, optionally flushing the whole overlay
   * first. The volatile window's prefix has already been folded into the overlay runs by the caller
   * (a {@code MultiForkUtxo.foldThrough} on the selected fork, whose {@code SettledStore} IS this
   * overlay), so this only persists the durable bookkeeping — it does NOT touch {@link #head} or
   * {@link #volatilePoints} (in adoptHandle mode the follower's {@code MultiForkUtxo} owns the
   * volatile window, not this instance's apply path). The single-peer {@link #apply} path keeps its
   * own inline fold+checkpoint; do not mix the two on one node (see {@link #adoptHandle}).
   *
   * @param settled the highest point folded into the overlay runs (the resume point on restart).
   * @param flushAll when {@code true}, flush the whole overlay before checkpointing (shutdown — so
   *     the next start resumes from the live tip); when {@code false}, only compact (the periodic
   *     fold cadence already flushed the settled prefix via {@code foldThrough}).
   */
  public synchronized void checkpointResume(LedgerPoint settled, boolean flushAll) {
    checkpointResume(settled, flushAll, null);
  }

  /**
   * As {@link #checkpointResume(LedgerPoint, boolean)}, also persisting the checkpoint's
   * <b>lineage</b> (AD15): the points of the chain the overlay was folded over, oldest to newest,
   * the last being {@code settled}. A restart reads it back to PROVE that the chain-store tip is an
   * ancestor of an ahead checkpoint ({@link #checkpointLineageContains}) instead of guessing from
   * slot order. {@code null}/empty/mismatching lineage persists none (that restart is unproven).
   */
  public synchronized void checkpointResume(
      LedgerPoint settled, boolean flushAll, List<LedgerPoint> lineage) {
    if (settled == null || refuseWhileRestoreIncomplete("checkpointResume")) {
      return;
    }
    try {
      if (flushAll) {
        overlay.flush(settled.slot()); // flush all — resume from the live tip next start
      }
      overlay.compactOnce(); // bounded; a background compactor is a later refinement
    } catch (IOException e) {
      throw new UncheckedIOException("flushing/compacting the UTxO overlay failed", e);
    }
    this.settledPoint = settled;
    checkpoint(settledPoint, lineage);
    invalidateQueryCaches();
  }

  /**
   * adoptHandle-mode live-point tracking (L2.3 A1): the follower advances this instance's live
   * applied point as it extends/rolls back the selected fork, so {@link #currentPoint()} and the
   * {@code #75} no-gap health check stay meaningful even though {@link #apply} is not driving them.
   * Cheap volatile field write only — the volatile diff window itself lives in the follower's
   * {@code MultiForkUtxo}.
   */
  public void setLivePoint(LedgerPoint point) {
    this.currentPoint = point;
  }

  /** Checkpoint the durable resume point now and flush the whole overlay (call on shutdown). */
  public synchronized void persist() {
    if (refuseWhileRestoreIncomplete("persist")) {
      return;
    }
    if (currentPoint != null) {
      head = head.foldThrough(currentPoint.slot()); // fold the whole volatile window into the runs
      volatilePoints.clear();
      volatileUndo.clear();
      volatileDeltas.clear(); // F2: folded into the settled part of the count; live total unchanged
      undoLog.clear(); // settled to the live tip on shutdown; a restart starts a fresh log
      try {
        overlay.flush(currentPoint.slot()); // flush all — resume from the live tip next start
        overlay.compactOnce();
      } catch (IOException e) {
        throw new UncheckedIOException("flushing the UTxO overlay failed", e);
      }
      settledPoint = currentPoint;
      checkpoint(settledPoint);
    }
  }

  /**
   * <b>Bounded checkpoint (Option C).</b> Fold + flush + checkpoint the overlay only up to {@code
   * durableSlot} — the chain store's DURABLE (immutable) tip — instead of the live tip {@link
   * #persist} uses. The durable overlay checkpoint therefore never races ahead of what the chain
   * store can recover after a non-clean restart, so the startup reconciliation {@code RESUME}s
   * (benign lag) rather than doing a deep {@code REALIGN_TO_TIP} over the whole {@code (tip,
   * checkpoint]} k-block window on every restart (the #131 realign trigger; RCA: the chain store's
   * durable tip is structurally {@code live_tip − k} because the {@link
   * com.zw3rk.bean.storage.ChainDb} volatile fragment is in-memory only, while {@link
   * #persist} wrote the checkpoint at the live tip — a permanent ~k-block gap).
   *
   * <p>Only the settled prefix at or below a REAL on-chain volatile point ≤ {@code durableSlot} is
   * folded, and only when it advances the overlay's flushed frontier — so the checkpoint slot
   * always equals {@link LsmUtxoStore#highestFlushedSlot()} (the {@link #loadCheckpoint}
   * consistency guard holds) and never exceeds {@code durableSlot}. This is strictly SAFER than
   * {@link #persist}: it folds only ≥k-deep, never-rolled-back state into the durable runs,
   * honouring the LSM insert-once/delete-once invariant (which {@link #persist}'s flush-to-live-tip
   * could violate by durably flushing still-rollbackable &lt;k state). Folding nothing leaves the
   * last consistent checkpoint in place — never a partial or ahead write.
   *
   * @param durableSlot the chain store's durable (immutable) tip slot, or {@link Long#MIN_VALUE}
   *     for "no durable tip yet" (bounds the fold target below every point — a no-op).
   */
  @Override
  public synchronized void persistUpTo(long durableSlot) {
    LedgerPoint at = currentPoint;
    if (at == null || refuseWhileRestoreIncomplete("persistUpTo")) {
      return;
    }
    long bound = Math.min(at.slot(), durableSlot);
    LedgerPoint target = highestVolatileAtOrBelow(bound);
    if (target == null || target.slot() <= overlay.highestFlushedSlot()) {
      return; // nothing new to durably settle at or below the chain store's durable tip
    }
    // S-UTXO-STAGE: fold FIRST (the failure-capable step), then move the bookkeeping — the order
    // MultiForkUtxoSink#persistUpTo already uses. Draining volatilePoints and moving the
    // pre-images into the undo-log before the fold meant a flush failure left phantom undo
    // entries for blocks that were never settled AND an empty volatile window, so the next
    // persistUpTo found no target and the durable frontier could never advance again.
    head = head.foldThrough(target.slot()); // fold the settled (≥k-deep) prefix into the runs
    List<LedgerPoint> foldedNow = new ArrayList<>();
    while (!volatilePoints.isEmpty() && volatilePoints.peekFirst().slot() <= target.slot()) {
      foldedNow.add(volatilePoints.removeFirst()); // oldest → newest
    }
    recordFoldedUndo(foldedNow); // move the folded blocks' pre-images into the undo-log
    settledPoint = target;
    try {
      overlay.compactOnce(); // foldThrough already flushed the prefix; just compact the runs
    } catch (IOException e) {
      throw new UncheckedIOException("compacting the UTxO overlay failed", e);
    }
    checkpoint(settledPoint); // slot == highestFlushedSlot (foldThrough advanced it to target)
  }

  /**
   * The newest volatile point whose slot is at or below {@code slot}, or {@code null} if the
   * volatile window has no point that low. {@link #volatilePoints} is ordered oldest→newest, so the
   * last point we see at or below the bound is the highest one — the safe settle target for {@link
   * #persistUpTo}.
   */
  private LedgerPoint highestVolatileAtOrBelow(long slot) {
    LedgerPoint found = null;
    for (LedgerPoint p : volatilePoints) { // oldest → newest
      if (p.slot() <= slot) {
        found = p;
      } else {
        break;
      }
    }
    return found;
  }

  // ---------------------------------------------------------- LiveUtxo contract

  /**
   * A lookup-only {@code TxIn -> TxOut} view for submit/block validation, resolving the volatile
   * layers over the settled backing exactly as {@link #byTxIn} does for a single input — so the
   * submit view never diverges from the query view. {@code get}/{@code containsKey} only;
   * enumeration is unsupported.
   */
  @Override
  public Map<Transaction.Input, UtxoEntry> liveView() {
    return utxoView(null);
  }

  /**
   * The same lookup as {@link #liveView}, pinned to the {@link LedgerHandle} current at this call.
   * Later adopts replace {@link #head}; this map keeps answering the parent handle. O(1): the
   * handle is immutable and the volatile chain already retains it.
   */
  public Map<Transaction.Input, UtxoEntry> pinnedLiveView() {
    return utxoView(head);
  }

  /** Slot of the settled frontier, or {@link Long#MIN_VALUE} when nothing has settled. */
  public long settledFrontierSlot() {
    LedgerPoint point = settledPoint;
    return point == null ? Long.MIN_VALUE : point.slot();
  }

  /**
   * Staleness of a pin taken now at {@code parent}: true once the settled frontier has moved past
   * {@code parent}. The pinned handle keeps its volatile layers, but a miss falls through to this
   * live settled store, so once the frontier passes {@code parent} that fallback can answer with a
   * spend the pin's parent state never saw.
   *
   * <p>WS33 stale-pin review: this used to also go stale on ANY flush, including one that only
   * folded layers strictly below {@code parent} — which cannot change what the pinned view answers,
   * since the pinned handle still holds those layers and the newly-flushed content is the same
   * bytes, now durable instead of in-memory (see {@code
   * Regression_ws33_stale_monitor_pin#aFlushBelowThePinDoesNotMarkItStaleAndAnswersStayCorrect}).
   * Measured on a 656-block follow-at-tip run (a bounded async backlog against the real ~500-block
   * flush cadence): that clause alone marked 109/656 blocks (~17%) stale though the frontier had
   * not reached their pin — exactly the "MONITOR silently loses its signal" failure the review
   * asked to rule out. The frontier test above is the one condition that can actually invalidate a
   * pinned lookup, and it alone decides staleness now.
   */
  public synchronized java.util.function.BooleanSupplier parentPinStale(LedgerPoint parent) {
    long parentSlot = parent == null ? Long.MAX_VALUE : parent.slot();
    return () -> settledFrontierSlot() > parentSlot;
  }

  /** {@code pinned == null} reads {@link #head} on every lookup. A non-null handle stays put. */
  private Map<Transaction.Input, UtxoEntry> utxoView(LedgerHandle pinned) {
    // F2: a pinned view captures the live count at pin time — the pinned handle is immutable,
    // so its set never changes and the captured count stays exact for the pin's whole life.
    // With the trace off there is no counter to capture (size falls back below instead).
    final long pinnedCount = pinned != null && countLive ? liveUtxoCount : -1L;
    return new AbstractMap<>() {
      private LedgerHandle handle() {
        return pinned != null ? pinned : head;
      }

      @Override
      public UtxoEntry get(Object key) {
        // T118: a single-key lookup is one settled read, but the answer must still be pinned
        // against a racing below-frontier restore — retry while the fence moved mid-lookup.
        while (true) {
          long fence = awaitRestoreQuiescent();
          UtxoEntry found =
              key instanceof Transaction.Input in
                  ? rawConwayTxOut(handle(), in).map(ConwayTx::decodeTxOutEntry).orElse(null)
                  : null;
          if (restoreEpoch == fence) {
            return found;
          }
        }
      }

      @Override
      public boolean containsKey(Object key) {
        // T118: same fence as get() — the presence answer must not straddle a restore.
        while (true) {
          long fence = awaitRestoreQuiescent();
          boolean found =
              key instanceof Transaction.Input in && rawConwayTxOut(handle(), in).isPresent();
          if (restoreEpoch == fence) {
            return found;
          }
        }
      }

      @Override
      public int size() {
        // F2: the exact live count when the counter runs — the maintained counter (unpinned,
        // tracking the live head) or the count captured at pin time (pinned: the handle is
        // immutable, so its set never changes). With the trace off at boot there is no
        // counter: the pre-F2 approximate (base size + overlay memtable size), exactly as on
        // master. Validation uses get/containsKey, never size/enumeration; the sampler and
        // the mempool's tip-size seam read size().
        long n =
            !countLive
                ? (base != null ? base.size() : 0) + overlay.memtableSize()
                : pinned != null ? pinnedCount : liveUtxoCount;
        return n > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) n;
      }

      @Override
      public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
        throw new UnsupportedOperationException("SnapshotUtxoLsm.liveView is lookup-only");
      }
    };
  }

  /**
   * The raw Conway TxOut bytes for one input over {@code handle} (layers over settled), or empty.
   *
   * <p>WS81 item 3: a storage failure here is node-wide (upstream {@code consensusRethrowPolicy},
   * {@code release-ouroboros-consensus-4.2.0.0} {@code Node/RethrowPolicy.hs:55-90}). It is routed
   * to {@code NodeFatal} at this lookup because the callers of {@link #liveView} include the
   * mempool, which turns every validation exception into a rejected transaction — so a corrupt
   * store admitting from a peer's thread read as one bad transaction and the node ran on.
   */
  private static Optional<byte[]> rawConwayTxOut(LedgerHandle handle, Transaction.Input in) {
    try {
      return handle.lookup(in.txIdReadOnly(), in.index()) instanceof UtxoLookup.Present p
          ? Optional.of(p.value())
          : Optional.empty();
    } catch (RuntimeException lookupFailed) {
      com.zw3rk.bean.network.mux.NodeFatal.failIfNodeWide("UTxO lookup", lookupFailed);
      throw lookupFailed;
    }
  }

  /**
   * Iterate every currently-unspent output — the snapshot base minus post-snapshot spends, plus the
   * overlay's settled creates, plus the volatile layers' creates — yielding its input, raw address
   * bytes and ada coin. A one-time startup seed of a derived aggregate (e.g. the incremental
   * stake), not a hot path.
   */
  @Override
  public synchronized void forEachLiveOutput(LiveUtxo.LiveOutputVisitor visitor) {
    Map<UtxoKey, UtxoLookup> net = head.volatileNet();
    if (tables != null) {
      scanTable(
          (input, value) -> {
            UtxoKey key = new UtxoKey(input.txId(), input.index());
            if (!(overlay.lookup(input.txId(), input.index()) instanceof UtxoLookup.Absent)
                || net.containsKey(key)) {
              return;
            }
            byte[] address = MemPackTxOut.addressOf(value, networkId);
            long coin =
                ConwayTx.decodeTxOutEntry(
                    MemPackTxOut.toConwayTxOut(
                        value, networkId, PlutusLanguageTag.SnapshotEra.DIJKSTRA, compactValueV3))
                .coin();
            visitor.visit(input, address, coin);
          });
    } else if (base != null) {
      // Genesis (snapshot-less) net: enumerate the off-heap base too — else its genesis-seeded
      // outputs are missed (only by-txin checked the base). Same tombstone-exclusion as above; the
      // base holds raw Conway TxOut bytes already.
      base.forEach(
          (txId, ix, value) -> {
            UtxoKey key = new UtxoKey(txId, ix);
            if (!(overlay.lookup(txId, ix) instanceof UtxoLookup.Absent) || net.containsKey(key)) {
              return;
            }
            visitor.visit(
                new Transaction.Input(txId, ix),
                addressOfConway(value),
                ConwayTx.decodeTxOutEntry(value).coin());
          });
    }
    overlay.scanLive(
        (key, txOut) -> {
          if (net.containsKey(new UtxoKey(Arrays.copyOf(key, 32), ixOf(key, 32)))) {
            return;
          }
          visitor.visit(
              inputOfKey(key), addressOfConway(txOut), ConwayTx.decodeTxOutEntry(txOut).coin());
        });
    net.forEach(
        (k, v) -> {
          if (v instanceof UtxoLookup.Present p) {
            visitor.visit(
                new Transaction.Input(k.txId(), k.ix()),
                addressOfConway(p.value()),
                ConwayTx.decodeTxOutEntry(p.value()).coin());
          }
        });
  }

  /** The point this overlay has applied up to — drives a mid-catch-up reconnect resume. */
  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return Optional.ofNullable(currentPoint);
  }

  /** No-op: the off-heap base is injected at construction for the LSM path. */
  @Override
  public void attachBaseStore(RawUtxoStore baseAlreadyInjected) {}

  /**
   * Hard reset: discard the whole overlay (runs + memtable) and the volatile window, returning the
   * live view to the snapshot {@code base}. Used when a resumed overlay's point cannot be aligned
   * to the chain, so the node rebuilds forward from the snapshot.
   */
  @Override
  public synchronized void reset(LedgerPoint base) {
    // HC21: the overlay is discarded wholesale; no pin can follow. Invalidate before the truncate.
    pins.invalidateAll("a reset of the UTxO overlay to " + base);
    // T118 (ZD28): fence the truncate-then-swap for lock-free readers exactly as rollbackTo fences
    // a below-frontier restore. Between the truncate and the head swap a reader would resolve the
    // orphaned head's volatile layers against the already-truncated settled backing - a per-key
    // torn mix that is neither the pre- nor the post-reset UTxO view. The epoch goes odd before the
    // first mutation and even only after the new head is published (or the truncate threw).
    restoreEpoch++;
    try {
      try {
        overlay.truncate();
      } catch (IOException e) {
        restoreIncomplete = true; // ZD28: a failed truncate may have left the backing part-wiped
        throw new UncheckedIOException("resetting the UTxO overlay failed", e);
      } catch (RuntimeException e) {
        restoreIncomplete = true;
        throw e;
      }
      Runnable hook = resetTruncatedHookForTest;
      if (hook != null) {
        hook.run();
      }
      head = LedgerHandle.base(settled);
      restoreIncomplete = false;
    } finally {
      restoreEpoch++;
    }
    volatilePoints.clear();
    volatileUndo.clear();
    volatileDeltas.clear();
    undoLog.clear();
    sinceFlush = 0;
    this.settledPoint = base;
    this.currentPoint = base;
    this.recoveredLineage = List.of(); // AD15: nothing of the old chain survives a reset
    // F2: the live view is the snapshot base again — recount it (rare path, exact), unless the
    // trace is off (no recount then either).
    if (countLive) {
      seedLiveUtxoCount();
    }
    if (pointFile != null) {
      try {
        // The truncate above discarded any restore-tainted runs, so a pending restore-intent
        // marker is void — clear it even when checkpoint(base) below no-ops (null/origin base).
        deleteRestoreMarker();
      } catch (IOException e) {
        throw new UncheckedIOException("removing the UTxO restore-intent marker failed", e);
      }
    }
    checkpoint(base);
    // PERF-13: a hard reset discards the whole overlay and the volatile window — every cached
    // answer describes a chain this node has just abandoned. Reachable at runtime through
    // DeepReanchorRederive; without this the orphaned fork's UTxO set is served until the first
    // re-fold.
    invalidateQueryCaches();
  }

  // --------------------------------------------------------- persistence

  /** Write the durable resume point atomically (temp file + rename). */
  private void checkpoint(LedgerPoint point) {
    checkpoint(point, null);
  }

  private void checkpoint(LedgerPoint point, List<LedgerPoint> lineage) {
    if (pointFile == null || point == null || refuseWhileRestoreIncomplete("checkpoint")) {
      return;
    }
    if (point.slot() == Mempool.ORIGIN.slot()
        && point.hash() != null
        && Arrays.equals(point.hash(), Mempool.ORIGIN.hash())) {
      return; // origin has no concrete chain identity to persist
    }
    if (point.slot() < 0 || point.hash() == null || point.hash().length != POINT_HASH_BYTES) {
      throw new IllegalArgumentException("invalid UTxO checkpoint point identity");
    }
    if (point.slot() < overlay.highestFlushedSlot()) {
      return; // runs are ahead of point (post-realignTo catch-up); keep the consistent frontier
      // checkpoint
    }
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(CHECKPOINT_ARITY)
            .writeUInt(CHECKPOINT_VERSION); // [version, point]
    writePoint(w, point);
    try {
      // AD15: the lineage sidecar goes FIRST. A crash between the two writes leaves a sidecar whose
      // last point is not the (old) checkpoint's, which loadLineage rejects (unproven, safe).
      publishLineage(point, lineage);
      atomicPublish(pointFile, w.toByteArray());
      // Durable convergence: every call site checkpoints at slot == highestFlushedSlot, so this
      // write proves the runs and the checkpoint agree again — a pending below-frontier
      // restore-intent marker (DEF-2 window (b)) is void and must not survive to taint a reopen.
      deleteRestoreMarker();
    } catch (IOException e) {
      throw new UncheckedIOException("persisting UTxO resume point " + pointFile + " failed", e);
    }
  }

  /**
   * Atomically publish {@code payload} at {@code file}: temp file in the same directory, {@code
   * force(true)}, {@code ATOMIC_MOVE}, then a directory fsync — the {@link #checkpoint} discipline,
   * shared with the restore-intent marker so both survive a crash at any instant as either the old
   * or the new content, never a torn write.
   */
  private static void atomicPublish(Path file, byte[] payload) throws IOException {
    Path absolute = file.toAbsolutePath();
    Path parent = absolute.getParent();
    Files.createDirectories(parent);
    Path tmp = Files.createTempFile(parent, file.getFileName() + ".", ".tmp");
    try {
      Files.write(tmp, payload, StandardOpenOption.TRUNCATE_EXISTING);
      try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
        channel.force(true);
      }
      Files.move(
          tmp, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      try (FileChannel directory = FileChannel.open(parent, StandardOpenOption.READ)) {
        directory.force(true);
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  // ------------------------------------------------------- checkpoint lineage (AD15)

  private Path lineageFile() {
    return pointFile.resolveSibling(pointFile.getFileName() + LINEAGE_SUFFIX);
  }

  /**
   * Persist {@code lineage} (newest {@link #MAX_LINEAGE_POINTS}) beside the checkpoint, only when
   * it is well formed and ends at {@code point}; otherwise write nothing. Publication failure is
   * not fatal to the checkpoint (a missing sidecar only makes the next restart unproven).
   */
  private void publishLineage(LedgerPoint point, List<LedgerPoint> lineage) {
    if (lineage == null || lineage.isEmpty() || !lineage.get(lineage.size() - 1).equals(point)) {
      return;
    }
    List<LedgerPoint> tail =
        lineage.size() > MAX_LINEAGE_POINTS
            ? lineage.subList(lineage.size() - MAX_LINEAGE_POINTS, lineage.size())
            : lineage;
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(CHECKPOINT_VERSION)
            .writeArrayHeader(tail.size());
    for (LedgerPoint q : tail) {
      writePoint(w, q);
    }
    try {
      atomicPublish(lineageFile(), w.toByteArray());
    } catch (IOException | RuntimeException e) {
      // best effort: the old sidecar (if any) no longer ends at the new checkpoint, so it is
      // ignored at the next load
    }
  }

  /**
   * Read the sidecar for {@code checkpoint}: valid only if well formed, strictly slot-ascending,
   * and ending exactly at the checkpoint point. Anything else (absent, torn, stale, from an older
   * build) is "no lineage" - never an error.
   */
  private List<LedgerPoint> loadLineage(LedgerPoint checkpoint) {
    try {
      Path file = lineageFile();
      if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
        return List.of();
      }
      CborReader r =
          new CborReader(MemorySegment.ofArray(readBoundedNoFollow(file, MAX_LINEAGE_BYTES)));
      if (r.readArrayHeader() != 2 || r.readUInt() != CHECKPOINT_VERSION) {
        return List.of();
      }
      long n = r.readArrayHeader();
      if (n < 1 || n > MAX_LINEAGE_POINTS) {
        return List.of();
      }
      List<LedgerPoint> out = new ArrayList<>((int) n);
      for (long i = 0; i < n; i++) {
        LedgerPoint q = readPoint(r);
        if (!out.isEmpty() && q.slot() <= out.get(out.size() - 1).slot()) {
          return List.of();
        }
        out.add(q);
      }
      if (r.hasRemaining() || !out.get(out.size() - 1).equals(checkpoint)) {
        return List.of();
      }
      return List.copyOf(out);
    } catch (IOException | UncheckedIOException | CborException | IllegalArgumentException e) {
      return List.of();
    }
  }

  /** The lineage recovered at open (oldest to newest, ending at the checkpoint); may be empty. */
  public List<LedgerPoint> recoveredLineage() {
    return recoveredLineage;
  }

  /**
   * AD15: whether {@code point} (slot AND hash) lies on the chain the checkpointed overlay was
   * folded over, per the recovered lineage. {@code false} when there is no lineage (legacy or
   * discarded) - the caller then treats descent as unproven.
   */
  @Override
  public boolean checkpointLineageContains(LedgerPoint point) {
    if (point == null) {
      return false;
    }
    for (LedgerPoint q : recoveredLineage) {
      if (q.slot() == point.slot()) {
        return Arrays.equals(q.hash(), point.hash());
      }
    }
    return false;
  }

  // ------------------------------------------------- restore-intent marker (DEF-2 window (b))

  /** The restore-intent marker: a {@link #pointFile} sibling in the SAME directory. */
  private Path restoreMarkerFile() {
    return pointFile.resolveSibling(pointFile.getFileName() + RESTORE_MARKER_SUFFIX);
  }

  /**
   * Durably publish the restore-intent marker BEFORE the first memtable write of a below-frontier
   * restore, recording the rollback target (informational — the marker's EXISTENCE is the taint
   * signal). Fails loud: an unprotected restore is worse than an aborted rollback, so the caller
   * lets the exception propagate.
   */
  private void writeRestoreMarker(LedgerPoint target) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(CHECKPOINT_ARITY)
            .writeUInt(CHECKPOINT_VERSION) // [version, point] — the checkpoint envelope
            .writeArrayHeader(POINT_ARITY)
            .writeUInt(Math.max(0, target.slot()))
            .writeBytes(target.hash() != null ? target.hash() : new byte[0]);
    try {
      atomicPublish(restoreMarkerFile(), w.toByteArray());
    } catch (IOException e) {
      throw new UncheckedIOException(
          "publishing the UTxO restore-intent marker beside " + pointFile + " failed", e);
    }
  }

  /**
   * Whether the restore-intent marker exists at boot. The read is bounded + NOFOLLOW exactly like
   * the checkpoint's ({@link #readCheckpointBytes}); any read error is treated as PRESENT — an
   * unreadable marker still witnesses an interrupted restore, and the discard-heal is safe
   * (fail-closed, never a crashed boot).
   */
  private boolean restoreMarkerPresent() {
    Path marker = restoreMarkerFile();
    if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    try {
      readBoundedNoFollow(marker); // content is informational; existence is the signal
      return true;
    } catch (IOException | RuntimeException e) {
      return true;
    }
  }

  /** Durably remove the restore-intent marker (delete + directory fsync); a no-op when absent. */
  private void deleteRestoreMarker() throws IOException {
    Path absolute = restoreMarkerFile().toAbsolutePath();
    if (Files.deleteIfExists(absolute)) {
      try (FileChannel directory =
          FileChannel.open(absolute.getParent(), StandardOpenOption.READ)) {
        directory.force(true);
      }
    }
  }

  /**
   * Reload the durable resume point — where a restart resumes following (the overlay runs match).
   *
   * <p><b>Self-healing consistency guard.</b> A consistent checkpoint is always written right after
   * the overlay is flushed to the checkpoint's slot ({@link #apply}'s fold + {@link #persist}), so
   * the checkpoint point slot equals the overlay's {@link LsmUtxoStore#highestFlushedSlot()}. If
   * the two <i>disagree</i> the durable runs and the checkpoint are out of step (e.g. the runs were
   * left ahead by an earlier realign-churned follow, or a crash interleaved a flush and the
   * checkpoint write) — resuming from a checkpoint that does not match the runs would serve a stale
   * UTxO set. In that case we discard the now-unbound runs and start from the {@code basePoint}
   * (genesis/origin for a snapshot-less net), so the overlay rebuilds cleanly from the chain rather
   * than serving stale data. The fallback is atomic at the LSM manifest boundary: an empty manifest
   * is durable before superseded run files are deleted.
   */
  private void loadCheckpoint() {
    boolean valid = false;
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(readCheckpointBytes()));
      if (r.readArrayHeader() != CHECKPOINT_ARITY) {
        throw new IOException("invalid checkpoint envelope arity");
      }
      if (r.readUInt() != CHECKPOINT_VERSION) {
        throw new IOException("unsupported checkpoint version");
      }
      LedgerPoint p = readPoint(r);
      if (r.hasRemaining()) {
        throw new IOException("trailing bytes after checkpoint");
      }
      long flushed = overlay.highestFlushedSlot();
      // The checkpoint must match the runs it claims to resume over (slot == highestFlushedSlot);
      // a genesis/origin checkpoint (slot 0) over never-flushed runs (flushed == -1) is consistent
      // too — there is nothing durable to disagree. Anything else self-heals to the base point.
      boolean consistent = p.slot() == flushed || (p.slot() == 0 && flushed < 0);
      if (consistent) {
        settledPoint = p;
        currentPoint = p;
        recoveredLineage = loadLineage(p);
        valid = true;
      }
    } catch (IOException | UncheckedIOException | CborException | IllegalArgumentException e) {
      // Corruption-family ONLY (bounded file read, CBOR decode, point validation) — handled by the
      // same fail-closed recovery path as a checkpoint/run mismatch below. Any other
      // RuntimeException is a coding bug and must propagate (fail-loud at boot) instead of
      // silently discarding the overlay and forcing a rebuild-from-chain every start (DEF-5).
      // The corruption surface is closed: readBoundedNoFollow throws only IOException, CborReader
      // throws only the CborException family on arbitrary garbage (length-hardened advance()),
      // readPoint throws IllegalArgumentException, and highestFlushedSlot at worst surfaces
      // UncheckedIOException.
    }
    if (!valid) {
      discardOverlayAfterInvalidCheckpoint();
    }
  }

  private void discardOverlayAfterInvalidCheckpoint() {
    pins.invalidateAll("the overlay was discarded (invalid checkpoint)"); // HC21, as reset()
    try {
      overlay.truncate();
    } catch (IOException e) {
      throw new UncheckedIOException("discarding runs for an invalid UTxO checkpoint failed", e);
    }
    try {
      Path absolute = pointFile.toAbsolutePath();
      if (Files.deleteIfExists(absolute)) {
        try (FileChannel directory =
            FileChannel.open(absolute.getParent(), StandardOpenOption.READ)) {
          directory.force(true);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("removing an invalid UTxO checkpoint failed", e);
    }
    head = LedgerHandle.base(settled);
    volatilePoints.clear();
    volatileUndo.clear();
    volatileDeltas.clear();
    undoLog.clear();
    sinceFlush = 0;
    settledPoint = basePoint;
    currentPoint = basePoint;
    recoveredLineage = List.of(); // AD15
  }

  private byte[] readCheckpointBytes() throws IOException {
    return readBoundedNoFollow(pointFile);
  }

  /**
   * Read a small control file (the checkpoint or the restore-intent marker) with the checkpoint's
   * hardening: a regular, non-symlink file of at most {@link #MAX_CHECKPOINT_BYTES}, NOFOLLOW on
   * both the attribute probe and the open, and a stable size across the read.
   */
  private static byte[] readBoundedNoFollow(Path file) throws IOException {
    return readBoundedNoFollow(file, MAX_CHECKPOINT_BYTES);
  }

  private static byte[] readBoundedNoFollow(Path file, int maxBytes) throws IOException {
    BasicFileAttributes attributes =
        Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (!attributes.isRegularFile()
        || attributes.isSymbolicLink()
        || attributes.size() < 1
        || attributes.size() > maxBytes) {
      throw new IOException("UTxO checkpoint is not a bounded regular file");
    }
    try (FileChannel channel =
        FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      long size = channel.size();
      if (size < 1 || size > maxBytes) {
        throw new IOException("UTxO checkpoint size changed or is out of range");
      }
      ByteBuffer encoded = ByteBuffer.allocate(Math.toIntExact(size));
      while (encoded.hasRemaining()) {
        if (channel.read(encoded) < 0) {
          throw new IOException("truncated UTxO checkpoint");
        }
      }
      if (channel.read(ByteBuffer.allocate(1)) != -1) {
        throw new IOException("UTxO checkpoint grew while reading");
      }
      return encoded.array();
    }
  }

  // --------------------------------------------------------------- internals

  /** Iterate the (Input, MemPack TxOut) entries of the snapshot {@code tables} map, off-heap. */
  private void scanTable(EntryVisitor visitor) {
    try (Arena arena = Arena.ofConfined();
        FileChannel ch = FileChannel.open(tables, StandardOpenOption.READ)) {
      MemorySegment seg = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size(), arena);
      CborReader r = new CborReader(seg);
      r.readArrayHeader(); // array(1) wrapping the map
      long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        byte[] key = CborSegments.bytes(r.readByteString()); // MemPack TxIn
        MemorySegment value = r.readByteString(); // MemPack TxOut (mmap slice)
        visitor.visit(inputOf(key), value);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("scanning UTxO table " + tables + " failed", e);
    }
  }

  /**
   * Assemble a {@code UTxO} CBOR map {@code { [txid, ix] => txOut }} in the <b>stock node's</b>
   * container form: a definite {@code map(n)} up to {@link #LENGTH_THRESHOLD} entries, an
   * indefinite map closed by a break above it. A definite header for a larger map encodes the same
   * value in different bytes, which breaks the byte-exactness a differential comparison of {@code
   * query utxo} replies relies on — and 23 entries is a single wallet address away.
   *
   * <p>Each output is written as the stock node encodes it ({@link StockTxOut#encode}, WS80): a
   * stock node answers with {@code EncCBOR} of the decoded output, not the bytes held here (the
   * block's bytes, or {@link MemPackTxOut#toConwayTxOut}'s map for a snapshot output). Nothing
   * stored changes; an output that does not decode fails the query loudly.
   */
  private static byte[] encodeUtxoMap(Map<Transaction.Input, byte[]> utxo) {
    int size = utxo.size();
    boolean indefinite = size > LENGTH_THRESHOLD;
    CborWriter w = new CborWriter();
    if (indefinite) {
      w.beginIndefiniteMap(); // 0xbf …
    } else {
      w.writeMapHeader(size);
    }
    // Key ORDER is as load-bearing as the container form. cardano-ledger's UTxO is a Data.Map, so
    // encodeMap emits entries in `Ord TxIn` order — txId bytes first, then the index. Iterating the
    // caller's map instead emits hash/scan order, which differs for any reply with more than one
    // entry, so the bytes diverge even when every key and value is right. Sort explicitly rather
    // than relying on the caller passing an ordered map; the callers here build LinkedHashMaps in
    // scan order and decodeTxInSet hands back a HashSet.
    List<Map.Entry<Transaction.Input, byte[]>> ordered = new ArrayList<>(utxo.entrySet());
    ordered.sort(Map.Entry.comparingByKey());
    for (Map.Entry<Transaction.Input, byte[]> e : ordered) {
      Transaction.Input in = e.getKey();
      byte[] txId = in.txIdReadOnly();
      w.writeArrayHeader(2).writeBytes(txId).writeUInt(in.index()); // TxIn key
      writeServedTxOut(
          w, txId, in.index(), e.getValue()); // TxOut value, as a stock node encodes it
    }
    if (indefinite) {
      w.writeBreak(); // … 0xff
    }
    return w.toByteArray();
  }

  /** The stock node's encoding of the output held at {@code txId#index} (WS80). */
  private static byte[] servedTxOut(byte[] txId, long index, byte[] held) {
    CborWriter out = new CborWriter(held.length + 8);
    writeServedTxOut(out, txId, index, held);
    return out.toByteArray();
  }

  /**
   * As {@link #servedTxOut(byte[], long, byte[])} but appending the stock encoding to {@code out}
   * instead of allocating it: streaming query responses write the value straight into the response
   * writer. Same error message — the entry identifies the unreadable held bytes either way.
   */
  private static void writeServedTxOut(CborWriter out, byte[] txId, long index, byte[] held) {
    try {
      StockTxOut.encodeInto(held, out);
    } catch (CborException e) {
      throw new IllegalStateException(
          "the UTxO entry "
              + HexFormat.of().formatHex(txId)
              + "#"
              + index
              + " does not decode as a transaction output, so it cannot be served: "
              + e.getMessage(),
          e);
    }
  }

  /** A {@code Set TxIn} (optional set tag 258) of {@code [txid, ix]} pairs. */
  private static Set<Transaction.Input> decodeTxInSet(byte[] cbor) {
    Set<Transaction.Input> ins = new HashSet<>();
    if (cbor == null) {
      return ins;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      if (tag != 258) {
        throw new CborException("expected set tag 258, got " + tag);
      }
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader(); // [txid, ix]
      byte[] txid = CborSegments.bytes(r.readByteString());
      long ix = r.readUInt();
      if (txid.length != 32 || ix < 0) {
        throw new CborException(
            "malformed TxIn in GetUTxOByTxIn query: txidLen=" + txid.length + " ix=" + ix);
      }
      ins.add(new Transaction.Input(txid, ix));
    }
    if (r.hasRemaining()) {
      throw new CborException("trailing bytes in UTxO query set: " + r.remaining());
    }
    return ins;
  }

  /** A {@code Set Addr} (optional set tag 258) of address byte strings. */
  private static AddressSet decodeAddressSet(byte[] cbor) {
    List<byte[]> addrs = new ArrayList<>();
    if (cbor != null) {
      CborReader r = new CborReader(MemorySegment.ofArray(cbor));
      if (r.peekMajorType() == 6) {
        long tag = r.readTag();
        if (tag != 258) {
          throw new CborException("expected set tag 258, got " + tag);
        }
      }
      long n = r.readArrayHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        addrs.add(CborSegments.bytes(r.readByteString()));
      }
      if (r.hasRemaining()) {
        throw new CborException("trailing bytes in UTxO query set: " + r.remaining());
      }
    }
    return AddressSet.copyOf(addrs);
  }

  /**
   * The address of a Conway TxOut: map form {@code {0: addr, …}} or legacy array {@code [addr, …]}.
   */
  private static byte[] addressOfConway(byte[] txOut) {
    CborReader r = new CborReader(MemorySegment.ofArray(txOut));
    if (r.peekMajorType() == 5) { // post-Alonzo map form
      long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        long key = r.readUInt();
        if (key == 0) {
          return CborSegments.bytes(r.readByteString());
        }
        r.skipValue();
      }
      return null;
    }
    r.readArrayHeader(); // legacy [address, value, …]
    return CborSegments.bytes(r.readByteString());
  }

  private static CborWriter writePoint(CborWriter w, LedgerPoint p) {
    return w.writeArrayHeader(2).writeUInt(p.slot()).writeBytes(p.hash());
  }

  private static LedgerPoint readPoint(CborReader r) {
    if (r.readArrayHeader() != POINT_ARITY) {
      throw new IllegalArgumentException("invalid checkpoint point arity");
    }
    long slot = r.readUInt();
    byte[] hash = CborSegments.bytes(r.readByteString());
    if (slot < 0 || hash.length != POINT_HASH_BYTES) {
      throw new IllegalArgumentException("invalid checkpoint point identity");
    }
    return new LedgerPoint(slot, hash);
  }

  /** A MemPack TxIn key: 32-byte tx id followed by the big-endian TxIx. */
  private static Transaction.Input inputOf(byte[] key) {
    return new Transaction.Input(Arrays.copyOf(key, 32), ixOf(key, 32));
  }

  /** An overlay 40-byte key (txId ‖ ix-BE) back to a {@code (txId, ix)} input. */
  private static Transaction.Input inputOfKey(byte[] key) {
    return new Transaction.Input(Arrays.copyOf(key, 32), ixOf(key, 32));
  }

  private static long ixOf(byte[] key, int from) {
    long ix = 0;
    for (int b = from; b < key.length; b++) {
      ix = (ix << 8) | (key[b] & 0xFF);
    }
    return ix;
  }

  /**
   * The wanted-address set without per-lookup wrapper allocations: a direct comparison when it
   * holds one address, an open-addressed {@code byte[][]} table above that. Duplicates in the
   * decoded set collapse, so membership matches the set it replaces.
   */
  static final class AddressSet {
    private final byte[] single;
    private final byte[][] table;
    private final int mask;
    private final int size;

    private AddressSet(byte[] single, byte[][] table, int mask, int size) {
      this.single = single;
      this.table = table;
      this.mask = mask;
      this.size = size;
    }

    static AddressSet copyOf(List<byte[]> addrs) {
      if (addrs.isEmpty()) {
        return new AddressSet(null, null, 0, 0);
      }
      int cap = 16;
      int mask = cap - 1;
      byte[][] table = new byte[cap][];
      byte[] first = null;
      int size = 0;
      for (byte[] a : addrs) {
        Objects.requireNonNull(a, "address");
        if ((size + 1) * 2 > cap) {
          cap <<= 1;
          mask = cap - 1;
          table = resize(table, cap);
        }
        int s = hash(a) & mask;
        while (table[s] != null && !Arrays.equals(table[s], a)) {
          s = (s + 1) & mask;
        }
        if (table[s] == null) {
          byte[] copy = a.clone();
          table[s] = copy;
          if (size == 0) {
            first = copy;
          }
          size++;
        }
      }
      if (size == 1) {
        return new AddressSet(first, null, 0, 1);
      }
      return new AddressSet(null, table, mask, size);
    }

    private static byte[][] resize(byte[][] old, int newCap) {
      int mask = newCap - 1;
      byte[][] next = new byte[newCap][];
      for (byte[] entry : old) {
        if (entry != null) {
          int s = hash(entry) & mask;
          while (next[s] != null) {
            s = (s + 1) & mask;
          }
          next[s] = entry;
        }
      }
      return next;
    }

    /** Must agree with {@link #contains}: the same hash both places, or lookups miss. */
    private static int hash(byte[] a) {
      return Arrays.hashCode(a);
    }

    boolean isEmpty() {
      return size == 0;
    }

    int size() {
      return size;
    }

    /** Each distinct address once (the set's own copies; callers must not modify them). */
    void forEach(java.util.function.Consumer<byte[]> action) {
      if (single != null) {
        action.accept(single);
        return;
      }
      if (table != null) {
        for (byte[] a : table) {
          if (a != null) {
            action.accept(a);
          }
        }
      }
    }

    boolean contains(byte[] addr) {
      if (single != null) {
        return Arrays.equals(single, addr);
      }
      if (table == null) {
        return false;
      }
      int s = Arrays.hashCode(addr) & mask;
      while (table[s] != null) {
        if (Arrays.equals(table[s], addr)) {
          return true;
        }
        s = (s + 1) & mask;
      }
      return false;
    }
  }

  @FunctionalInterface
  private interface EntryVisitor {
    void visit(Transaction.Input input, MemorySegment txOutValue);
  }
}
