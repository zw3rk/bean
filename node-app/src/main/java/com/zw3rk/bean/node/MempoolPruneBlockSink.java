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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.StandaloneTxEnvelope;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * A {@link BlockSink} that keeps the shared mempool consistent with the adopted chain: on each
 * adopted block it drops the transactions that block confirmed and revalidates the rest against the
 * now-current live UTxO.
 *
 * <p><b>Why this exists.</b> {@code FullNodeMain}'s multi-peer follow path prunes the mempool
 * <em>only when bean itself forges</em> ({@code onForged}). It never pruned the mempool on adopting
 * <em>other</em> nodes' blocks — so between bean's (infrequent) leader slots the mempool
 * accumulated every transaction pulled over N2N {@code TxSubmission2}, including transactions that
 * other pools already confirmed on-chain. The forge then dumps the whole accumulated set into a
 * block (e.g. 177 txs where the network's blocks carried 2), and those already-spent inputs make
 * the block <b>invalid</b> — so the network rejects it and every bean block orphaned. This sink
 * closes that gap, mirroring {@code NodeFollower}'s single-peer prune (setCurrentSlot → remove →
 * revalidate).
 *
 * <p><b>Ordering.</b> Must run <em>after</em> the UTxO sink in the composite so {@code revalidate}
 * sees the block's spends (and, on rollback, the restored UTxO). Best-effort and defensive: a
 * decode failure is logged and skipped — it must never stall the follow loop (cf. {@code
 * LedgerStateTracker}).
 */
public final class MempoolPruneBlockSink implements BlockSink, AutoCloseable {

  private static final System.Logger LOG = System.getLogger(MempoolPruneBlockSink.class.getName());

  private final Mempool mempool;
  private final EbFoldingBlockSink.ClosureResolver ebClosure;

  /**
   * MW7 — resolves a Dijkstra CertRB's parent (announcing RB) header hash to that parent's
   * <em>announce slot</em> (the slot the certified EB's closure is keyed under — see {@link
   * #addCertifiedEbTxIds}). Mirrors the parent-announcement resolver {@code EbFoldingBlockSink}
   * uses for the UTxO fold; typically a ChainDb header lookup. {@code null} ⇒ no
   * certification-gated drain (non-Leios / tests), so behaviour is byte-identical to the MW4
   * baseline.
   */
  private final Function<byte[], Optional<EbFoldingBlockSink.Announced>> parentAnnouncement;

  /**
   * Adopt-throughput Fix A (lode/plan/leios-adopt-throughput-under-load.md): the deferred-prune
   * state, live only <em>inside</em> a {@link #beginReorgBatch()} … {@link #endReorgBatch()}
   * bracket (which {@link ReorgCoordinator#reorg} wraps around its per-block apply loop). While
   * {@code batching}, {@link #applyBlock} accumulates each block's confirmed ids into {@code
   * pendingIds} and tracks {@code pendingMaxSlot} instead of pruning per block; {@code
   * endReorgBatch} then does the single {@link Mempool#pruneConfirmed} against the fully-folded
   * live UTxO — {@code O(blocks × mempool)} → {@code O(chunks × mempool)}. Applying a block
   * <em>outside</em> a bracket (settled replay, a lone direct {@code applyBlock}) prunes per-block
   * immediately, so an unflushed accumulation can never leak. Confined to the single follow/replay
   * thread (the sink's existing single-writer contract), so the plain buffer needs no
   * synchronization.
   */
  private volatile boolean batching;

  private final List<byte[]> pendingIds = new ArrayList<>();

  /**
   * R1: the union of the chunk's spent inputs, or {@code null} once any block in the chunk could
   * not be fully accounted for — a partial union must never reach the no-op detector, so the whole
   * chunk then takes the full pass. Reset to an empty list (not null) when a batch opens.
   */
  private List<Transaction.Input> pendingSpentInputs = new ArrayList<>();

  private long pendingMaxSlot = Long.MIN_VALUE;

  /**
   * #204: the last block applied inside the open batch — the point the held set will describe once
   * {@link #endReorgBatch()} flushes. Held here rather than published per block because until that
   * flush the mempool has been reconciled with <em>no</em> point in the chunk.
   */
  private LedgerPoint pendingTip;

  /**
   * True from {@link #adoptionScope()} until that scope closes. Only a rollback inside an open
   * adoption can establish that the adoption is a forward extension ({@link
   * Mempool#forwardAdoptionInFlight()}); a rollback outside one (a single-peer follow) leaves the
   * flag alone. Same single-writer thread as the batch state.
   */
  private volatile boolean adoptionOpen;

  /** Serializes scope publication with worker flag clears; never held during reconciliation. */
  private final Object adoptionLock = new Object();

  /**
   * Each queued close may clear flags only for the adoption that submitted it. Scopes are serial
   * on the single adoption writer, like the batch buffers; only their worker drains overlap.
   */
  private volatile long adoptionGeneration;

  /**
   * E42 Fix 2 kill switch: {@code -Dcardano.bean.mempool.forwardRollbackSkipRevalidate} (default
   * {@code true}). {@code false} restores the rollback-time {@link Mempool#revalidate()} on every
   * forward adoption, without a rebuild.
   */
  static final String FORWARD_ROLLBACK_SKIP_PROP =
      "cardano.bean.mempool.forwardRollbackSkipRevalidate";

  private static final boolean FORWARD_ROLLBACK_SKIP_DEFAULT =
      !"false".equalsIgnoreCase(System.getProperty(FORWARD_ROLLBACK_SKIP_PROP, "true"));

  static {
    // Once per JVM, when the follow wiring first loads the sink: which way the switch is.
    LOG.log(
        System.Logger.Level.INFO,
        "mempool-prune: forward-adoption rollback revalidate skip "
            + (FORWARD_ROLLBACK_SKIP_DEFAULT ? "ON" : "OFF")
            + " (-D"
            + FORWARD_ROLLBACK_SKIP_PROP
            + "="
            + FORWARD_ROLLBACK_SKIP_DEFAULT
            + ")");
  }

  /** The kill switch for this sink; {@link #setForwardRollbackSkipRevalidate} is the test seam. */
  private volatile boolean forwardRollbackSkipRevalidate = FORWARD_ROLLBACK_SKIP_DEFAULT;

  /**
   * E42 Fix 2: a forward rollback skipped its {@link Mempool#revalidate()}, and the pass is still
   * owed. The held set was already reconciled at the rollback point, so nothing is stale; what the
   * skipped pass would still have done is the wall-clock part (a TTL or validity bound that tripped
   * since the last reconciliation). The next reconciliation pays it: the batch flush's full {@link
   * Mempool#pruneConfirmed} when a block is applied, an explicit revalidate in the flush when none
   * is, or, if no batch ever runs, the scope close. Same single-writer thread as the batch state.
   */
  private boolean revalidateDeferred;

  /** Test seam for the kill switch ({@link #FORWARD_ROLLBACK_SKIP_PROP}). */
  void setForwardRollbackSkipRevalidate(boolean skip) {
    this.forwardRollbackSkipRevalidate = skip;
  }

