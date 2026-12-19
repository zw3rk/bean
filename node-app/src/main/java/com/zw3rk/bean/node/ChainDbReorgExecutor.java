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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The concrete {@link ChainSelection.ReorgExecutor}: turns a decided switch into the real
 * fetch-bodies → {@link ChainDb#switchToFork} → roll-and-reapply-sinks sequence, via the {@link
 * ReorgCoordinator} (Stage D1 wiring; the multi-peer stage E reuses it). The header-only branch's
 * bodies are fetched on demand (fetch-on-select, Stage C2) through an injected {@link
 * BranchBuilder} — BlockFetch in production, a stub in tests.
 *
 * <p>Outcome mapping: the common ancestor must still be in the chain store (else the intersection
 * has settled past {@code k} → {@link ChainSelection.Outcome#REJECTED_TOO_DEEP}); bodies that
 * cannot be fetched yield {@link ChainSelection.Outcome#CANNOT_FETCH} (retry later, chain
 * untouched); a coordinator that refuses the switch (a {@code >k} reorg caught by {@code
 * switchToFork}) also yields {@code REJECTED_TOO_DEEP}.
 */
public final class ChainDbReorgExecutor implements ChainSelection.ReorgExecutor {

  private static final System.Logger LOG = System.getLogger(ChainDbReorgExecutor.class.getName());

  /** Fetches the bodies for {@code headers} (oldest-first) and bundles them for the reorg. */
  @FunctionalInterface
  public interface BranchBuilder {
    /** The fork blocks for the headers, or empty if any body could not be fetched. */
    Optional<List<ReorgCoordinator.ForkBlock>> build(List<BlockHeader> headers);
  }

  /**
   * The ledger verdict on an ordered candidate branch, consulted immediately before canonical
   * publication (A1). Every adoption route through this executor passes the same gate — the legacy,
   * eager and deep-re-anchor paths all commit through {@link #executeReport}, so there is no
   * second, unchecked way in.
   *
   * <p>Policy lives in the implementation, not here: it decides whether it is enforcing, whether it
   * holds the state a given branch needs, and therefore whether the commit is refused. The executor
   * only obeys {@link Verdict#refuse()}.
   */
  public interface BranchLedgerValidator {

    /** What the ledger made of the branch. */
    enum Decision {
      /** Every block agreed with bean's phase-1 rules, threaded in order. */
      VALID,
      /** At least one block diverged. */
      INVALID,
      /**
       * The exact state this branch had to be judged against was not available — most importantly a
       * branch forking BELOW our tip, whose ancestor UTxO/accounts/certs/governance and historical
       * protocol state we cannot reconstruct here. Judging it against the live tip instead would be
       * the wrong state, so it is not attempted.
       */
      STATE_UNAVAILABLE
    }

    /**
     * @param forwardExtend the candidate extends our current tip, so the live view IS the ancestor
     *     view; false means it forks below the tip
     */
    Verdict validate(boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch);

    /**
     * As {@link #validate(boolean, List)}, also given the exact common ancestor (L-A1), so an
     * implementation that can reconstruct ancestor state judges a fork below the tip against it
     * rather than refusing it as unjudgeable. {@code ancestor} is null on bootstrap (an empty chain
     * store: the branch extends the snapshot anchor). The executor calls this overload; the default
     * ignores the ancestor.
     */
    default Verdict validate(
        LedgerPoint ancestor, boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
      return validate(forwardExtend, branch);
    }

    /**
     * How many leading blocks of a chunk, whose block slots are {@code slots}, can be judged in one
     * piece against the state at the chunk's parent. A chunk that crosses an epoch boundary is
     * judged in legs: the leading leg, then (after it is folded) the next against the real state
     * after the boundary. The default is the whole chunk.
     */
    default int judgeablePrefix(boolean forwardExtend, long[] slots) {
      return slots.length;
    }

    /**
     * As {@link #judgeablePrefix(boolean, long[])}, for a fetched forward chunk, whose blocks may
     * also end a leg where the state after a block depends on what its adoption obtains (X20: a
     * certified Endorser Block closure the gate does not hold). The default is the slot cut.
     */
    default int judgeablePrefix(List<ReorgCoordinator.ForkBlock> chunk) {
      long[] slots = new long[chunk.size()];
      for (int i = 0; i < slots.length; i++) {
        slots[i] = chunk.get(i).point().slot();
      }
      return judgeablePrefix(true, slots);
    }

    /**
     * MONITOR judges after adoption, on one background worker. ENFORCE and every other validator
     * stay synchronous: the default is false, so a lambda or a test double is unchanged and {@link
     * #validate} still runs on the follow thread.
     */
    default boolean judgesAfterAdopt() {
      return false;
    }

    /**
     * Pin the parent state a MONITOR worker must judge against. Called on the follow thread before
     * the reorg, and must not judge. The token is opaque to the executor. Null means nothing to
     * hand off.
     */
    default Object captureForMonitor(
        LedgerPoint ancestor, boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
      return null;
    }

    /**
     * Hand {@code capture} to the worker after a successful reorg. Must not block. A full queue
     * drops the chunk.
     */
    default void enqueueMonitor(Object capture) {}

    /**
     * Round 11 item 3: this validator's gate-timing recorder, or null when it records nothing.
     * The executor prints its summary line per sync-timers interval.
     */
    default com.zw3rk.bean.node.MultiPeerGateTiming gateTiming() {
      return null;
    }

    /**
     * {@code refuse} is the only thing the executor acts on. A monitoring configuration reports
     * {@code INVALID} or {@code STATE_UNAVAILABLE} with {@code refuse=false} — persist-only, and
     * deliberately not the same thing as having validated the branch.
     */
    record Verdict(Decision decision, boolean refuse, String detail, boolean judgeOnLiveParent) {
      /**
       * @param judgeOnLiveParent BF7: the branch forks below the tip and was held only because
       *     blocks of it lie past an epoch boundary after the common ancestor, which the
       *     reconstructed ancestor state cannot judge (every block before them agreed). The
       *     executor may then judge it block by block on the live state inside the switch ({@link
       *     ReorgCoordinator#reorgJudgedGuarded}). Meaningful only with {@code refuse}.
       */
      public Verdict {}

      public Verdict(Decision decision, boolean refuse, String detail) {
        this(decision, refuse, detail, false);
      }

      public static Verdict valid() {
        return new Verdict(Decision.VALID, false, "");
      }

      /** BF7: this verdict, marked {@link #judgeOnLiveParent}. */
      public Verdict judgedOnLiveParent() {
        return new Verdict(decision, refuse, detail, true);
      }
    }
  }

  /**
   * Round 11 item 3: one gate summary line per sync-timers interval, to the timers' sink. No-op
   * unless both the timers and the gate recorder are armed (two boolean tests when off).
   * Package-visible for tests.
   */
  public static void maybeEmitGateSummary(SyncTimers timers, BranchLedgerValidator ledgerGate) {
    if (!timers.enabled() || ledgerGate == null) {
      return;
    }
    com.zw3rk.bean.node.MultiPeerGateTiming gateTiming = ledgerGate.gateTiming();
    if (gateTiming != null) {
      gateTiming.summaryIfDue(timers.sampleEveryBlocks()).ifPresent(timers::emitDiagnostic);
    }
  }

  /**
   * Deep-re-anchor UTxO self-heal hook (RCA {@code
   * lode/research/storage/utxo-reorg-view-corruption.md}, option 3). Wired ONLY on the trusted
   * deep-re-anchor executor ({@code allowDeepRollback}); {@code null} on every other path. A
   * trusted deep re-anchor can roll the chain back to an ancestor <b>below the settled UTxO
   * overlay's flushed frontier</b> — the case {@code sink.rollbackTo} cannot value-undo, so the
   * orphaned folded creates/spends stay baked into the overlay runs and a funded UTxO silently
   * reads {@code 0}. The guard detects exactly that seam and re-derives the live UTxO from the
   * (now-canonical) local chain store. See {@link DeepReanchorRederive}.
   */
  public interface DeepReanchorGuard {
    /**
     * The settled UTxO overlay's flushed-frontier slot ({@code highestFlushedSlot}), read
     * <b>before</b> the deep rollback so a below-frontier rollback target can be detected
     * afterwards (the reorg's re-apply can only advance the frontier, so a snapshot taken before is
     * the honest baseline). {@code Long.MIN_VALUE} when there is no settled overlay.
     */
    long settledFrontierSlot();

    /**
     * If {@code ancestor}'s slot is strictly below {@code frontierBefore} — the deep rollback fell
     * below the settled frontier the volatile truncate cannot value-undo — truncate the overlay
     * runs and re-derive the live UTxO from the local chain store (the in-node equivalent of a
     * genesis resync). Idempotent; a no-op when the rollback stayed at or above the frontier.
     * Returns {@code true} iff a re-derive ran.
     */
    boolean rederiveIfBelowFrontier(LedgerPoint ancestor, long frontierBefore);
  }

  /**
   * #184 (LF-3): the largest forward CATCH-UP suffix adopted in a single {@link #execute} <em>by
   * block count</em> — the coarse cap that keeps the small-block fast path from adopting an
   * unbounded run. The byte cap ({@link #DEFAULT_MAX_ADOPT_BYTES}) is the one that actually bounds
   * the fetch; for tiny blocks (≈2&nbsp;KB) the byte cap admits thousands, so this count cap keeps
   * the chunk sane. The LF-3 anchor-hold keeps the whole {@code >k}-ahead gap in the candidate
   * fragment, so without a cap a linear catch-up would try to fetch THOUSANDS of bodies in one
   * budget window — which never completes, so the tip never advances (the live LF-3 wedge).
   */
  static final int DEFAULT_MAX_ADOPT_CHUNK = 512;

  /**
   * #184b (LF-4): the largest forward CATCH-UP suffix adopted in a single {@link #execute} <em>by
   * declared body bytes</em> (the sum of each header's {@link BlockHeader#bodySize()}). This is the
   * cap that keeps a chunk <em>fetchable within the follow's all-or-nothing body-fetch budget</em>
   * ({@code MultiPeerFollower.REORG_FETCH_BUDGET_MILLIS}, 4&nbsp;s) regardless of block size.
   *
   * <p><b>Why a byte cap, not just a count cap.</b> The count cap alone assumes small blocks. On a
   * heavy Leios range the canonical blocks are large, so a 512-block <em>count</em> chunk is
   * hundreds of MB — far over the 4&nbsp;s budget. The all-or-nothing fetch then times out every
   * tick ({@link ChainSelection.Outcome#CANNOT_FETCH}), the tip never advances past the frozen
   * block, and the abandoned fetches re-pull hundreds of MB each tick (the live #184b
   * forward-catch-up wedge: tip frozen at 17240 while a peer held a validated chain 10k blocks
   * ahead; 354&nbsp;MB re-fetched per attempt). Bounding by fetchable size keeps every chunk
   * fetchable; the tip then advances a bounded chunk each tick and converges. Sized conservatively
   * so even a slow peer completes the fetch well inside the budget.
   */
  static final long DEFAULT_MAX_ADOPT_BYTES = 8L * 1024 * 1024; // 8 MiB of charged body bytes

  /**
   * #184b (LF-4, follow-up): the conservative per-block size <em>charged</em> to the byte budget
   * when a header <em>under-declares</em> its body — i.e. {@link BlockHeader#bodySize()} is {@code
   * 0}. Live ground truth (the instrumentation deployed with the first LF-4 pass): the network's
   * Leios <b>ranking-block (RB)</b> headers declare {@code block_body_size ≈ 0} — the field counts
   * only the RB's own transaction body, which is empty because Leios transactions live in Endorser
   * Blocks, <em>not</em> the actual fetched RB payload — so the summed declared bytes over a 512-RB
   * chunk was {@code 0.0 MB} and the pure declared-byte cap was <b>inert</b> (still 512 RBs → the
   * fetch timed out, {@code bodiesFetched=false}). Charging an under-declaring block this nominal
   * instead bounds the chunk to a small, fetchable <em>count</em> ({@code maxAdoptBytes / nominal},
   * ≈16 with the defaults) regardless of the missing declared size — the robust floor. A header
   * that declares a real (nonzero) size is charged that real size, so a net that declares correctly
   * (Conway Preview/Preprod, small blocks) is unaffected and keeps the fast count-capped path.
   */
  static final long DEFAULT_UNKNOWN_BODY_NOMINAL_BYTES =
      512L * 1024; // 512 KiB per under-declared block

  private final ChainDb chainDb;
  private final ReorgCoordinator coordinator;
  private final BranchBuilder branchBuilder;

  /**
   * #183 (LF-2): permit a fork deeper than {@code k} — for re-anchoring onto an operator-trusted
   * seed's authoritative chain <b>only</b>. An untrusted executor is built with {@code false} and
   * keeps the long-range-attack defense. See {@link TrustedPeerReanchorPolicy}.
   */
  private final boolean allowDeepRollback;

  /**
   * #184 (LF-3): the forward-catch-up chunk bound by block count (see {@link
   * #DEFAULT_MAX_ADOPT_CHUNK}).
   */
  private final int maxAdoptChunk;

  /**
   * #184b (LF-4): the forward-catch-up chunk bound by declared body bytes (see {@link
   * #DEFAULT_MAX_ADOPT_BYTES}).
   */
  private final long maxAdoptBytes;

  /**
   * #184b (LF-4, follow-up): the nominal size charged to the byte budget for an under-declaring
   * (0-byte) header (see {@link #DEFAULT_UNKNOWN_BODY_NOMINAL_BYTES}).
   */
  private final long unknownBodyNominalBytes;

  /**
   * The deep-re-anchor UTxO self-heal hook (RCA option 3), or {@code null}. Consulted only around a
   * {@code allowDeepRollback} switch — see {@link DeepReanchorGuard} and the invocation in {@link
   * #executeReport(byte[], List, java.util.function.BooleanSupplier)}.
   */
  private final DeepReanchorGuard deepReanchorGuard;

  /**
   * What this attempt left appended on the chain. {@link #NOTHING} covers a refusal, an
   * already-on-chain no-op, a restore that put our own chain back, and a rejection of the first
   * branch block. {@link #TIP} is the chunk tip after one successful store switch. {@link #PREFIX}
   * is the last branch block that stayed appended after {@link #restoreDisplaced}.
   */
  public enum Appended {
    NOTHING,
    TIP,
    PREFIX
  }

  /** What {@link #restoreDisplaced} did with the blocks the switch had displaced. */
  enum DisplacedRestore {
    /** Nothing was displaced (a forward extension). The candidate prefix stays. */
    NONE,
    /** Our own chain was put back above the ancestor. The candidate prefix does not stay. */
    RESTORED,
    /** The restore guard aborted. The candidate prefix stays only when it is still the tip. */
    ABORTED
  }

  /**
   * #184b (LF-4): the classification of the common ancestor relative to our tip — enough for the
   * follow to log <em>exactly</em> where a stuck adopt dies (a forward catch-up whose chunk fetch
   * times out vs a genuine deep fork whose deep rollback the coordinator refuses) instead of the
   * old misleading blanket message. A pure value carried out of {@link #executeReport}.
   *
   * <p>{@code appended} and {@code committed} are the tip this attempt left on the chain.
   * {@code committed} is null when {@code appended} is {@link Appended#NOTHING}. Early returns that
   * did not switch leave both at nothing. Callers must not read the committed tip out of {@code
   * chunkBlocks}.
   *
   * <p>{@code displacedChain} is true only when the guarded commit's displaced list was non-empty.
   * A forward extension displaces nothing. Early returns use the short constructors and are false.
   * {@code rollbackDepth} is measured before the body fetch, so a block that lands during the fetch
   * can be displaced while that depth is still 0.
   */
  public record ExecReport(
      ChainSelection.Outcome outcome,
      long tipBlockNo,
      long ancestorBlockNo,
      boolean ancestorStored,
      long rollbackDepth,
      int suffixBlocks,
      int chunkBlocks,
      long chunkBytes,
      boolean bodiesFetched,
      ReorgCoordinator.RejectedBlock rejected,
      Appended appended,
      BlockHeader committed,
      boolean displacedChain) {

    /**
     * A report that appended nothing. Kept so existing callers that only know the outcome keep
     * compiling; a real switch or a retained prefix uses the canonical constructor.
     */
    public ExecReport(
        ChainSelection.Outcome outcome,
        long tipBlockNo,
        long ancestorBlockNo,
        boolean ancestorStored,
        long rollbackDepth,
        int suffixBlocks,
        int chunkBlocks,
        long chunkBytes,
        boolean bodiesFetched,
        ReorgCoordinator.RejectedBlock rejected) {
      this(
          outcome,
          tipBlockNo,
          ancestorBlockNo,
          ancestorStored,
          rollbackDepth,
          suffixBlocks,
          chunkBlocks,
          chunkBytes,
          bodiesFetched,
          rejected,
          Appended.NOTHING,
          null,
          false);
    }

    /** A report with no rejected block and nothing appended. */
    public ExecReport(
        ChainSelection.Outcome outcome,
        long tipBlockNo,
        long ancestorBlockNo,
        boolean ancestorStored,
        long rollbackDepth,
        int suffixBlocks,
        int chunkBlocks,
        long chunkBytes,
        boolean bodiesFetched) {
      this(
          outcome,
          tipBlockNo,
          ancestorBlockNo,
          ancestorStored,
          rollbackDepth,
          suffixBlocks,
          chunkBlocks,
          chunkBytes,
          bodiesFetched,
          null,
          Appended.NOTHING,
          null,
          false);
    }
  }

  /**
   * Round 8 item 1 (owner-approved genesis-fork fix): while the immutable tip is still genesis
   * (nothing settled) and the validator seed is genesis-compatible, Origin is a valid common
   * ancestor — a fork rooted at genesis is an ordinary sub-{@code k} switch to the preferred
   * chain, not a too-deep fork. Set by the multi-peer follower (the only caller that knows the
   * seed); every other caller keeps the historical refusal. The {@code k} limit, the A1 gate,
   * and every settled-store behaviour are unchanged: the origin ancestor reports block -1, so
   * the same depth bound still refuses it past {@code k}.
   */
  private volatile boolean allowOriginAncestor;

  /** Install the round-8-item-1 genesis-window origin adopt (see {@link #allowOriginAncestor}). */
  public void setAllowOriginAncestor(boolean allow) {
    this.allowOriginAncestor = allow;
  }

  /**
   * Whether {@code anchorHash} — which no stored block matches — may resolve to Origin: the
   * empty anchor, explicitly allowed, while nothing is durable yet.
   */
  private boolean isYoungGenesisRoot(byte[] anchorHash) {
    return allowOriginAncestor
        && anchorHash.length == 0
        && chainDb.settledTip().isEmpty();
  }

  /** A1: the ledger gate on candidate branches; null leaves the historical behaviour exactly. */
  private volatile BranchLedgerValidator branchLedgerValidator;

  /**
   * Install the A1 ledger gate. A setter rather than a constructor parameter because seven
   * constructors and every one of their call sites would otherwise have to change to say "no
   * validator", which is the configuration that must stay effortless for local/replay callers.
   */
  public void setBranchLedgerValidator(BranchLedgerValidator validator) {
    this.branchLedgerValidator = validator;
  }

  /** BF7: {@code -Dcardano.bean.multipeer.ledgerGate.boundaryForkLiveJudge}, default true. */
  public static final String BOUNDARY_FORK_LIVE_JUDGE_PROPERTY =
      "cardano.bean.multipeer.ledgerGate.boundaryForkLiveJudge";

  /**
   * BF7: judge a fork the gate held only because its blocks lie past an epoch boundary after the
   * common ancestor ({@link BranchLedgerValidator.Verdict#judgeOnLiveParent}) block by block on the
   * live state, inside the switch (see {@link ReorgCoordinator#reorgJudgedGuarded}). False keeps
   * the hold, the behaviour before BF7, under which such a fork is never adopted.
   */
  private volatile boolean boundaryForkLiveJudge =
      Boolean.parseBoolean(System.getProperty(BOUNDARY_FORK_LIVE_JUDGE_PROPERTY, "true"));

  /** BF7 test and wiring seam: overrides {@link #BOUNDARY_FORK_LIVE_JUDGE_PROPERTY}. */
  public void setBoundaryForkLiveJudge(boolean enabled) {
    this.boundaryForkLiveJudge = enabled;
  }

  /**
   * BF7: how long a block the live judge held (no verdict, e.g. an Endorser Block closure not held
   * yet) keeps a fork carrying it on the plain hold instead of another judged switch. Each judged
   * switch rolls our chain back to the ancestor and, on a hold, puts it back: two reorgs, a
   * mempool revalidate and the transition run twice. A hold clears on its own (the closure fetch
   * was started), so the next attempt waits roughly one block interval.
   */
  static final long LIVE_JUDGE_HOLD_BACKOFF_NANOS = 20_000_000_000L;

  private volatile long liveJudgeHoldBackoffNanos = LIVE_JUDGE_HOLD_BACKOFF_NANOS;

  /**
   * BF7: the blocks the live judge held recently, with when, oldest first. Several, so two peers
   * offering two held forks in turn do not clear each other's backoff. Guarded by itself.
   */
  private final java.util.LinkedHashMap<LedgerPoint, Long> liveJudgeHolds =
      new java.util.LinkedHashMap<>(16, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<LedgerPoint, Long> eldest) {
          return size() > MAX_LIVE_JUDGE_HOLDS;
        }
      };

  private static final int MAX_LIVE_JUDGE_HOLDS = 16;

  /** BF7 test seam: the backoff after a live-judge hold ({@link #LIVE_JUDGE_HOLD_BACKOFF_NANOS}). */
  void setLiveJudgeHoldBackoffNanos(long nanos) {
    this.liveJudgeHoldBackoffNanos = nanos;
  }

  private void noteLiveJudgeHold(LedgerPoint block) {
    synchronized (liveJudgeHolds) {
      liveJudgeHolds.remove(block); // re-insert at the young end
      liveJudgeHolds.put(block, System.nanoTime());
    }
  }

  /** BF7: whether {@code chunk} carries a block the live judge held within the backoff. */
  private boolean liveJudgeBackingOff(List<ReorgCoordinator.ForkBlock> chunk) {
    long now = System.nanoTime();
    synchronized (liveJudgeHolds) {
      if (liveJudgeHolds.isEmpty()) {
        return false;
      }
      for (ReorgCoordinator.ForkBlock block : chunk) {
        Long at = liveJudgeHolds.get(block.point());
        if (at != null && now - at < liveJudgeHoldBackoffNanos) {
          return true;
        }
      }
      return false;
    }
  }

  /**
   * Fast-sync plan W0: the per-phase timers ({@code -Dcardano.bean.sync.timers}); {@link
   * SyncTimers#OFF} by default, so the ledger gate and the reorg each pay one boolean test.
   */
  private volatile SyncTimers syncTimers = SyncTimers.OFF;

  /** Install the per-phase timers (see {@link #syncTimers}); null means off. */
  public void setSyncTimers(SyncTimers timers) {
    this.syncTimers = timers == null ? SyncTimers.OFF : timers;
  }

  public ChainDbReorgExecutor(
      ChainDb chainDb, ReorgCoordinator coordinator, BranchBuilder branchBuilder) {
    this(chainDb, coordinator, branchBuilder, false);
  }

  /**
   * @param allowDeepRollback bypass the {@code k} depth-bound so the reorg may fork deeper than
   *     {@code k} — a trusted re-anchor (#183) only. The common ancestor must still be a real
   *     stored block; this never fabricates history.
   */
  public ChainDbReorgExecutor(
      ChainDb chainDb,
      ReorgCoordinator coordinator,
      BranchBuilder branchBuilder,
      boolean allowDeepRollback) {
    this(chainDb, coordinator, branchBuilder, allowDeepRollback, DEFAULT_MAX_ADOPT_CHUNK);
  }

  /**
   * The trusted deep-re-anchor constructor <b>with</b> the UTxO self-heal hook (RCA option 3). Used
   * only for {@code allowDeepRollback} re-anchors (see {@link
   * MultiPeerFollower#reAnchorToTrustedPeer}); a {@code null} {@code deepReanchorGuard} is
   * byte-identical to the {@link #ChainDbReorgExecutor(ChainDb, ReorgCoordinator, BranchBuilder,
   * boolean)} form.
   *
   * @param deepReanchorGuard consulted around the switch — see {@link DeepReanchorGuard}.
   */
  public ChainDbReorgExecutor(
      ChainDb chainDb,
      ReorgCoordinator coordinator,
      BranchBuilder branchBuilder,
      boolean allowDeepRollback,
      DeepReanchorGuard deepReanchorGuard) {
    this(
        chainDb,
        coordinator,
        branchBuilder,
        allowDeepRollback,
        DEFAULT_MAX_ADOPT_CHUNK,
        DEFAULT_MAX_ADOPT_BYTES,
        DEFAULT_UNKNOWN_BODY_NOMINAL_BYTES,
        deepReanchorGuard);
  }

  /**
   * @param maxAdoptChunk the largest forward catch-up suffix adopted in one {@link #execute} by
   *     block count (#184); a genuine (untrusted) rollback-reorg is never chunked. Injectable so a
   *     test can pin a small bound.
   */
  public ChainDbReorgExecutor(
      ChainDb chainDb,
      ReorgCoordinator coordinator,
      BranchBuilder branchBuilder,
      boolean allowDeepRollback,
      int maxAdoptChunk) {
    this(
        chainDb,
        coordinator,
        branchBuilder,
        allowDeepRollback,
        maxAdoptChunk,
        DEFAULT_MAX_ADOPT_BYTES);
  }

  /**
   * @param maxAdoptBytes the largest forward catch-up suffix adopted in one {@link #execute} by
   *     charged body bytes (#184b) — the fetchability bound. Injectable so a test can pin a small
   *     value.
   */
  public ChainDbReorgExecutor(
      ChainDb chainDb,
      ReorgCoordinator coordinator,
      BranchBuilder branchBuilder,
      boolean allowDeepRollback,
      int maxAdoptChunk,
      long maxAdoptBytes) {
    this(
        chainDb,
        coordinator,
        branchBuilder,
        allowDeepRollback,
        maxAdoptChunk,
        maxAdoptBytes,
        DEFAULT_UNKNOWN_BODY_NOMINAL_BYTES);
  }

  /**
   * @param unknownBodyNominalBytes the size charged to the byte budget for an under-declaring
   *     (0-byte) header (#184b follow-up) — the robust floor that bounds a chunk of Leios RBs
   *     (which declare {@code block_body_size ≈ 0}) to a fetchable count. Injectable so a test can
   *     pin a small value.
   */
  public ChainDbReorgExecutor(
      ChainDb chainDb,
      ReorgCoordinator coordinator,
      BranchBuilder branchBuilder,
      boolean allowDeepRollback,
      int maxAdoptChunk,
      long maxAdoptBytes,
      long unknownBodyNominalBytes) {
    this(
        chainDb,
        coordinator,
        branchBuilder,
        allowDeepRollback,
        maxAdoptChunk,
        maxAdoptBytes,
        unknownBodyNominalBytes,
        /* deepReanchorGuard= */ null);
  }

  /**
   * The fullest constructor — every catch-up bound plus the deep-re-anchor UTxO self-heal hook (RCA
   * option 3). {@code deepReanchorGuard} may be {@code null} (every non-deep path passes {@code
   * null}, so behaviour there is byte-identical).
   */
  public ChainDbReorgExecutor(
      ChainDb chainDb,
      ReorgCoordinator coordinator,
      BranchBuilder branchBuilder,
      boolean allowDeepRollback,
      int maxAdoptChunk,
      long maxAdoptBytes,
      long unknownBodyNominalBytes,
      DeepReanchorGuard deepReanchorGuard) {
    if (maxAdoptChunk < 1) {
      throw new IllegalArgumentException("maxAdoptChunk must be positive: " + maxAdoptChunk);
    }
    if (maxAdoptBytes < 1) {
      throw new IllegalArgumentException("maxAdoptBytes must be positive: " + maxAdoptBytes);
    }
    if (unknownBodyNominalBytes < 1) {
      throw new IllegalArgumentException(
          "unknownBodyNominalBytes must be positive: " + unknownBodyNominalBytes);
    }
    this.chainDb = chainDb;
    this.coordinator = coordinator;
    this.branchBuilder = branchBuilder;
    this.allowDeepRollback = allowDeepRollback;
    this.maxAdoptChunk = maxAdoptChunk;
    this.maxAdoptBytes = maxAdoptBytes;
    this.unknownBodyNominalBytes = unknownBodyNominalBytes;
    this.deepReanchorGuard = deepReanchorGuard;
  }

  @Override
  public ChainSelection.Outcome execute(byte[] anchorFallbackHash, List<BlockHeader> branch) {
    return executeReport(anchorFallbackHash, branch).outcome();
  }

  /**
   * As {@link #execute} but returns the full {@link ExecReport} so the caller can log exactly what
   * happened (the ancestor tier, the rollback depth, the chunk size, whether the bodies fetched).
   */
  public ExecReport executeReport(byte[] anchorFallbackHash, List<BlockHeader> branch) {
    return executeReport(anchorFallbackHash, branch, () -> true);
  }

  /**
   * FOLLOW-5 (2026-07-13 review §A): as {@link #executeReport(byte[], List)} but re-checks {@code
   * commitGuard} immediately before the reorg COMMIT — after the (up to 4 s) body fetch. The follow
   * decides a switch against a SNAPSHOT of our tip, but the forge (not under {@code
   * selectionMonitor}) can land a competing block on our tip while the bodies fetch; committing
   * then rolls that fresh forge off <b>without</b> the equal-height VRF tie-break. The caller
   * passes a guard that re-reads the live tip and asserts the candidate is still Praos-preferred; a
   * false guard aborts to a benign {@link ChainSelection.Outcome#KEPT} (no switch, no ban, retried
   * next tick). Empty/short/timeout fetches short-circuit before the guard, exactly as before.
   */
  public ExecReport executeReport(
      byte[] anchorFallbackHash,
      List<BlockHeader> branch,
      java.util.function.BooleanSupplier commitGuard) {
    long tipBlockNo = chainDb.tip().map(StoredBlock::blockNo).orElse(Long.MIN_VALUE);

    // Bootstrap: an empty chain store (fresh from a snapshot) has no stored ancestor — the branch
    // is
    // the initial chain extending the snapshot anchor (anchorFallbackHash). Add it all, with no
    // sink
    // rollback (the sinks are already at the snapshot point) — a null ancestor point signals that.
    boolean bootstrap = chainDb.tip().isEmpty();

    // Otherwise find the TRUE common ancestor: the deepest branch header already on our chain. For
    // a
    // linear extend it is our current tip (so we roll back nothing and just append the new tail);
    // for a reorg it is the divergence point. Using the fragment's anchor blindly would roll back
    // the whole window on every extend. The anchor is the fallback when none of the branch's
    // headers
    // are on our chain yet (a genuine reorg off a point below them all).
    byte[] ancestorHash = anchorFallbackHash;
    int firstNew = 0;
    LedgerPoint ancestorPoint = null; // null ⇒ bootstrap (no sink rollback)
    long ancestorBlockNo = Long.MIN_VALUE;
    if (!bootstrap) {
      for (int i = branch.size() - 1; i >= 0; i--) {
        if (chainDb.get(branch.get(i).headerHash()).isPresent()) {
          ancestorHash = branch.get(i).headerHash();
          firstNew = i + 1;
          break;
        }
      }
      Optional<StoredBlock> ancestor = chainDb.get(ancestorHash);
      if (ancestor.isEmpty() && !isYoungGenesisRoot(ancestorHash)) {
        // The common ancestor is no longer in our store — it settled past k; too deep.
        return new ExecReport(
            ChainSelection.Outcome.REJECTED_TOO_DEEP,
            tipBlockNo,
            Long.MIN_VALUE,
            false,
            0,
            branch.size() - firstNew,
            0,
            0,
            false);
      }
      if (ancestor.isPresent()) {
        ancestorPoint = new LedgerPoint(ancestor.get().slotNo(), ancestorHash);
        ancestorBlockNo = ancestor.get().blockNo();
      } else {
        // Round 8 item 1: the fork is rooted at genesis. Origin is the common ancestor — the
        // store positions it at block -1 — so the rollback depth below is measured from there
        // and the unchanged k bound still applies.
        ancestorPoint = LedgerPoint.ORIGIN;
        ancestorBlockNo = -1;
      }
    }

    List<BlockHeader> suffix = branch.subList(firstNew, branch.size());
    int suffixBlocks = suffix.size();
    if (suffix.isEmpty()) {
      // The candidate is already fully on our chain (no-op) — a "switch" to where we already are.
      return new ExecReport(
          ChainSelection.Outcome.SWITCHED,
          tipBlockNo,
          ancestorBlockNo,
          !bootstrap,
          0,
          0,
          0,
          0,
          true);
    }

    // FOLLOW-3 (2026-07-13 review §A): the suffix head must LINK to the common ancestor. On a
    // normal
    // reorg it does by construction (ancestorHash is a branch header, or the fragment's anchor its
    // headers descend from). But a TORN (anchorHash, headers) read — the anchor slid ahead of the
    // headers between two un-atomic reads — yields a fallback anchor the suffix does not descend
    // from. Left to switchToFork this fails its linkage pre-check → reorg false → REJECTED_TOO_DEEP
    // →
    // an honest catch-up peer PERMANENTLY banned for a race. A non-linking anchor is never a real
    // >k long-range fork (the offered-points/provenance gate already rejects a foreign chain at
    // openFragment), so treat it as RETRYABLE: no bodies fetched, no ban, retried next tick once
    // the
    // atomic snapshot re-reads a consistent pair.
    if (!bootstrap && !java.util.Arrays.equals(suffix.get(0).prevHash(), ancestorHash)) {
      return new ExecReport(
          ChainSelection.Outcome.CANNOT_FETCH,
          tipBlockNo,
          ancestorBlockNo,
          true,
          0,
          suffixBlocks,
          0,
          0,
          false);
    }

    // A genuine ROLLBACK reorg (the ancestor is BELOW our tip) vs a linear forward EXTEND (the
    // ancestor IS our tip). The distinction gates chunking below.
    byte[] ancestor = ancestorHash; // effectively-final copy for the lambda
    boolean rollbackReorg =
        ancestorPoint != null
            && chainDb.tip().map(t -> !java.util.Arrays.equals(t.hash(), ancestor)).orElse(false);
    long rollbackDepth =
        rollbackReorg && ancestorBlockNo != Long.MIN_VALUE && tipBlockNo != Long.MIN_VALUE
            ? tipBlockNo - ancestorBlockNo
            : 0;
    // C5: refuse a fork deeper than k BEFORE fetching or judging it, as upstream refuses it before
    // validating (ChainSync's ForkTooDeep). The store's own check (switchToFork) would refuse it at
    // commit anyway — it measures from the highest tip ever adopted, which is at least our tip, so
    // this never refuses what the store would take — but under the synchronous enforcing gate the
    // branch is judged first, its ancestor state is not retained that deep, and the outcome was a
    // HELD_UNJUDGED every round: an untrusted long-range peer was never banned (only
    // REJECTED_TOO_DEEP bans) and the trusted #183 re-anchor was never reached. The trusted deep
    // executor (allowDeepRollback) is exempt: crossing k is its purpose.
    if (rollbackReorg && !allowDeepRollback && rollbackDepth > chainDb.maxRollbackDepth()) {
      return new ExecReport(
          ChainSelection.Outcome.REJECTED_TOO_DEEP,
          tipBlockNo,
          ancestorBlockNo,
          true,
          rollbackDepth,
          suffixBlocks,
          0,
          0,
          false);
    }

    // #184 / #184b: bound the adopted suffix to a FETCHABLE chunk — by BOTH a block-count cap and a
    // charged-body-BYTE cap (always at least one block). The LF-3 anchor-hold keeps the whole
    // >k-ahead gap in the fragment, so this suffix can be THOUSANDS of headers; and the Leios
    // blocks
    // ahead are large, so a 512-block COUNT chunk alone is hundreds of MB — far over the follow's
    // 4 s all-or-nothing fetch budget, so the fetch times out every tick and the tip never advances
    // (the live #184b wedge). Bounding by fetchable size keeps every chunk fetchable; adopting the
    // leading chunk commits progress each call and the next call resumes (its ancestor is the
    // just-committed chunk tip) — each chunk is a valid forward extension of the SAME branch, so
    // chunking never fabricates or reorders history.
    //
    // CHARGE, not raw declared bytes: a Leios ranking-block header declares block_body_size ≈ 0
    // (its
    // tx body is empty — Leios txs live in Endorser Blocks — while the fetched RB payload is
    // large),
    // so a pure declared-byte cap is INERT (the live follow-up finding: chunk=512 blk / 0.0 MB,
    // bodiesFetched=false — still wedged). So charge an under-declaring (0-byte) header a
    // conservative nominal (unknownBodyNominalBytes) — this bounds the chunk to a small fetchable
    // COUNT (maxAdoptBytes / nominal, ≈16 with the defaults) regardless of the missing declared
    // size. A header that declares a real (nonzero) size is charged that real size, so a net that
    // declares correctly (Conway Preview/Preprod, small blocks) keeps the fast count-capped path.
    //
    // Applies to a forward EXTEND (always) and to a TRUSTED DEEP re-anchor's post-fork catch-up
    // (allowDeepRollback) — so the deep reorg to a trusted seed actually completes rather than
    // dying on one unfetchable all-or-nothing fetch. An UNTRUSTED <k rollback reorg stays unchunked
    // (bounded by k anyway; #184 keeps it whole so a partial rollback can't strand us on a shorter
    // prefix a competing peer then out-scores, churning).
    boolean chunkable = !rollbackReorg || allowDeepRollback;
    if (chunkable && suffix.size() > 1) {
      int end = 0;
      long charged = 0;
      for (BlockHeader h : suffix) {
        long body = h.bodySize() > 0 ? h.bodySize() : unknownBodyNominalBytes;
        if (end >= 1 && (end >= maxAdoptChunk || charged + body > maxAdoptBytes)) {
          break; // keep the chunk fetchable; always admit at least one block (progress guarantee)
        }
        charged += body;
        end++;
      }
      if (end < suffix.size()) {
        suffix = suffix.subList(0, end);
      }
    }

    // A synchronous ledger gate (ENFORCE) judges a chunk before it is adopted, against the state at
    // the chunk's parent. A chunk that crosses an epoch boundary cannot be judged in one piece: the
    // blocks past the boundary need the state after the epoch transition, which the fold of the
    // blocks before them supplies. Cut the chunk at the boundary and adopt the leading leg; the
    // next
    // call resumes from the just-committed tip like any other chunk (see above) and judges the rest
    // against the real state. No block is adopted that this gate has not judged. MONITOR
    // (judgesAfterAdopt) does not cut: it judges after adoption and counts what it cannot judge.
    // C5: the bootstrap branch (an empty store) is cut too. Its next leg is then a forward
    // extension of the just-committed tip, judged against the state after the boundary, instead of
    // being adopted unjudged past it (ZD8) or, for the genesis successor of a snapshot-less boot
    // (judged as a forward extension of the unapplied origin), held for ever as unjudgeable.
    BranchLedgerValidator cutGate = branchLedgerValidator;
    if (cutGate != null && !cutGate.judgesAfterAdopt() && !rollbackReorg && suffix.size() > 1) {
      long[] slots = new long[suffix.size()];
      for (int i = 0; i < slots.length; i++) {
        slots[i] = suffix.get(i).slot();
      }
      int leg = cutGate.judgeablePrefix(true, slots);
      if (leg >= 1 && leg < suffix.size()) {
        suffix = suffix.subList(0, leg);
      }
    }

    int chunkBlocks = suffix.size();
    long chunkBytes = 0;
    for (BlockHeader h : suffix) {
      chunkBytes += Math.max(0L, h.bodySize());
    }

    Optional<List<ReorgCoordinator.ForkBlock>> built = branchBuilder.build(suffix);
    if (built.isEmpty()) {
      // Bodies unavailable (short/slow/timed-out fetch); leave the chain as-is, retry next tick.
      return new ExecReport(
          ChainSelection.Outcome.CANNOT_FETCH,
          tipBlockNo,
          ancestorBlockNo,
          !bootstrap,
          rollbackDepth,
          suffixBlocks,
          chunkBlocks,
          chunkBytes,
          false);
    }
    // X20: the same synchronous gate cuts the fetched chunk once more, where a block's effect on
    // the state depends on what adopting it obtains: a certifying block whose Endorser Block
    // closure the gate does not hold. The leg up to and including that block is judged and
    // adopted, the adopting fold obtains the closure, and the next call judges the rest against
    // the state that fold left. Nothing is held (owner ruling of 2026-10-14).
    List<ReorgCoordinator.ForkBlock> chunk = built.get();
    if (cutGate != null && !cutGate.judgesAfterAdopt() && !rollbackReorg && chunk.size() > 1) {
      int leg = cutGate.judgeablePrefix(chunk);
      if (leg >= 1 && leg < chunk.size()) {
        chunk = chunk.subList(0, leg);
        suffix = suffix.subList(0, leg);
        chunkBlocks = leg;
        chunkBytes = 0;
        for (BlockHeader h : suffix) {
          chunkBytes += Math.max(0L, h.bodySize());
        }
      }
    }
    // FOLLOW-5: re-validate against the tip AT COMMIT — the forge may have landed a competing block
    // on our tip during the (up to 4 s) body fetch. If the candidate is no longer Praos-preferred,
    // abort to a benign KEPT rather than roll the fresh forge off without the equal-height VRF
    // tie-break. Checked here, immediately before the commit, so the window between it and the
    // synchronized reorg is as small as possible.
    if (!commitGuard.getAsBoolean()) {
      return new ExecReport(
          ChainSelection.Outcome.KEPT,
          tipBlockNo,
          ancestorBlockNo,
          !bootstrap,
          rollbackDepth,
          suffixBlocks,
          chunkBlocks,
          chunkBytes,
          true);
    }
    // Deep-re-anchor UTxO self-heal (RCA lode/research/storage/utxo-reorg-view-corruption.md,
    // option 3). Capture the settled UTxO overlay's flushed frontier BEFORE the switch: a trusted
    // deep re-anchor can roll back to an ancestor below it (the overlay's fold frontier races ahead
    // of the chain store's durable tip on an orphaned fork), and the reorg's rollback can only
    // truncate the volatile layers — never value-undo the folded runs. The re-apply can only
    // advance
    // the frontier, so a pre-switch snapshot is the honest baseline for detecting a below-frontier
    // target afterwards. Only the trusted deep executor carries a guard; every other path is inert.
    // A1: validate the ordered candidate branch BEFORE anything is published. This is the gate the
    // multi-peer path never had — the branch builder checks identity, body commitment and wire
    // strictness, none of which establish transaction authorization or value conservation.
    // C5: ENFORCE, the default, judges here on the follow thread, before the switch, as upstream's
    // ChainSel validates a candidate through the LedgerDB before switchTo (ouroboros-consensus
    // Storage/ChainDB/Impl/ChainSel.hs:1287-1347 at release-ouroboros-consensus-4.2.0.0).
    // MONITOR (explicit opt-in) does not judge here. It pins the parent state and, after a
    // successful reorg, hands the chunk to one worker.
    BranchLedgerValidator ledgerGate = branchLedgerValidator;
    final byte[] commitGateAncestorHash = ancestorHash;
    Object monitorHandoff = null;
    ReorgCoordinator.BlockAdmission admission = null; // BF7: set for a judged switch
    // ZD53: decided HERE, against the tip now, not the entry snapshot. The forge is not under the
    // selection monitor, so a block it landed on our tip during the body fetch makes the live view
    // one block ahead of the common ancestor; "the live view IS the ancestor view" is then false and
    // the gate must reconstruct the ancestor state instead of judging against the wrong one.
    boolean forwardExtend =
        !bootstrap
            && rollbackDepth == 0
            && chainDb
                .tip()
                .filter(t -> Arrays.equals(t.hash(), commitGateAncestorHash))
                .isPresent();
    // ZD53 residual: "the live view IS the ancestor view" holds only while the tip stays at the
    // ancestor until the switch. A forge can land on the tip between the check above, the gate's
    // pin/judge, and the store switch; the pinned/judged state is then the wrong one. The guarded
    // switch re-checks this atomically with the store switch and aborts to a benign KEPT (nothing
    // mutated); the candidate is re-selected next round and, with the tip now above the ancestor,
    // takes the rollback (reconstruct) path.
    final java.util.function.BooleanSupplier switchGuard =
        (ledgerGate != null && forwardExtend)
            ? () ->
                commitGuard.getAsBoolean()
                    && chainDb
                        .tip()
                        .filter(t -> Arrays.equals(t.hash(), commitGateAncestorHash))
                        .isPresent()
            : commitGuard;
    final SyncTimers timers = syncTimers;
    if (ledgerGate != null && ledgerGate.judgesAfterAdopt()) {
      SyncTimers.Span gateSpan = timers.start();
      monitorHandoff = ledgerGate.captureForMonitor(ancestorPoint, forwardExtend, chunk);
      timers.stop(SyncTimers.Phase.FOLLOW_GATE, gateSpan, chunk.size());
      maybeEmitGateSummary(timers, ledgerGate);
    } else if (ledgerGate != null) {
      SyncTimers.Span gateSpan = timers.start();
      BranchLedgerValidator.Verdict verdict =
          ledgerGate.validate(ancestorPoint, forwardExtend, chunk);
      timers.stop(SyncTimers.Phase.FOLLOW_GATE, gateSpan, chunk.size());
      maybeEmitGateSummary(timers, ledgerGate);
      if (verdict.refuse()
          && forwardExtend
          && chainDb
              .tip()
              .filter(t -> !Arrays.equals(t.hash(), commitGateAncestorHash))
              .isPresent()) {
        // ZD53 residual: a forge landed on the tip during the judge, which then ran against the
        // (now wrong) live view. Its refusal is not evidence about the branch: keep our chain and
        // let the next round re-judge it on the reconstruct path. Nothing was mutated.
        return new ExecReport(
            ChainSelection.Outcome.KEPT,
            tipBlockNo,
            ancestorBlockNo,
            !bootstrap,
            rollbackDepth,
            suffixBlocks,
            chunkBlocks,
            chunkBytes,
            true);
      }
      if (verdict.refuse()
          && verdict.judgeOnLiveParent()
          && rollbackReorg
          && boundaryForkLiveJudge
          && !liveJudgeBackingOff(chunk)) {
        // BF7: held only because blocks lie past an epoch boundary after the ancestor. Judge them
        // where the state after the transition exists: on the live state, rolled back to the
        // ancestor inside the switch, each block before it is linked (reorgJudgedGuarded).
        LOG.log(
            System.Logger.Level.INFO,
            "BF7: the fork from ancestor slot "
                + ancestorPoint.slot()
                + " ("
                + chunk.size()
                + " block(s)) crosses an epoch boundary the ancestor state cannot be judged"
                + " across; judging it block by block on the live state inside the switch");
        admission = liveParentAdmission(ledgerGate);
      } else if (verdict.refuse()) {
        // Refused: return WITHOUT calling coordinator.reorg, so ChainDb and every derived sink are
        // left exactly as they were. The candidate is simply not adopted. C5: a branch the gate
        // could not judge is HELD, not rejected — no verdict on the branch, retried next round.
        return new ExecReport(
            verdict.decision() == BranchLedgerValidator.Decision.STATE_UNAVAILABLE
                ? ChainSelection.Outcome.HELD_UNJUDGED
                : ChainSelection.Outcome.REJECTED_INVALID,
            tipBlockNo,
            ancestorBlockNo,
            !bootstrap,
            rollbackDepth,
            suffixBlocks,
            chunkBlocks,
            chunkBytes,
            true);
      }
    }
    long frontierBefore =
        (allowDeepRollback && deepReanchorGuard != null && ancestorPoint != null)
            ? deepReanchorGuard.settledFrontierSlot()
            : Long.MIN_VALUE;
    // What sits above the common ancestor on OUR chain now: a switch displaces it, and if a block
    // of the branch is then rejected it is put back, so a rejected candidate never costs us our own
    // chain. Empty for a forward extension and for an ancestor below the settled tip, which the
    // store refuses (see displacedAbove). On a trusted deep re-anchor the displaced suffix can be
    // the whole volatile backlog, so this list is as long as that backlog.
    // CON-17: re-check the FOLLOW-5 commit guard and snapshot the displaced suffix atomically
    // with the store switch (see `ReorgCoordinator.reorgReportingGuarded`): a locally forged
    // block landing between the pre-commit guard above and the switch below is otherwise rolled
    // back without the equal-height VRF tie-break, or omitted from `displaced` and dropped by
    // `restoreDisplaced`. A guard that now fails aborts to KEPT with nothing mutated.
    SyncTimers.Span reorgSpan = timers.start();
    // Several locals are reassigned along this method's paths, so snapshot the commit inputs
    // into finals for the guarded call.
    final byte[] commitAncestorHash = ancestorHash;
    final LedgerPoint commitAncestorPoint = ancestorPoint;
    final List<ReorgCoordinator.ForkBlock> commitChunk = chunk;
    final long displacedBase = ancestorBlockNo;
    final boolean displacedBootstrap = bootstrap;
    Supplier<List<StoredBlock>> displacedProbe =
        () -> displacedAbove(commitAncestorHash, displacedBase, displacedBootstrap);
    ReorgCoordinator.GuardedSwitch guarded =
        admission == null
            ? coordinator.reorgReportingGuarded(
                commitAncestorHash,
                commitAncestorPoint,
                commitChunk,
                allowDeepRollback,
                switchGuard,
                displacedProbe)
            : coordinator.reorgJudgedGuarded(
                commitAncestorHash,
                commitAncestorPoint,
                commitChunk,
                allowDeepRollback,
                switchGuard,
                displacedProbe,
                admission);
    timers.stop(SyncTimers.Phase.FOLLOW_REORG, reorgSpan, chunk.size());
    if (guarded.guardAborted()) {
      return new ExecReport(
          ChainSelection.Outcome.KEPT,
          tipBlockNo,
          ancestorBlockNo,
          !bootstrap,
          rollbackDepth,
          suffixBlocks,
          chunkBlocks,
          chunkBytes,
          true);
    }
    List<StoredBlock> displaced = guarded.displaced();
    boolean displacedChain = displaced != null && !displaced.isEmpty();
    ReorgCoordinator.SwitchResult result = guarded.result();
    if (result.rejected() != null) {
      DisplacedRestore restore =
          restoreDisplaced(ancestorHash, ancestorPoint, displaced, result.rejected());
      if (allowDeepRollback && deepReanchorGuard != null && ancestorPoint != null) {
        // The switch DID happen before the block was rejected, so a deep rollback below the settled
        // overlay frontier has occurred and our own blocks were re-applied on top of it: run the
        // same self-heal as after a successful deep switch (idempotent; a no-op at or above the
        // frontier).
        deepReanchorGuard.rederiveIfBelowFrontier(ancestorPoint, frontierBefore);
      }
      Appended appended = Appended.NOTHING;
      BlockHeader committedHeader = null;
      int failedAt = result.rejected().index();
      if (failedAt > 0 && failedAt <= suffix.size()) {
        BlockHeader prefix = suffix.get(failedAt - 1);
        boolean kept =
            restore == DisplacedRestore.NONE
                || (restore == DisplacedRestore.ABORTED
                    && chainDb
                        .tip()
                        .filter(t -> Arrays.equals(t.hash(), prefix.headerHash()))
                        .isPresent());
        if (kept) {
          appended = Appended.PREFIX;
          committedHeader = prefix;
        }
      }
      // BF7: a block the live judge could not judge is a hold, and a judged switch that found the
      // store tip moved under it raced; neither is a finding against the block: nothing records it
      // as refused and its peer is not dropped. A hold backs the live judge off (see
      // noteLiveJudgeHold); a race is retried next round like any guard abort (KEPT).
      RuntimeException cause = result.rejected().cause();
      boolean held =
          cause instanceof ReorgCoordinator.BlockNotAdmitted refusal && refusal.unjudged();
      boolean raced = cause instanceof ReorgCoordinator.JudgedSwitchRaced;
      if (held) {
        noteLiveJudgeHold(result.rejected().point());
      }
      return new ExecReport(
          raced
              ? ChainSelection.Outcome.KEPT
              : held
                  ? ChainSelection.Outcome.HELD_UNJUDGED
                  : ChainSelection.Outcome.REJECTED_INVALID,
          tipBlockNo,
          ancestorBlockNo,
          !bootstrap,
          rollbackDepth,
          suffixBlocks,
          chunkBlocks,
          chunkBytes,
          true,
          held || raced ? null : result.rejected(),
          appended,
          committedHeader,
          displacedChain);
    }
    boolean switched = result.switched();
    if (switched && allowDeepRollback && deepReanchorGuard != null && ancestorPoint != null) {
      // ChainDb.rollbackToLocked never rolls the durable ImmutableDb below its settled tip, so
      // after
      // a SWITCHED deep re-anchor the local chain store holds the canonical chain up to the new
      // tip.
      // If the rollback fell below the folded frontier, re-derive the live UTxO from that canonical
      // local chain — the in-node equivalent of the genesis resync that recovers today. A no-op
      // when
      // the rollback stayed at or above the frontier (the volatile truncate already repaired it).
      deepReanchorGuard.rederiveIfBelowFrontier(ancestorPoint, frontierBefore);
    }
    if (switched && ledgerGate != null && monitorHandoff != null) {
      ledgerGate.enqueueMonitor(monitorHandoff);
    }
    Appended appended = Appended.NOTHING;
    BlockHeader committedHeader = null;
    if (switched && !suffix.isEmpty()) {
      appended = Appended.TIP;
      committedHeader = suffix.get(suffix.size() - 1);
    }
    return new ExecReport(
        switched ? ChainSelection.Outcome.SWITCHED : ChainSelection.Outcome.REJECTED_TOO_DEEP,
        tipBlockNo,
        ancestorBlockNo,
        !bootstrap,
        rollbackDepth,
        suffixBlocks,
        chunkBlocks,
        chunkBytes,
        true,
        null,
        appended,
        committedHeader,
        displacedChain);
  }

  /**
   * BF7: the judge of a {@link ReorgCoordinator#reorgJudgedGuarded} switch. Each block is a forward
   * extension of the live state at its parent, so it is judged exactly as the forward path judges
   * one: {@link BranchLedgerValidator#validate(LedgerPoint, boolean, List)} with {@code
   * forwardExtend}, which runs the epoch transition for the first block of a new epoch on the live
   * state and undoes it. A refusal stops the switch: {@code STATE_UNAVAILABLE} as a hold, anything
   * else as an invalid block.
   */
  private static ReorgCoordinator.BlockAdmission liveParentAdmission(BranchLedgerValidator gate) {
    return (index, block, parent) -> {
      BranchLedgerValidator.Verdict verdict = gate.validate(parent, true, List.of(block));
      if (verdict.refuse()) {
        throw new ReorgCoordinator.BlockNotAdmitted(
            verdict.detail(),
            verdict.decision() == BranchLedgerValidator.Decision.STATE_UNAVAILABLE);
      }
    };
  }

  /**
   * The blocks a switch from this ancestor would displace, oldest first. The store accepts a switch
   * only from an ancestor in its volatile fragment or at its settled tip
   * (ChainDb.switchToForkBody); the settler appends a block to the immutable store and then removes
   * it from the fragment, so a block below the immutable tip is never in the fragment, and the tip
   * only grows. Below the settled tip the switch is refused and nothing is displaced, so nothing is
   * read from the settled store (that read would materialise every block above the ancestor from
   * disk). Empty also for a bootstrap (no chain to displace).
   */
  List<StoredBlock> displacedAbove(byte[] ancestorHash, long ancestorBlockNo, boolean bootstrap) {
    if (bootstrap || ancestorBlockNo < chainDb.immutable().tipNumber().orElse(Long.MIN_VALUE)) {
      return List.of();
    }
    if (ancestorHash.length == 0) {
      // Round 8 item 1: the common ancestor is Origin — everything we hold is above it.
      return chainAboveOrigin();
    }
    return chainAbove(ancestorHash);
  }

  /** Our whole chain, oldest first: the blocks strictly above the Origin ancestor. */
  private List<StoredBlock> chainAboveOrigin() {
    List<StoredBlock> above = new java.util.ArrayList<>();
    Optional<StoredBlock> next = chainDb.next(null);
    while (next.isPresent()) {
      above.add(next.get());
      next = chainDb.next(next.get().hash());
    }
    return above;
  }

  /** Our chain's blocks strictly above {@code ancestorHash}, oldest first. */
  private List<StoredBlock> chainAbove(byte[] ancestorHash) {
    List<StoredBlock> above = new java.util.ArrayList<>();
    Optional<StoredBlock> next = chainDb.next(ancestorHash);
    while (next.isPresent()) {
      above.add(next.get());
      next = chainDb.next(next.get().hash());
    }
    return above;
  }

  /**
   * Put our own chain back above the common ancestor after a branch block was rejected: the
   * ordinary reorg, from the same ancestor, onto the blocks the switch displaced. Nothing to do for
   * a forward extension (the valid prefix of the branch stays, as it extends our chain).
   *
   * <p>CON-17 follow-up: the rejected-first-block switch returned with the monitors released, so a
   * locally forged block may have landed on the ancestor before this restore re-acquires the store.
   * The restore therefore goes through {@link ReorgCoordinator#reorgReportingGuarded} with a commit
   * guard that re-checks the live tip atomically with the switch (mirroring the CON-17 guard in
   * {@link #executeReport}): a guard abort is a benign outcome (the forged chain stays; the follow
   * re-evaluates next tick), never a {@link ReorgCoordinator.ChainRollbackRefusedException} — that
   * error means our chain could not be put back, which only a refused switch says.
   *
   * <p>Package-visible for deterministic unit tests of the restore guard.
   */
  DisplacedRestore restoreDisplaced(
      byte[] ancestorHash,
      LedgerPoint ancestorPoint,
      List<StoredBlock> displaced,
      ReorgCoordinator.RejectedBlock rejected) {
    if (displaced.isEmpty()) {
      return DisplacedRestore.NONE;
    }
    List<ReorgCoordinator.ForkBlock> ours = new java.util.ArrayList<>(displaced.size());
    byte[] prev = ancestorHash;
    for (StoredBlock b : displaced) {
      ours.add(
          new ReorgCoordinator.ForkBlock(
              new ChainDb.Block(b.blockNo(), b.slotNo(), b.hash(), prev, b.header(), b.body()),
              new LedgerPoint(b.slotNo(), b.hash()),
              b.body()));
      prev = b.hash();
    }
    long oursTipBlockNo = ours.get(ours.size() - 1).stored().blockNo();
    // The common ancestor was on our chain seconds ago (the first switch committed from it). If
    // it is gone now the restore cannot succeed and must fail loudly as before — the tip guard
    // below must not launder that chain loss into a benign abort.
    // M2: the empty (Origin) hash is never a stored block, so without the length check the
    // guard below is skipped exactly for an Origin ancestor. restoreGuardAllows already handles
    // it (a tip hash is never empty), so name it known.
    boolean ancestorKnown = chainDb.get(ancestorHash).isPresent() || ancestorHash.length == 0;
    // Round 11 item 2: a repair, not an adoption — re-folding our own displaced blocks emits
    // no adoption event (a rejected deep re-anchor stays silent).
    ReorgCoordinator.GuardedSwitch guarded =
        coordinator.reorgReportingGuardedWithoutAdoptionTrace(
            ancestorHash,
            ancestorPoint,
            ours,
            allowDeepRollback,
            ancestorKnown
                ? () -> restoreGuardAllows(chainDb.tip(), ancestorHash, oursTipBlockNo)
                : () -> true,
            () -> displacedAbove(ancestorHash, ancestorBlockNo(ancestorHash), false));
    if (guarded.guardAborted()) {
      return DisplacedRestore.ABORTED;
    }
    if (!guarded.result().switched()) {
      throw new ReorgCoordinator.ChainRollbackRefusedException(
          "our own chain could not be put back above the common ancestor (slot "
              + (ancestorPoint != null ? ancestorPoint.slot() : -1L)
              + ") after a block of a candidate branch was rejected at slot "
              + rejected.point().slot(),
          rejected.cause());
    }
    return DisplacedRestore.RESTORED;
  }

  /**
   * The CON-17 commit guard for {@link #restoreDisplaced}: whether the restore may proceed given
   * the live store tip. True when nothing landed in the rejected-first-block window (the tip is
   * still the common ancestor) or when the landed fork is strictly shorter than our displaced chain
   * (longest-chain still prefers ours). False when the live tip is longer or of equal height: it
   * may be the rightful (VRF-preferred) head — or already our displaced head, in which case there
   * is nothing to put back — so the restore aborts benignly instead of clobbering it without the
   * equal-height VRF tie-break. An empty tip is pathological (a store that lost its tip
   * mid-restore): allow the switch below to refuse, which throws as before.
   */
  static boolean restoreGuardAllows(
      Optional<StoredBlock> tip, byte[] ancestorHash, long oursTipBlockNo) {
    if (tip.isEmpty()) {
      return true;
    }
    StoredBlock t = tip.get();
    if (Arrays.equals(t.hash(), ancestorHash)) {
      return true;
    }
    return t.blockNo() < oursTipBlockNo;
  }

  /** The stored block number of {@code ancestorHash}, or {@code Long.MIN_VALUE} when unknown. */
  private long ancestorBlockNo(byte[] ancestorHash) {
    return chainDb.get(ancestorHash).map(StoredBlock::blockNo).orElse(Long.MIN_VALUE);
  }
}