  // ---- P1: async reconciliation off the block-adoption critical path ----
  //
  // <p>{@code Mempool.pruneConfirmed}/{@code revalidate} cost O(mempool) under the mempool monitor
  // (measured 15-50 ms per adopted block, 428-511 ms empty-block relay stalls). In async mode the
  // adoption thread only decodes the block (confirmed ids + spent inputs, no mempool lock) and
  // enqueues a work item; a single daemon worker ({@code bean-mempool-prune}) runs the exact same
  // reconcile logic in FIFO order, so {@code pruneConfirmed}/{@code rollbackTo} ordering — and
  // the batch/reorg semantics — are identical to sync mode, only later. The UTxO sink already
  // applied the block before this sink runs, so the live UTxO the worker reads is the one each
  // enqueued point describes, in order.
  //
  // <p>Safe for forging with no forge-side change: readiness is still published by the worker only
  // after each reconcile completes ({@link #publishReadiness}), so {@code ProducerWiring}'s
  // exact-tip gate ({@code Mempool#revalidatedAtMatches}, plus the bounded {@code
  // ForgeReconcileWait} on the mempool's own change signal when configured) skips — or briefly
  // waits — exactly as it does for a slow synchronous reconcile. Adoption and peer header serving
  // never block on the prune.
  //
  // <p>Off by default for directly-constructed sinks, so every existing unit test stays
  // synchronous; the live node enables it in {@code NodeBootstrap} unless {@code
  // -Dcardano.bean.mempool.prune.async=false}.

  /** Kill switch: {@code -Dcardano.bean.mempool.prune.async=false} restores synchronous adoption. */
  static final String ASYNC_PROP = "cardano.bean.mempool.prune.async";

  /** Live boot reads this once: async unless explicitly disabled. Direct constructors stay sync. */
  static boolean asyncEnabledByDefault() {
    return !"false".equalsIgnoreCase(System.getProperty(ASYNC_PROP, "true"));
  }

  /** A unit of reconcile work. The worker processes these strictly FIFO (see {@link #asyncLoop}). */
  private interface Op {}

  /** One adopted block's decoded reconcile input: confirmed ids + complete-or-null spends. */
  private record Apply(LedgerPoint point, List<byte[]> ids, List<Transaction.Input> spent)
      implements Op {}

  /** A rollback with its forward-only verdict precomputed on the adoption thread. */
  private record Rollback(LedgerPoint point, boolean forward) implements Op {}

  /** Open a reorg-apply batch. */
  private record Begin() implements Op {}

  /** Close the batch and flush. */
  private record End(long generation) implements Op {}

  /** The adoption-scope close: pay an owed revalidate, then clear the in-flight flags, in order. */
  private record ScopeClose(long generation) implements Op {}

  /** A block whose body failed to decode on the adoption thread: fail closed on the worker. */
  private record Fail(LedgerPoint point, RuntimeException cause) implements Op {}

  /** Barrier: completed once every op submitted before it has been processed. */
  private record Barrier(CompletableFuture<Void> done) implements Op {}

  /** Shutdown sentinel: processed after every prior op, then the worker exits. */
  private record Poison() implements Op {}

  private volatile boolean async;

  private LinkedBlockingQueue<Op> asyncQueue;

  private Thread asyncWorker;

  /** {@code pruneConfirmed} executions (sync + worker). Test observability for coalescing. */
  private final AtomicLong pruneCalls = new AtomicLong();

  /**
   * Test seam: when non-null the worker awaits it before every dequeued work item, so a test can
   * queue a deterministic backlog and then release it. Null in production.
   */
  private volatile CountDownLatch workerGate;

  /** Set once {@link #close()} has run; further submissions fail fast instead of being dropped. */
  private volatile boolean closed;

  /**
   * Enables the async serialized worker. Idempotent; call once before first use (the live node
   * does this at boot). Disabling once enabled is refused: work already queued must keep its FIFO
   * order on the worker.
   */
  public synchronized void setAsync(boolean enable) {
    if (!enable) {
      if (async) {
        throw new IllegalStateException(
            "MempoolPruneBlockSink: async mode cannot be disabled once enabled");
      }
      return;
    }
    if (async) {
      return;
    }
    if (closed) {
      throw new IllegalStateException("MempoolPruneBlockSink is closed");
    }
    asyncQueue = new LinkedBlockingQueue<>();
    Thread worker = new Thread(this::asyncLoop, "bean-mempool-prune");
    worker.setDaemon(true);
    worker.setUncaughtExceptionHandler(NodeFatal.HANDLER);
    async = true;
    worker.start();
    asyncWorker = worker;
  }

  /** Whether the async worker is enabled. */
  boolean isAsync() {
    return async;
  }

  /** {@link #pruneCalls} for tests. */
  long pruneCallsForTest() {
    return pruneCalls.get();
  }

  /** Installs ({@code non-null}) or removes ({@code null}) the worker gate. Test seam. */
  void workerGateForTest(CountDownLatch gate) {
    this.workerGate = gate;
  }

  /** Whether the worker thread exists and is alive. Test seam. */
  boolean workerAliveForTest() {
    Thread worker = asyncWorker;
    return worker != null && worker.isAlive();
  }

  /**
   * Blocks until every block submitted before this call has been reconciled (pruned or rolled
   * back) on the worker. A no-op when async mode is off: every call above already completed
   * synchronously. The forge path does not need this: its exact-tip readiness gate (plus the
   * bounded {@code ForgeReconcileWait} when configured) already waits only when the mempool lags
   * the selected tip.
   */
  public void awaitReconciled() throws InterruptedException {
    LinkedBlockingQueue<Op> queue = asyncQueue;
    if (queue == null || closed) {
      // Sync mode, or closed after draining: everything submitted is already reconciled.
      return;
    }
    CompletableFuture<Void> done = new CompletableFuture<>();
    synchronized (this) {
      if (closed) {
        return;
      }
      queue.add(new Barrier(done));
    }
    try {
      done.get();
    } catch (ExecutionException impossible) {
      // The worker completes barriers normally; this is unreachable.
      throw new IllegalStateException("mempool-prune barrier failed", impossible);
    }
  }

  /**
   * As {@link #awaitReconciled()}, bounded: returns {@code true} once reconciled, {@code false} on
   * timeout.
   */
  public boolean awaitReconciled(long timeout, TimeUnit unit) throws InterruptedException {
    LinkedBlockingQueue<Op> queue = asyncQueue;
    if (queue == null || closed) {
      return true;
    }
    CompletableFuture<Void> done = new CompletableFuture<>();
    synchronized (this) {
      if (closed) {
        return true;
      }
      queue.add(new Barrier(done));
    }
    try {
      done.get(timeout, unit);
      return true;
    } catch (ExecutionException impossible) {
      throw new IllegalStateException("mempool-prune barrier failed", impossible);
    } catch (TimeoutException timedOut) {
      return false;
    }
  }

  /**
   * Drains every queued reconcile (FIFO) and stops the worker. Idempotent. The thread is a daemon,
   * so a sink that is never closed still cannot keep the JVM alive; closing only guarantees the
   * queued work is actually applied. Submissions after close fail fast.
   */
  @Override
  public synchronized void close() {
    Thread worker = asyncWorker;
    LinkedBlockingQueue<Op> queue = asyncQueue;
    if (worker == null || queue == null) {
      closed = true;
      return;
    }
    closed = true;
    queue.add(new Poison());
    try {
      worker.join();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      asyncWorker = null;
      asyncQueue = null;
    }
  }

  /** Enqueue one unit of reconcile work; fails fast after {@link #close()}. */
  private synchronized void submit(Op op) {
    if (closed || asyncQueue == null) {
      throw new IllegalStateException("MempoolPruneBlockSink is closed");
    }
    asyncQueue.add(op);
  }

  /** The worker: strictly FIFO, with consecutive immediate prunes coalesced (see below). */
  private void asyncLoop() {
    try {
      for (; ; ) {
        Op op = asyncQueue.take();
        if (op instanceof Poison) {
          return;
        }
        CountDownLatch gate = workerGate;
        if (gate != null) {
          gate.await();
        }
        try {
          dispatch(op);
        } catch (RuntimeException | Error stepFailed) {
          LOG.log(
              System.Logger.Level.WARNING,
              "mempool-prune: async reconcile step failed: " + stepFailed);
          publishReadiness(null);
        }
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /** Runs one queued op on the worker. Every branch is the sync logic, only later. */
  private void dispatch(Op op) {
    if (op instanceof Apply apply) {
      dispatchApply(apply);
    } else if (op instanceof Rollback rollback) {
      rollbackCore(rollback.point, null, rollback.forward);
    } else if (op instanceof Begin) {
      beginCore();
    } else if (op instanceof End end) {
      endCore(end.generation);
    } else if (op instanceof ScopeClose close) {
      scopeCloseOnWorker(close.generation);
    } else if (op instanceof Fail failed) {
      handleDecodeFailure(failed.point, failed.cause);
    } else if (op instanceof Barrier barrier) {
      barrier.done.complete(null);
    } else {
      throw new AssertionError("unknown mempool-prune op: " + op);
    }
  }

  /**
   * Runs one adopted block's reconcile on the worker, coalescing consecutive pending immediate
   * prunes into a single {@code pruneConfirmed}. While an earlier prune is still running, every
   * further block adopted outside a batch just extends the union this one prune drains: the union
   * of ids in arrival order, the union of spends (poisoned to the full pass when ANY block was
   * unaccountable, exactly as sequential prunes would each force), at the latest slot, publishing
   * the latest tip. Inside a batch every block only accumulates O(ids) anyway, so those run one by
   * one and keep their per-block clock ticks.
   */
  private void dispatchApply(Apply first) {
    if (batching) {
      reconcile(first.point, first.ids, first.spent);
      return;
    }
    List<byte[]> ids = new ArrayList<>(first.ids);
    List<Transaction.Input> spent = first.spent == null ? null : new ArrayList<>(first.spent);
    LedgerPoint tip = first.point;
    Op next;
    while ((next = asyncQueue.peek()) instanceof Apply) {
      Apply coalesced = (Apply) asyncQueue.poll();
      ids.addAll(coalesced.ids);
      if (spent == null || coalesced.spent == null) {
        spent = null;
      } else {
        spent.addAll(coalesced.spent);
      }
      tip = coalesced.point;
    }
    // The batch flag cannot have flipped mid-run: only a Begin op flips it, and the peek loop
    // stops at the first non-Apply. So this is still an immediate prune — one call, in order.
    reconcile(tip, ids, spent);
  }

  public MempoolPruneBlockSink(Mempool mempool) {
    this(mempool, null, null);
  }

  /**
   * @param ebClosure the raw tx bodies of an Endorser Block's closure, keyed by the EB's
   *     <em>(announce slot, EB hash)</em> — the SAME source {@code EbFoldingBlockSink} folds into
   *     the UTxO (P1: the slot alone is not an identity — two EBs can share an announce slot). Used
   *     ONLY by the MW7 certification-gated drain ({@link #addCertifiedEbTxIds}): at a Dijkstra
   *     CertRB, the closure of the EB the block certifies (announced by its parent) is looked up
   *     here and drained. On a Leios net most transactions are confirmed inside EBs, not the
   *     ranking block, so without this the mempool keeps (and re-diffuses / re-forges) certified EB
   *     txs forever. It is <b>not</b> consulted at an announcing RB: an announced-but-uncertified
   *     EB's txs are not yet on chain (upstream confirms them only at the CertRB — Dijkstra {@code
   *     Leios.hs} {@code applyLeiosClosure}), so draining them at announcement would strand them if
   *     the EB is never certified (the announce-time-drain bug, Q1). Effective only together with a
   *     non-null {@code parentAnnouncement}; {@code null} ⇒ RB-body drain only (pre-Leios /
   *     non-demo wire).
   * @param parentAnnouncement MW7: resolves a CertRB's parent-header hash to the parent's
   *     announcement (announce slot + announced EB hash), so a <em>certified</em> EB's txs are
   *     drained at the CertRB (keyed by that exact EB). Closes the gap where an EB fetched only
   *     AFTER its announcing RB was adopted was never drained at its certification event, leaving
   *     certified txs to bloat a relaxed mempool (the magic-164 wedge). {@code null} ⇒ RB-body
   *     drain only (no EB drain at all).
   */
  public MempoolPruneBlockSink(
      Mempool mempool,
      EbFoldingBlockSink.ClosureResolver ebClosure,
      Function<byte[], Optional<EbFoldingBlockSink.Announced>> parentAnnouncement) {
    this.mempool = mempool;
    this.ebClosure = ebClosure;
    this.parentAnnouncement = parentAnnouncement;
  }

  /**
   * R1: the inputs the ranking block's own transactions spent, or {@code null} when that set cannot
   * be proven COMPLETE.
   *
   * <p>The no-op detector's caller contract is total: {@code blockSpentInputs} must be every input
   * the adopted block took from the ledger, because the detector concludes "no held transaction was
   * invalidated" from that set alone. An input we fail to report is an input the detector will not
   * check, and the pass it then skips is exactly the pass that would have dropped a held
   * double-spend. So every uncertainty returns {@code null}, which takes the full pass — the same
   * behaviour as before R1. Being wrong here is silent, so this fails closed.
   */
  // Package-private so the fail-closed property can be pinned directly; see
  // Regression_r1_prune_sink_reports_spent_inputs_or_declines.
  static List<Transaction.Input> blockSpentInputsOrNull(byte[] rawBlock) {
    BlockView block;
    try {
      block = BlockView.decode(eraWrapped(rawBlock));
    } catch (RuntimeException undecodable) {
      return null; // cannot enumerate what it spent
    }
    if (!block.isParsed()) {
      // Not a Conway/Dijkstra body: blockTxIds() yields no ids, but the UTxO fold may still have
      // mutated the base. We cannot enumerate the spends, so we must not license a skipped pass.
      return null;
    }
    return blockSpentInputsOrNull(ConwayShapedBody.of(block));
  }

  private static List<Transaction.Input> blockSpentInputsOrNull(ConwayBlockBody body) {
    if (body == null) {
      return null;
    }
    List<Transaction.Input> spent = new ArrayList<>();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      // An is_valid=false transaction spends only its collateral, which the mempool does not model
      // as a read input; treating it like a normal spend would be wrong, and skipping it would make
      // the set incomplete. Neither is safe to guess, so defer to the full pass.
      if (!bt.valid()) {
        return null;
      }
      if (!bt.decoded()) {
        // ConwayBlockBody contained a transaction whose body this era's decoder refused, so its
        // inputs are unknown — NOT empty. Returning a set that silently omits them would license
        // the fast path to skip the full pass while a mempool transaction spending one of those
        // inputs stays admitted. Defer to the full pass, exactly as the is_valid=false case does.
        return null;
      }
      spent.addAll(bt.tx().inputs());
    }
    return spent;
  }

  /**
   * R1: extend {@code spent} with the inputs of the certified-EB closure this block confirms,
   * mirroring {@link #addCertifiedEbTxIds} exactly. Returns {@code false} when the closure's spends
   * cannot be proven complete, in which case the caller must fall back to the full pass.
   *
   * <p>On a Leios net most transactions are confirmed inside EBs, so a closure whose inputs are
   * unaccounted for is the likeliest way to hand the detector a partial set. Note the resolver may
   * be absent here while {@code EbFoldingBlockSink} still folds the closure into the UTxO — the
   * base would then move under inputs this sink cannot see — so an absent resolver is itself a
   * reason to decline.
   */
  private boolean addCertifiedEbSpentInputs(
      EbFoldingBlockSink.Announced announced,
      Optional<List<byte[]>> resolvedClosure,
      List<Transaction.Input> spent) {
    if (parentAnnouncement == null || ebClosure == null) {
      return false; // a CertRB's closure could have been folded without us being able to see it
    }
    if (announced == null) {
      return true; // not a CertRB: no closure was applied, so the RB-body spends are the whole set
    }
    if (resolvedClosure.isEmpty()) {
      return false; // certified, but we cannot read what it spent
    }
    for (byte[] body : resolvedClosure.get()) {
      try {
        spent.addAll(closureEntryTx(body).inputs());
      } catch (RuntimeException undecodable) {
        return false; // one unreadable body makes the whole set partial
      }
    }
    return true;
  }

  /**
   * Decode one EB-closure entry to its transaction.
   *
   * <p>A closure entry is a Dijkstra {@code transaction_mempool} and comes in <b>two</b> wire
   * shapes: the standalone {@code transaction} array (what a peer diffuses, and what {@code
   * EbTxStore} keeps), or a bare {@code transaction_body} map (the #129 vectors; our own EB forge
   * served this shape until N27). {@code UtxoBlockDiff#applyEndorserTx} and {@code
   * LedgerStateTracker#applyTxBody} both branch on that; this collector did not, and handed the
   * array form straight to {@link ConwayTx#decodeBody} — which wants a map. Every certified EB then
   * threw here, the collector declined, and the incremental prune fast path was dead on a Leios net
   * (the full pass still ran, so the mempool stayed CORRECT — the cost was the fast path, plus a
   * decode-failure dump per closure once {@code -Dcardano.bean.ledger.bodyDumpOnFailure} is armed).
   */
  private static Transaction closureEntryTx(byte[] entry) {
    boolean standalone =
        entry.length > 0 && new CborReader(MemorySegment.ofArray(entry)).peekMajorType() == 4;
    return standalone ? ConwayTx.decodeTransaction(entry).body() : ConwayTx.decodeBody(entry);
  }

  /** Test seam for {@link #closureEntryTx}: the two admissible closure-entry wire shapes. */
  static List<Transaction.Input> closureEntryInputs(byte[] entry) {
    return closureEntryTx(entry).inputs();
  }

  /**
   * The transaction ids confirmed by a raw ranking block — Conway <em>or</em> Dijkstra (arm-8
   * Leios); empty for any other era or an undecodable block. Dijkstra is the magic-164 tip: gating
   * on {@code isConway()} alone returned no ids for every Dijkstra block, so the follow path never
   * pruned confirmed txs and the mempool grew unbounded to its byte budget and wedged admission
   * (#133).
   *
   * <p>Accepts <b>both</b> block byte shapes that reach a drain: the era-wrapped {@code
   * cardanoBlock} union arm the follow path delivers (optionally still tag-24 wrapped), and the
   * <b>bare</b> {@code conway_block} the Conway forge path's {@code Forged.block()} carries (#199 —
   * see {@link #eraWrapped(byte[])}).
   */
  public static List<byte[]> blockTxIds(byte[] rawBlock) {
    BlockView block = BlockView.decode(eraWrapped(rawBlock));
    if (!block.isParsed()) { // parsed == Conway or Dijkstra; other eras carry no Conway body here
      return List.of();
    }
    // Conway's four segwit segments, a legacy segregated Dijkstra ranking block (the cert segments
    // carry no txs), or a CIP-176 non-segregated Dijkstra body — ConwayShapedBody yields the
    // transactions for all three (task #184), matching NodeFollower's single-peer prune path.
    return blockTxIds(ConwayShapedBody.of(block));
  }

  private static List<byte[]> blockTxIds(ConwayBlockBody body) {
    if (body == null) {
      return List.of();
    }
    List<byte[]> ids = new ArrayList<>(body.transactions().size());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      ids.add(bt.tx().txId());
    }
    return ids;
  }

  /**
   * #199: normalize block bytes to the era-wrapped {@code cardanoBlock} union arm ({@code [eraIdx,
   * eraBlock]}) that {@link BlockView#decode(byte[])} expects. The follow path always delivers that
   * form (optionally tag-24 wrapped), and both Dijkstra forge arms put it in {@code Forged.block()}
   * — but the <b>Conway</b> forge arm's {@code Forged.block()} is the <b>bare</b> {@code
   * conway_block} ({@code [header, tx_bodies, …]}; {@code ForgeLoop} adds the envelope only to the
   * ChainDb/wire copy). Feeding that bare form to {@code BlockView.decode} read the header (an
   * array, major type 4) where the era index (a uint, major type 0) belongs, so <em>every</em>
   * forged Conway slot threw {@code CborException} out of the {@code onForged} drain and aborted
   * the producer's slot pass (the 2026-07-16 preview/preprod "slot skipped on error" regression).
   *
   * <p>Disambiguation is exact, not a guess: after the optional tag-24 strip, a {@code
   * cardanoBlock}'s first array element is the era index (uint), a bare block's is its header
   * (array). Bare bytes can only originate from the Conway forge arm — both Dijkstra arms forge the
   * union-arm form — so wrapping with the Conway index reconstructs the exact envelope {@code
   * ForgeLoop} builds for the same bytes.
   */
  private static byte[] eraWrapped(byte[] rawBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawBlock));
    if (r.peekMajorType() == 6) {
      return rawBlock; // tag-24 (Serialised) wrapper — BlockView.decode strips it itself
    }
    r.readArrayHeader();
    if (r.peekMajorType() == 0) {
      return rawBlock; // already the cardanoBlock union arm: [eraIdx (uint), eraBlock]
    }
    // Bare Conway forge block ([header, ...segments]) — re-add the era envelope it lacks.
    return new CborWriter(2 + rawBlock.length)
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeEncoded(rawBlock)
        .toByteArray();
  }

  @Override
  public void applyDecoded(com.zw3rk.bean.consensus.runtime.PreDecodedBlock pre) {
    AdoptionPhaseTimers t = RECONCILE_TIMERS ? AdoptionPhaseTimers.current() : null;
    if (t != null) {
      t.sinkEnter();
    }
    try {
      if (pre.decoded() && pre.view() != null) {
        applyDecodedBlock(pre.point(), pre.view(), pre.body());
        return;
      }
      applyBlock(pre.point(), pre.rawBlock());
    } finally {
      if (t != null) {
        t.sinkExit();
      }
    }
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    AdoptionPhaseTimers t = RECONCILE_TIMERS ? AdoptionPhaseTimers.current() : null;
    if (t == null) {
      applyBlockUntimed(point, rawBlock);
      return;
    }
    t.sinkEnter();
    try {
      applyBlockUntimed(point, rawBlock);
    } finally {
      t.sinkExit();
    }
  }

  private void applyBlockUntimed(LedgerPoint point, byte[] rawBlock) {
    // Re-delivery guard (E21 review): a late self-adopt of a block the reorg heal already applied
    // arrives after later blocks. Re-running the prune at that older slot would move the validity
    // clock backwards and publish readiness at a point below the tip. The held set is already
    // reconciled past it, so skip. Inside a batch readiness is withdrawn (null), so this never
    // fires there.
    LedgerPoint reconciled = mempool.revalidatedAt();
    if (reconciled != null && point.slot() < reconciled.slot()) {
      LOG.log(
          System.Logger.Level.DEBUG,
          "mempool-prune: skipping re-delivered block at slot "
              + point.slot()
              + " (already reconciled at slot "
              + reconciled.slot()
              + ")");
      return;
    }
    try {
      BlockView block = BlockView.decode(eraWrapped(rawBlock));
      ConwayBlockBody body = block.isParsed() ? ConwayShapedBody.of(block) : null;
      applyDecodedBlock(point, block, body);
    } catch (RuntimeException e) {
      if (async) {
        // Decode needs no mempool state, but the fail-closed fallout (poison the chunk, withdraw
        // readiness) touches worker-owned state — order it through the queue.
        submit(new Fail(point, e));
        return;
      }
      handleDecodeFailure(point, e);
    }
  }

  private void applyDecodedBlock(LedgerPoint point, BlockView block, ConwayBlockBody body) {
    final List<byte[]> ids;
    final List<Transaction.Input> spent;
    try {
      List<byte[]> collected = new ArrayList<>(blockTxIds(body));
      final int bodyTxs = collected.size();
      // NO announce-time EB drain (Q1 fix — the retired MW4/#131 heuristic). An EB's closure is
      // keyed
      // by its ANNOUNCE slot, which equals its announcing RB's own slot (Dijkstra Leios.hs
      // headerLeiosAnnouncement: pointSlotNo = hbSlotNo). The old MW4 drained
      // ebTxsForSlot(point.slot())
      // at every adopted RB, so it fired exactly at the announcing RB — draining an EB's txs the
      // instant it was ANNOUNCED, before any child CERTIFIES it. Upstream confirms an EB's txs only
      // at
      // its direct-child CertRB (applyLeiosClosure; Forker.hs resolveLeiosClosure returns the
      // closure
      // only for a CertRB), so an announced-but-uncertified EB is not yet on chain and its txs must
      // stay in the mempool. Draining at announcement stranded bean's own mempool-overflow txs (a
      // non-empty forged EB whose closure is held at the announce slot) whenever that EB was never
      // certified. The cert-time drain below (MW7) is the correct, certification-gated replacement.
      // MW7: drop the txs of the EB this block CERTIFIES (a Dijkstra CertRB). The certified EB was
      // announced by this block's PARENT, so its closure is keyed by the parent's announce slot.
      // The
      // certification-gated drain removes them at the CertRB (mirroring EbFoldingBlockSink's cert
      // fold), so an EB fetched only after its announcing RB was adopted is still drained once
      // certified. Inert without the resolver (non-Leios / RB-body-only paths).
      EbFoldingBlockSink.Announced announced =
          parentAnnouncement != null && ebClosure != null
              ? certifiedParentAnnouncement(block)
              : null;
      Optional<List<byte[]>> resolvedClosure =
          announced != null
              ? ebClosure.resolve(announced.announceSlot(), announced.ebHash())
              : Optional.empty();
      addCertifiedEbTxIds(announced, resolvedClosure, collected);
      // H1 (count only): the network's verdicts on what it carried, against the mempool's.
      MempoolParamShadow.observeIncluded(
          point.slot(), body, List.copyOf(collected.subList(bodyTxs, collected.size())));
      // R1: alongside the confirmed ids, the complete set of inputs this block took from the
      // ledger — or null if any part of it could not be enumerated, which forces the full pass.
      List<Transaction.Input> computedSpent = blockSpentInputsOrNull(body);
      if (computedSpent != null
          && !addCertifiedEbSpentInputs(announced, resolvedClosure, computedSpent)) {
        computedSpent = null;
      }
      ids = collected;
      spent = computedSpent;
    } catch (RuntimeException e) {
      if (async) {
        submit(new Fail(point, e));
        return;
      }
      handleDecodeFailure(point, e);
      return;
    }
    if (async) {
      // Decode (above) touched no mempool state; the reconcile below does. Order it through the
      // queue so it runs after every earlier block, in FIFO.
      submit(new Apply(point, ids, spent));
      return;
    }
    reconcile(point, ids, spent);
  }

  /**
   * The post-decode reconcile for one adopted block. Runs on the caller in sync mode and on the
   * single worker in async mode — the two modes share this code exactly, so their batching,
   * readiness and fail-closed behaviour are identical.
   */
  private void reconcile(LedgerPoint point, List<byte[]> ids, List<Transaction.Input> spent) {
    try {
      if (batching) {
        // Fix A: inside a reorg batch, defer the prune to endReorgBatch. Still advance the
        // mempool's
        // validity-interval clock per block so a tx admitted mid-chunk (N2C/N2N ingest interleaves
        // between blocks) sees the same slot it would per-block; accumulate this block's confirmed
        // ids and track the chunk's max slot. The single flush at chunk-end is byte-equivalent — a
        // survivor's drop reason depends only on the final UTxO + slot.
        mempool.setCurrentSlot(point.slot());
        pendingIds.addAll(ids);
        // R1: the chunk's spends are the union over its blocks, and the union is complete only if
        // EVERY block's was. One unaccountable block poisons the whole chunk to the full pass.
        if (spent == null) {
          pendingSpentInputs = null;
        } else if (pendingSpentInputs != null) {
          pendingSpentInputs.addAll(spent);
        }
        pendingMaxSlot = Math.max(pendingMaxSlot, point.slot());
        // The held set now lags every block in this chunk, so it reflects NO block until the flush.
        // Publishing anything here would tell the forge it may build on a tip the mempool has not
        // been reconciled with — the readiness invariant (#204).
        publishReadiness(null);
        pendingTip = point;
      } else {
        // Immediate (per-block) prune — settled replay, single-peer forward apply, or any direct
        // apply outside a batch. Advance the clock, drop the txs this block confirmed, then
        // revalidate the remainder against the now-current live UTxO (dropping any whose inputs
        // this
        // block spent, so we stop re-diffusing — and re-forging — them). Fix B
        // (lode/plan/leios-adopt-throughput-under-load.md): pruneConfirmed does the drain-with-slot
        // (defect B re-admit bookkeeping) AND the revalidate in a SINGLE overlay rebuild, instead
        // of
        // remove()'s rebuild followed by revalidate()'s second rebuild.
        // A revalidate a forward rollback left owed is paid by this full pass: drop the spent
        // set so no no-op detector can short-circuit it (E42 Fix 2).
        reconcileImmediate(point, ids, spent, point.slot());
      }
    } catch (RuntimeException e) {
      handleDecodeFailure(point, e);
    }
  }

  /**
   * The immediate (per-block) prune: drop the txs this block confirmed, then revalidate the
   * remainder against the now-current live UTxO — so we stop re-diffusing (and re-forging) txs
   * whose inputs this block spent. Shared by the per-block path and the worker's coalesced batch.
   */
  private void reconcileImmediate(
      LedgerPoint point, List<byte[]> ids, List<Transaction.Input> spent, long slot) {
    boolean owed = revalidateDeferred;
    revalidateDeferred = false;
    pruneCalls.incrementAndGet();
    mempool.pruneConfirmed(ids, owed ? null : spent, slot);
    // Reconciliation for this block is complete: the held set, its UTxO overlay and its
    // reward-account verdicts all describe the chain as of `point`. Only now may the forge
    // build a body to extend it (#204).
    publishReadiness(point);
  }

  private void handleDecodeFailure(LedgerPoint point, RuntimeException e) {
    LOG.log(
        System.Logger.Level.WARNING,
        "mempool-prune: skipping block whose body failed to decode: " + e);
    if (batching) {
      // M-BATCH2: the same discipline as an unenumerable block above. This block's spends were
      // never seen, so the chunk's union is incomplete: poison it to force the full pass at the
      // flush. Advance the chunk's slot as well, so a chunk whose only block failed still
      // flushes instead of reading as a pure rollback, and clear the pending tip so the flush
      // stays fail-closed on readiness, as the per-block path below does.
      pendingSpentInputs = null;
      pendingMaxSlot = Math.max(pendingMaxSlot, point.slot());
      pendingTip = null;
    }
    // Reconciliation did not complete, so the held set describes no known tip. Fail closed: the
    // forge must not build on a block whose effects never reached the mempool.
    publishReadiness(null);
  }

  /**
   * MW7 — append the certified EB's tx ids to {@code ids} when {@code rawBlock} is a Dijkstra
   * CertRB. The certified Endorser Block is the one ANNOUNCED BY THIS BLOCK'S PARENT, whose closure
   * the {@link EbFoldingBlockSink.ClosureResolver} keys under the parent's (announce slot, EB hash)
   * — not this cert block's own slot. The upstream rule is that an EB's txs are confirmed exactly
   * when its direct-child CertRB is adopted (Dijkstra {@code Leios.hs:129} {@code
   * applyLeiosClosure}); this drains them from the mempool at that same event, so a relaxed
   * (witness-only) leios mempool — which cannot drop inputs-spent txs on {@code revalidate} — no
   * longer keeps (and re-diffuses) already-certified txs. Best-effort and defensive: an unparseable
   * header, a non-cert block, or a missing parent announcement is a no-op.
   *
   * <p>Each entry is named by its <b>transaction id</b> ({@link #closureEntryTxId}), the key the
   * mempool holds it under and records it under for a rollback ({@link Mempool#pruneConfirmed}).
   */
  private void addCertifiedEbTxIds(
      EbFoldingBlockSink.Announced announced,
      Optional<List<byte[]>> resolvedClosure,
      List<byte[]> ids) {
    if (parentAnnouncement == null || ebClosure == null || announced == null) {
      return;
    }
    resolvedClosure.ifPresent(
        entries -> {
          for (byte[] entry : entries) {
            try {
              ids.add(closureEntryTxId(entry));
            } catch (RuntimeException notATransaction) {
              // synthetic / non-Conway EB payload, or an array that is not a transaction
              // record: it names no transaction, so there is nothing to drain.
            }
          }
        });
  }

  /**
   * The transaction id of one EB-closure entry: Blake2b-256 of its transaction <b>body</b>
   * (cardano-ledger {@code a8202cd7f3}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:663-667}, {@code txIdTx tx = txIdTxBody (tx
   * ^. bodyTxL)}).
   *
   * <p>N27. An entry comes in the two shapes {@link #closureEntryTx} reads. A bare {@code
   * transaction_body} map is its own body. A standalone {@code transaction} array — what every
   * peer's closure carries, and this node's own since N27 — is not: the hash of the whole entry is
   * the EB <em>reference</em> hash ({@code hashLeiosTx}), which names no transaction the mempool
   * holds. Hashing the entry therefore drained nothing by id for a standalone closure: a relaxed
   * mempool kept the certified transactions, and a full-validation mempool dropped them through
   * revalidation only, with no re-admit record, so a rollback of the CertRB could not return them.
   *
   * <p>Under W42 the entry is a 4-element {@code block_transaction}. {@link
   * DijkstraTx#decodeClosureEntry} opens it, and the id is the hash of the body. Below W42 the body
   * is taken through {@link StandaloneTxEnvelope}, the seam the pre-W42 folds open. An array that
   * is not a transaction record throws. {@code is_valid} does not change the id: a collateral-only
   * entry is still drained.
   */
  private static byte[] closureEntryTxId(byte[] entry) {
    if (LeiosPrototype.active().atLeast(LeiosPrototype.W42)) {
      return ConwayTx.txId(DijkstraTx.decodeClosureEntry(entry).rawBody());
    }
    return ConwayTx.txId(StandaloneTxEnvelope.open(entry).rawBody());
  }

  /**
   * The announcement (announce slot + EB hash) of the Endorser Block a Dijkstra CertRB certifies
   * (its parent's announcement), or {@code null} when {@code rawBlock} is not a CertRB, carries no
   * parent hash, or cannot be decoded. A cert block sets the 12-field header's {@code certified_eb}
   * bit; the EB it certifies was announced by its parent (resolved via {@link
   * #parentAnnouncement}).
   */
  private EbFoldingBlockSink.Announced certifiedParentAnnouncement(BlockView block) {
    try {
      if (block == null || !block.isDijkstra()) {
        return null; // only Dijkstra headers carry Leios cert/announce fields
      }
      PraosHeader header = PraosHeader.decode(block.headerCbor());
      if (!header.leiosCertified() || header.prevHash().isEmpty()) {
        return null;
      }
      return parentAnnouncement.apply(header.prevHash().get()).orElse(null);
    } catch (RuntimeException undecodable) {
      return null; // never stall the follow on a header we cannot parse
    }
  }

  /**
   * #204 readiness, with the one number the 2026-08-28 flood proved we were missing.
   *
   * <p>While readiness is withdrawn the producer CANNOT forge — correctly, because the held set
   * does not describe the tip a block would extend. But nothing measured how long that lasted, so
   * when the soak lost two won leader slots (slots 1855896 and 1855967, either side of a {@code
   * rollback depth=71}) the only evidence was two skips 71 slots apart and a window of unknown
   * length. A reorg bracket over a deep mempool is exactly when this gets long, and that is exactly
   * when a 1-second-slot network hands out leader slots.
   *
   * <p>So: time every withdrawal, and report the ones long enough to have cost something. This is
   * not debug output — a producer that silently cannot forge for a minute at a time is a production
   * fault, and this is the line that names it.
   */
  private static final long READINESS_WARN_MILLIS =
      Long.getLong("cardano.bean.forge.readiness.warnMillis", 2_000L);

  private long withdrawnAtNanos = -1;

  private void publishReadiness(LedgerPoint point) {
    if (point == null) {
      if (withdrawnAtNanos < 0) {
        withdrawnAtNanos = System.nanoTime();
      }
    } else if (withdrawnAtNanos >= 0) {
      long heldMillis = (System.nanoTime() - withdrawnAtNanos) / 1_000_000L;
      withdrawnAtNanos = -1;
      if (heldMillis >= READINESS_WARN_MILLIS) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚒️  [forge-readiness] the mempool was unreconciled for "
                + heldMillis
                + " ms (now at "
                + point
                + "). The producer could not forge for that whole window; any leader slot inside it"
                + " was lost. A long window here means reorg reconciliation is slow against the"
                + " current mempool depth.");
      }
    }
    mempool.publishRevalidatedAt(point);
  }

  /**
   * E21: publish reorg-in-flight for the WHOLE adoption (before the chain-store switch), so the
   * forge's empty-body escape is closed from the first moment the store tip can lead this sink, and
   * clear it when the scope closes on every exit path.
   */
  @Override
  public AdoptionScope adoptionScope() {
    // Pessimistic until the rollback below proves otherwise: whether this adoption rolls anything
    // back is known only once the store has switched and the coordinator rolls the sinks to the
    // common ancestor.
    final long generation;
    synchronized (adoptionLock) {
      generation = ++adoptionGeneration;
      mempool.publishForwardAdoptionInFlight(false);
      mempool.publishReorgInFlight(true);
      adoptionOpen = true;
    }
    final long openedNanos = System.nanoTime();
    // Per-phase split of the same bracket (AdoptionPhaseTimers); null, and never touched, when off.
    final AdoptionPhaseTimers phases =
        RECONCILE_TIMERS ? AdoptionPhaseTimers.open(openedNanos, mempool.sizeLockFree()) : null;
    return () -> {
      synchronized (adoptionLock) {
        if (generation == adoptionGeneration) {
          adoptionOpen = false;
        }
      }
      if (async) {
        // The owed pass (E42 Fix 2) and the flag clears are worker-owned state: order them after
        // every op the bracket submitted. The bracket timer below still runs now, so the adoption
        // path itself never waits for the drain.
        submit(new ScopeClose(generation));
        closeTimers(openedNanos, phases);
        return;
      }
      // E42 Fix 2: a forward rollback with no batch after it (the coordinator always opens one, so
      // this is a backstop) still owes its revalidate. Pay it before the bracket closes.
      if (revalidateDeferred) {
        revalidateDeferred = false;
        try {
          mempool.revalidate();
        } catch (RuntimeException e) {
          LOG.log(System.Logger.Level.WARNING, "mempool-prune: deferred revalidate failed: " + e);
          publishReadiness(null);
        }
      }
      clearAdoptionFlags(generation);
      closeTimers(openedNanos, phases);
    };
  }

  /**
   * The adoption-scope close on the worker: pay an owed revalidate (E42 Fix 2 backstop), then
   * clear the in-flight flags — in FIFO order, after every op the bracket submitted, so the flags
   * still cover the whole drain exactly as the sync close covers the flush.
   */
  private void scopeCloseOnWorker(long generation) {
    if (revalidateDeferred) {
      revalidateDeferred = false;
      try {
        mempool.revalidate();
      } catch (RuntimeException e) {
        LOG.log(System.Logger.Level.WARNING, "mempool-prune: deferred revalidate failed: " + e);
        publishReadiness(null);
      }
    }
    clearAdoptionFlags(generation);
  }

  private void clearAdoptionFlags(long generation) {
    synchronized (adoptionLock) {
      // A newer scope may have opened while this close was queued or reconciling. The check and
      // both publications must be atomic with respect to that open, or its exclusion can be lost.
      if (generation == adoptionGeneration) {
        mempool.publishForwardAdoptionInFlight(false);
        mempool.publishReorgInFlight(false);
      }
    }
  }

  /** The E27 bracket timer tail of the scope close; runs on the caller in both modes. */
  private void closeTimers(long openedNanos, AdoptionPhaseTimers phases) {
      if (RECONCILE_TIMERS) {
        // E27 measurement: how long the adoption bracket (the window in which the #204 gate cannot
        // take the empty-body escape unless the adoption is forward-only) stayed open, and whether
        // readiness was back at close.
        long closedNanos = System.nanoTime();
        String bracket =
            String.format(
                "[reconcile-timer] adoption bracket open %.1f ms, reconciledAt=%s",
                (closedNanos - openedNanos) / 1e6, mempool.revalidatedAt());
        System.Logger log = System.getLogger(MempoolPruneBlockSink.class.getName());
        log.log(System.Logger.Level.INFO, bracket);
        AdoptionPhaseTimers.tap(bracket);
        // Measurement must never fail an adoption that already succeeded: the scope's close would
        // rethrow into ReorgCoordinator after the store and sinks are on the new branch.
        try {
          String split = phases.close(closedNanos, mempool.sizeLockFree());
          log.log(System.Logger.Level.INFO, split);
          AdoptionPhaseTimers.tap(split);
        } catch (RuntimeException timerFailed) {
          log.log(System.Logger.Level.WARNING, "[reconcile-timer] phase split failed", timerFailed);
        }
      }
  }

  /**
   * {@code -Dcardano.bean.mempool.reconcileTimers=true} (default off): log the length of every
   * adoption bracket, and its per-phase split ({@link AdoptionPhaseTimers}). Measurement aid for
   * E27; no behaviour change.
   */
  private static final boolean RECONCILE_TIMERS = AdoptionPhaseTimers.ENABLED;

  /**
   * Fix A: open a reorg-apply batch — subsequent {@link #applyBlock} calls accumulate confirmed ids
   * instead of pruning per block, until {@link #endReorgBatch()}. Clears any prior accumulation so
   * a batch always starts clean (a preceding batch that failed and was rolled back leaves nothing
   * to leak). {@link ReorgCoordinator#reorg} brackets its per-block loop with this + endReorgBatch.
   */
  @Override
  public void beginReorgBatch() {
    if (async) {
      // Everything below is worker-owned state: order it after every earlier block. The in-flight
      // flag is also published now, so the forge escape closes from the first moment the batch is
      // open rather than once the worker drains to it (re-published by the worker, idempotently).
      mempool.publishReorgInFlight(true);
      submit(new Begin());
      return;
    }
    beginCore();
  }

  /**
   * Opens a reorg-apply batch. Runs on the caller in sync mode and on the single worker in async
   * mode.
   */
  private void beginCore() {
    batching = true;
    // The chain is mid-change from here until the flush: the readiness gate must not take the
    // empty-body escape while it is, because the branch a block would extend may lose.
    mempool.publishReorgInFlight(true);
    pendingIds.clear();
    pendingSpentInputs = new ArrayList<>();
    pendingMaxSlot = Long.MIN_VALUE;
    // Carry the currently-reconciled point INTO the bracket before withdrawing it publicly. A
    // reorg's heal rollback runs outside the bracket and reconciles the held set at the common
    // ancestor; the bracket then opens and, on a pure-rollback reorg, closes with no block applied.
    // Clearing this to null instead would republish "unknown" at close and leave the producer
    // permanently unable to forge. An in-batch rollback or an applied block overwrites it with the
    // fresher point (#204).
    pendingTip = mempool.revalidatedAt();
    // From here until the flush the held set may trail the chain. Withdraw the forge's readiness
    // signal for the whole bracket rather than letting it name a tip the batch is moving off.
    publishReadiness(null);
  }

  /**
   * Fix A: close the batch and flush the deferred prune in a single {@link Mempool#pruneConfirmed}
   * against the fully-folded live UTxO — the union of the chunk's confirmed ids, at the chunk's
   * last slot. Idempotent: a no-op when no batch is open. On the reorg failure path the sink was
   * already rolled back (which cleared the accumulation via {@link #rollbackTo}), so this flushes
   * nothing — a partially-applied chunk never drains. A batch with no applied block (a
   * pure-rollback reorg) flushes nothing (the rollback's revalidate already ran, or, when a forward
   * rollback deferred it (E42 Fix 2), runs here before readiness is republished).
   */
  @Override
  public void endReorgBatch() {
    if (async) {
      // The flush and the flag clears run on the worker, after every block the batch submitted —
      // so the flags keep covering the whole O(mempool) drain exactly as the sync close does.
      submit(new End(adoptionGeneration));
      return;
    }
    endCore(adoptionGeneration);
  }

  /**
   * Closes the batch and flushes. Runs on the caller in sync mode and on the single worker in
   * async mode.
   */
  private void endCore(long generation) {
    if (!batching) {
      return;
    }
    batching = false;
    AdoptionPhaseTimers t = RECONCILE_TIMERS ? AdoptionPhaseTimers.current() : null;
    if (t != null) {
      t.sinkEnter();
    }
    // Reorg-in-flight stays published through the whole O(mempool) flush and the readiness
    // publish: until readiness is back the forge gate must not take the empty-body escape (E21).
    // Cleared last, on every exit path.
    try {
      flushBatch();
    } finally {
      clearAdoptionFlags(generation);
      if (t != null) {
        t.sinkExit();
      }
    }
  }

  /** The chunk-end flush of {@link #endReorgBatch()}; the batch flag is already down. */
  private void flushBatch() {
    List<byte[]> ids = List.copyOf(pendingIds);
    // R1 / M-BATCH: capture the accumulated spent-input union BEFORE the buffer is reset, exactly
    // as the confirmed ids are captured above. This used to pass the field itself after
    // reassigning it to a fresh empty list, which discarded every spend the chunk had
    // accumulated — and, worse, turned the `null` poison into a TRUSTED empty set. An empty set
    // tells the no-op detector the chunk touched nothing, licensing it to skip the very
    // revalidation pass that drops a held transaction whose input the chunk spent; `null` is the
    // fail-closed signal that makes it take the full pass instead. The null is therefore preserved
    // here, not normalised away.
    List<Transaction.Input> spentInputs =
        pendingSpentInputs == null ? null : List.copyOf(pendingSpentInputs);
    long slot = pendingMaxSlot;
    LedgerPoint tip = pendingTip;
    boolean owed = revalidateDeferred; // E42 Fix 2: a forward rollback left its revalidate to us
    revalidateDeferred = false;
    pendingIds.clear();
    pendingSpentInputs = new ArrayList<>();
    pendingMaxSlot = Long.MIN_VALUE;
    pendingTip = null;
    if (slot == Long.MIN_VALUE) {
      // No block applied — a pure-rollback reorg. The rollback inside the bracket DID reconcile the
      // held set, with the common ancestor; publishing it now re-arms the forge. Returning without
      // publishing would leave readiness withdrawn forever (beginReorgBatch cleared it, and only an
      // applied block would ever restore it), silently stopping the producer from forging at all.
      if (owed && tip != null) {
        // E42 Fix 2: no block was applied, so no pruneConfirmed will run the pass the forward
        // rollback skipped. Run it here, so a TTL that tripped meanwhile drops now and not at the
        // next block. The held set stays reconciled at the same point either way.
        try {
          mempool.revalidate();
        } catch (RuntimeException e) {
          LOG.log(System.Logger.Level.WARNING, "mempool-prune: deferred revalidate failed: " + e);
          publishReadiness(null); // reconciliation failed — stay fail-closed
          return;
        }
      }
      publishReadiness(tip); // null when the rollback did not complete: still fail-closed
      return;
    }
    try {
      // With a pass owed (E42 Fix 2) the spent set is dropped, so the R1/R7 short-circuits cannot
      // take it even if one was armed after the rollback: this flush is then always the full pass.
      pruneCalls.incrementAndGet();
      mempool.pruneConfirmed(ids, owed ? null : spentInputs, slot);
      // The chunk is now fully folded into the held set: re-arm the forge against its last block.
      publishReadiness(tip);
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "mempool-prune: batched flush skipped: " + e);
      publishReadiness(null); // reconciliation failed — stay fail-closed
    }
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    AdoptionPhaseTimers t = RECONCILE_TIMERS ? AdoptionPhaseTimers.current() : null;
    if (t == null) {
      rollbackToUntimed(point, null);
      return;
    }
    t.sinkEnter();
    try {
      rollbackToUntimed(point, t);
    } finally {
      t.sinkExit();
    }
  }

  /** {@link #rollbackTo}; {@code t} is the bracket's phase timer, {@code null} when off. */
  private void rollbackToUntimed(LedgerPoint point, AdoptionPhaseTimers t) {
    boolean forward = computeForward(point, t);
    if (async) {
      // The verdict above is the only part that must be decided now (it reads the pre-rollback
      // readiness); the rewind itself is ordered through the queue.
      submit(new Rollback(point, forward));
      return;
    }
    rollbackCore(point, t, forward);
  }

  /**
   * The forward-only verdict for {@link #rollbackTo}: whether this rollback is a no-op at the
   * already-reconciled point (a pure forward extension). Cheap volatile reads, so it runs on the
   * caller in both modes — before readiness is withdrawn below.
   */
  private boolean computeForward(LedgerPoint point, AdoptionPhaseTimers t) {
    boolean forward = false;
    if (adoptionOpen) {
      // The coordinator rolls the sinks to the common ancestor after the store switch, even for a
      // forward extension. A rollback to exactly the point the held set is reconciled with, before
      // the batch opens, rolls nothing back: the adoption only extends the chain, and the forge may
      // take a led slot with an empty body while the mempool catches up. Anything else (a real
      // rollback, an unreconciled mempool, the per-block failure rollback inside the batch) closes
      // that escape for the rest of the adoption. Read before readiness is withdrawn below.
      LedgerPoint reconciled = mempool.revalidatedAt();
      forward = !batching && point != null && reconciled != null && reconciled.equals(point);
      mempool.publishForwardAdoptionInFlight(forward);
      if (t != null) {
        t.forward(forward);
      }
    }
    return forward;
  }

  /**
   * {@link #rollbackTo}'s rewind: clear any abandoned accumulation, withdraw readiness, re-admit
   * drained txs above the rollback point and re-check the held set. Runs on the caller in sync
   * mode and on the single worker in async mode.
   */
  private void rollbackCore(LedgerPoint point, AdoptionPhaseTimers t, boolean forward) {
    // Each rollback re-decides: a pass it runs itself supersedes one an earlier rollback skipped.
    revalidateDeferred = false;
    // Fix A guard #1: discard any accumulation from a mid-batch chunk that a rollback abandons, so
    // a
    // stale confirmed id can never leak into a later endReorgBatch flush. Does NOT close the batch
    // —
    // ReorgCoordinator's pre-loop rollbackTo(commonAncestor) runs inside the open bracket, and the
    // per-block failure path's rollbackTo must leave the finally's endReorgBatch to reset the flag.
    pendingIds.clear();
    pendingSpentInputs = new ArrayList<>();
    pendingMaxSlot = Long.MIN_VALUE;
    pendingTip = null;
    // The held set is mid-rewind and describes neither the old tip nor the new one until the
    // re-admit + revalidate below complete; withhold the forge's readiness signal meanwhile (#204).
    publishReadiness(null);
    // Inputs the rolled-back blocks spent are live again; re-check the mempool against the restored
    // UTxO so now-valid transactions are kept. The UTxO sink rolls back first (it precedes this
    // sink in the composite), so revalidate sees the restored state.
    try {
      // Defect B: a tx drained as "landed" by a block this rollback abandons must return to the
      // mempool — otherwise a self-forged block that loses an equal-height fork (or any orphaned
      // block) permanently strands its txs (the cycling local pool txs). Restore every drained tx
      // whose confirming block sat above the rolled-back-to point, BEFORE revalidate re-checks the
      // held set against the (already restored by the UTxO sink) live base.
      long t0 = t == null ? 0L : System.nanoTime();
      int readmitted = mempool.reAdmitDrainedAbove(point.slot());
      long t1 = t == null ? 0L : System.nanoTime();
      // E42 Fix 2: a forward adoption's rollback names the point the held set is already reconciled
      // with, and the UTxO sink's rollback to it changed nothing. When it also re-admitted nothing,
      // this revalidate re-checks an unchanged set against an unchanged base: the batch flush's
      // full pruneConfirmed re-checks it again against the new tip before readiness is published.
      // So leave the pass to the flush (measured p50 291 ms of a 600 ms budget). Kept whenever
      // anything moved: a real rollback, a re-admit, an open batch (the failure rollback), the
      // R1/R7 flush short-circuits, a non-incremental pass, or the kill switch.
      boolean skip =
          forward
              && readmitted == 0
              && forwardRollbackSkipRevalidate
              && mempool.rollbackRevalidateDeferrable();
      if (skip) {
        revalidateDeferred = true;
        if (t != null) {
          t.rollbackSkippedRevalidate(t1 - t0, readmitted);
        }
      } else if (t == null) {
        mempool.revalidate();
      } else {
        int before = mempool.sizeLockFree();
        mempool.revalidate();
        long t2 = System.nanoTime();
        t.rollback(t1 - t0, readmitted, t2 - t1, before, mempool.sizeLockFree());
      }
      // Rewound and re-checked: the held set now describes the chain as of the rollback point. On
      // the skip it already did, so publishing (or recording) the same point is still exact.
      // Outside a batch, publish immediately. Inside one, only RECORD it — readiness must stay
      // withdrawn for the whole bracket, but endReorgBatch needs the point so a bracket that
      // applies no block (a pure-rollback reorg) still re-arms the forge at the ancestor.
      if (batching) {
        pendingTip = point;
      } else {
        publishReadiness(point);
      }
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "mempool-prune: rollback revalidate skipped: " + e);
    }
  }
}
