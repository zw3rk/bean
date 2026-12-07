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

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.era.GenTxWire;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;

/**
 * The TxSubmission2 consumer (responder) sink backed by the node's {@link Mempool}: peers' pulled
 * transactions are admitted to the same mempool that N2C submissions feed and the forge draws from,
 * so a transaction reaching the node by any route is validated once and then forged/diffused.
 * {@link #hasTx} lets the consumer skip requesting transactions already held (the protocol's
 * dedup).
 *
 * <p><b>#23 ingest cap (a max the ingest path enforces).</b> A relayed-tx flood is the load that
 * starves consensus (a ~50 tx/s flood wedged a live producer), so this INBOUND ingest path enforces
 * a conservative cap on the mempool's <em>tx count</em>: once the mempool already holds {@link
 * #cap} transactions, a further peer-relayed tx is dropped <em>before</em> any decode/validate work
 * — a full mempool can never generate unbounded diffusion (announce) load. The mempool's own byte
 * budget still bounds total bytes; this count cap complements it against a flood of tiny txs. The
 * cap is read via the mempool's existing {@link Mempool#size()} getter (no mempool internals are
 * touched) and applies ONLY to N2N-relayed ingest here — the operator's own N2C local submissions
 * (pool regs etc.) go through a separate path and are never dropped by it. Default {@link
 * #DEFAULT_INGEST_CAP} (generous — normal operation never hits it), overridable with {@code
 * -Dcardano.bean.mempool.ingest.cap}; {@code 0} or negative disables the cap (byte-budget only).
 */
public final class MempoolTxConsumer implements TxConsumer {

  /**
   * Conservative default tx-count cap for N2N-relayed ingest. Far above a healthy mempool's depth
   * (a couple of blocks' worth of txs), so it never throttles honest operation, yet it bounds the
   * announce/serve load a tiny-tx flood can pin. Overridable with {@code
   * -Dcardano.bean.mempool.ingest.cap}.
   */
  public static final int DEFAULT_INGEST_CAP = 4_096;

  private static int defaultCap() {
    return Integer.getInteger("cardano.bean.mempool.ingest.cap", DEFAULT_INGEST_CAP);
  }

  /**
   * The ingest cap this process will apply, for callers that need to reason about it alongside the
   * mempool's own tx-count cap — see the startup coherence check in {@code FullNodeMain}. Reads the
   * same property and default {@link #defaultCap()} uses.
   */
  public static int configuredCap() {
    return defaultCap();
  }

  private static final System.Logger LOG = System.getLogger(MempoolTxConsumer.class.getName());

  /**
   * I7 ({@code -Dcardano.bean.mempool.ingest.shedThrough}, default off): whether the gate stands
   * down at the cap when the mempool's own I6 at-cap shed ({@link Mempool#atCapShedOldestArmed()})
   * is armed, so a fresh relayed tx reaches {@link Mempool#admit} and displaces the oldest instead
   * of being binned pre-decode. See {@link #receive}. Off is today's behaviour byte for byte, so a
   * live producer rolls back without a rebuild.
   */
  public static boolean configuredShedThrough() {
    return Boolean.getBoolean("cardano.bean.mempool.ingest.shedThrough");
  }

  /**
   * F4 ({@code -Dcardano.bean.mempool.capacityBackpressure}, default off): when armed the mempool
   * itself waits for space instead of evicting or refusing, so this pre-decode ingest gate must
   * stand down too — binning a relayed tx here would shed load the mempool was asked to absorb
   * by waiting. The admission then blocks inside {@link Mempool#admit} until space frees (or the
   * wait ends by ledger reject, timeout or shutdown), which stalls this peer's TxSubmission2
   * inbound loop at {@code submitReady}: unacked txids stop advancing, so the loop stops
   * acknowledging and requesting more txids while the mempool is full — N2N back-pressure with
   * the V2 scoring/dedupe semantics ({@code hasTx}, the accept/reject verdict) unchanged. Off
   * is today's behaviour byte for byte.
   *
   * <p>L2: the single resolver both this gate and the boot path call ({@link
   * com.zw3rk.bean.node.FullNodeMain#overriddenMempoolCapacityBackpressure}), so the gate and
   * the mempool agree on every spelling — including surrounding whitespace, which {@code
   * Boolean.getBoolean} would silently read as false.
   */
  public static boolean configuredCapacityBackpressure() {
    return com.zw3rk.bean.node.FullNodeMain.overriddenMempoolCapacityBackpressure();
  }

  private final Mempool mempool;

  /** Max mempool tx count above which inbound relayed txs are dropped; {@code ≤ 0} disables it. */
  private final int cap;

  /** I7: at the cap, defer to the mempool's armed at-cap shed instead of binning pre-decode. */
  private final boolean shedThrough;

  /** D2: relayed transactions shed at {@link #cap}, so the gate is never silent. */
  private final java.util.concurrent.atomic.AtomicLong droppedAtCap =
      new java.util.concurrent.atomic.AtomicLong();

  /** I7 visibility: relayed transactions the mempool REFUSED (see {@link #rejectedByMempool()}). */
  private final java.util.concurrent.atomic.AtomicLong rejectedByMempool =
      new java.util.concurrent.atomic.AtomicLong();

  public MempoolTxConsumer(Mempool mempool) {
    this(mempool, defaultCap());
  }

  /**
   * @param cap the mempool tx-count ceiling for inbound relayed ingest; {@code ≤ 0} disables the
   *     cap (the mempool's byte budget still applies).
   */
  public MempoolTxConsumer(Mempool mempool, int cap) {
    this(mempool, cap, configuredShedThrough());
  }

  /**
   * As above with an explicit shed-through choice — the test seam. Production resolves it from
   * {@code -Dcardano.bean.mempool.ingest.shedThrough} (default off) through the chained
   * constructors; see {@link #configuredShedThrough()}.
   */
  public MempoolTxConsumer(Mempool mempool, int cap, boolean shedThrough) {
    this.mempool = mempool;
    this.cap = cap;
    this.shedThrough = shedThrough;
  }

  @Override
  public boolean hasTx(byte[] txId) {
    // M-HASTX (2026-09-21): read the published id set, not the monitor. TxSubmission2Server
    // .unknownIds calls this once per ANNOUNCED txid, from every inbound peer's loop, and
    // Mempool.hasTx is synchronized — so the announce loops queued behind the same O(mempool)
    // revalidate the depth gate below was already moved off (D2/PERF-11). The answer is a
    // fetch/skip hint, not a verdict: at worst it is one committed mutation stale in the safe
    // direction (a redundant fetch the mempool dedupes on arrival).
    return mempool.hasTxLockFree(txId);
  }

  @Override
  public void receive(byte[] tx) {
    admit(tx);
  }

  /** issue#1: {@link #receive(byte[])} under the HardFork arm the tx came with. */
  @Override
  public void receive(byte[] tx, int arm) {
    admit(tx, arm);
  }

  /**
   * {@link #receive} with the mempool's verdict: {@code ACCEPTED} when admitted, {@code REJECTED}
   * when the mempool refused it, {@code UNKNOWN} when the ingest cap shed it before decode (our own
   * load shedding, not the peer's fault).
   */
  @Override
  public Verdict admit(byte[] tx) {
    return admit(tx, -1);
  }

  /**
   * issue#1: {@link #admit(byte[])} for a tx that came under the HardFork arm {@code arm} (a {@code
   * GenTxWire} arm code). A historical-era tx is matched to the tip era first ({@link
   * Mempool#admitFromEra}); one that does not match is a mempool rejection, as upstream's {@code
   * HardForkApplyTxErrWrongEra} is, never a protocol error.
   */
  @Override
  public Verdict admit(byte[] tx, int arm) {
    // Locli trace seam (tx inbound): Collected at entry (count 1, empty peer — the N2N layer
    // hands this consumer bare bytes, so there is no peer id to report), then exactly one
    // Processed on this same thread after the admit verdict or the cap decision, with
    // accepted+rejected = 1. A throw before a verdict emits no Processed. Supplier form so the
    // empty map allocates only when the trace is installed. No executor hop: consecutive calls
    // on one thread cannot nest, and two threads do not share a pair.
    com.zw3rk.bean.node.LocliTraceHookup.emit(
        () ->
            com.zw3rk.bean.observability.trace.TraceEvents.txInboundCollected(
                java.util.Map.of(), 1));
    // #23 ingest cap: shed a relayed tx before any decode/validate work once the mempool is already
    // at the cap, so a flood cannot grow the mempool (and thus the diffusion load) without bound.
    // A dropped forward is at worst a re-submit (bean is not the authority for a relayed tx).
    // size() == cap already means "full", so drop at >= cap.
    //
    // D2 (2026-08-29): the depth is read LOCK-FREE. size() is synchronized on the mempool monitor,
    // which under load is held for seconds at a time by the O(mempool) revalidate — so the gate
    // that is meant to be the cheap pre-decode check queued behind exactly the work it exists to
    // avoid. sizeLockFree() reads the published snapshot instead; it can be one committed mutation
    // stale, which for a shed threshold is immaterial.
    if (cap > 0 && !configuredCapacityBackpressure() && mempool.sizeLockFree() >= cap) {
      // I7 (2026-08-29 live finding): when the mempool's OWN at-cap policy is armed — I6
      // shed-oldest, built precisely so a full pool keeps churning — this gate used to starve it:
      // it binned every fresh relayed tx BEFORE decode, so the policy never saw one (65,536+
      // pre-decode drops counted while INSERT-relayed ran at ~30/s against ~300/s offered, and the
      // discard was invisible: not a REJECT, barely a log). With
      // -Dcardano.bean.mempool.ingest.shedThrough armed AND the policy armed, the gate stands down
      // and admit() governs the cap: the I6 shed evicts the oldest shed-eligible closure in
      // O(closure) and admits the fresh tx, so at-cap ingest tracks the pull rate instead of the
      // pool's drain rate. Both conditions are required (fail-safe): without the mempool policy an
      // at-cap admit is a guaranteed reject that still costs decode+validation — the exact work
      // this gate exists to shed under a flood.
      if (!(shedThrough && mempool.atCapShedOldestArmed())) {
        // D2: and the drop is COUNTED and reported. It used to be a bare `return` — no log, no
        // counter — so a node dropping every inbound tx looked exactly like a node whose peers had
        // gone quiet. During the 2026-08-29 flood that ambiguity cost real diagnosis time: the log
        // showed no relayed inserts and nothing said why. Logged on the first drop and then once
        // per power of two, so a sustained shed is visible without becoming the flood itself.
        long n = droppedAtCap.incrementAndGet();
        // Cap shed is a decision on this thread: rejected 1. Emit before the log so a log
        // failure cannot skip the line.
        emitProcessed(0, 1);
        if ((n & (n - 1)) == 0) {
          LOG.log(
              System.Logger.Level.WARNING,
              "🚱 [tx-ingest] mempool at the ingest cap ("
                  + cap
                  + "): dropped "
                  + n
                  + " relayed tx(s) before decode. Inbound diffusion is throttled while this holds;"
                  + " raise -Dcardano.bean.mempool.ingest.cap (or 0 to disable), or arm"
                  + " -Dcardano.bean.mempool.ingest.shedThrough with"
                  + " -Dcardano.bean.mempool.atCapShedOldest so fresh relayed txs displace the"
                  + " oldest, if this is not intended.");
        }
        return Verdict.UNKNOWN;
      }
    }
    // Validated + de-duplicated by the mempool. A refusal is dropped (bean is not the authority
    // for a relayed tx) but COUNTED and reported, throttled — I7 visibility: STRICT admission logs
    // nothing on a reject and this consumer used to discard the result, so a node refusing
    // hundreds of relayed txs/s (at-cap count rejects, inputs already spent on-chain) was
    // indistinguishable in the log from a node whose peers offered nothing.
    // A throw here is not a verdict: do not emit Processed and do not invent a rejection.
    if (admitNodeWide(mempool, arm, tx, false) instanceof Mempool.Rejected rejected) {
      if (Mempool.isHeldDuplicate(rejected)) {
        // CN78: a body for a txid we already hold. Upstream drops it as late (State.hs
        // handleReceivedTxs, mempoolHasTx) without offering it to the mempool; it is resolved, not
        // a refusal, so no REJECTED penalty is invented for the peer.
        emitProcessed(0, 1);
        return Verdict.UNKNOWN;
      }
      long n = rejectedByMempool.incrementAndGet();
      emitProcessed(0, 1);
      if ((n & (n - 1)) == 0) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🛑 [tx-ingest] mempool refused " + n + " relayed tx(s); latest: " + rejected.reason());
      }
      return Verdict.REJECTED;
    }
    emitProcessed(1, 0);
    return Verdict.ACCEPTED;
  }

  /**
   * One {@code TxSubmission.TxInbound.Processed} on the calling thread. Empty peer, matching
   * {@code txInboundCollected}. The supplier runs only when the trace is installed.
   */
  private static void emitProcessed(long accepted, long rejected) {
    com.zw3rk.bean.node.LocliTraceHookup.emit(
        () ->
            com.zw3rk.bean.observability.trace.TraceEvents.txInboundProcessed(
                java.util.Map.of(), accepted, rejected));
  }

  /**
   * WS81 item 4 (owner decision 2026-10-01): admit a transaction that arrived on a per-connection
   * thread (TxSubmission2 ingest here, N2C LocalTxSubmission in {@code NodeToClientServer}), with
   * an {@link Error} inside the admission treated as NODE-WIDE.
   *
   * <p>Why. Admission mutates the node's mempool in steps — the working UTxO view, the held set and
   * its indices, the TTL stamps, the local-origin set, the byte count — under the mempool monitor,
   * with an undo for an exception but none for an {@link Error}; the monitor is released as the
   * Error unwinds, and the forge snapshot is republished. Proven half-changed: an Error in {@code
   * Mempool.store} leaves a held transaction whose bytes are not counted ({@code
   * Regression_ws81_shared_state_on_peer_threads}). Under WS78 that Error ended only the peer's
   * connection and the node forged and diffused from the broken mempool. Making admission atomic
   * would need an undo for every structure it touches; upstream's mempool is a value that {@code
   * withTMVarAnd} restores as a whole on any exception (ouroboros-consensus {@code
   * release-ouroboros-consensus-4.2.0.0} {@code Util/STM.hs:236-262}, used by {@code
   * Mempool/Update.hs:205}). So the node halts (NodeFatal) and the restart rebuilds the mempool, as
   * upstream's is not persisted either. An exception keeps its handling (a rejected transaction).
   *
   * <p>DEEP-STACK: a {@link StackOverflowError} while the candidate is DECODED never reaches this
   * catch. The decode is pure and runs before admission writes anything, so {@code Mempool.admit}
   * refuses that one transaction as malformed (a peer takes the TxSubmission2 reject penalty)
   * instead of the node halting for a peer's bytes.
   */
  public static Mempool.Result admitNodeWide(Mempool mempool, byte[] tx, boolean localOrigin) {
    return admitNodeWide(mempool, -1, tx, localOrigin);
  }

  /**
   * issue#1: {@link #admitNodeWide(Mempool, byte[], boolean)} for a tx that came under the HardFork
   * arm {@code arm} (a {@code GenTxWire} arm code; {@code -1} for the tip era): {@link
   * Mempool#admitFromEra}, which matches a historical-era tx to the tip era.
   */
  public static Mempool.Result admitNodeWide(
      Mempool mempool, int arm, byte[] tx, boolean localOrigin) {
    try {
      return mempool.admitFromEra(GenTxWire.eraOf(arm), tx, localOrigin);
    } catch (Error halfApplied) {
      NodeFatal.fail(Thread.currentThread().getName() + " (mempool admission)", halfApplied);
      throw halfApplied;
    }
  }

  /**
   * How many peer-relayed transactions this consumer has shed at the ingest cap. Exposed so the
   * gate is observable rather than silent — see {@link #receive}.
   */
  public long droppedAtCap() {
    return droppedAtCap.get();
  }

  /**
   * How many peer-relayed transactions the mempool itself REFUSED ({@link Mempool#admit} returned
   * {@link Mempool.Rejected}). Exposed — and logged, throttled, in {@link #receive} — because the
   * relayed path used to discard the admit result entirely while STRICT admission logs nothing on a
   * reject: on the 2026-08-29 live flood, "REJECTED=0 in the log" coexisted with hundreds of
   * relayed txs per second silently refused (at-cap count rejects, inputs already spent on-chain),
   * which mis-read as "bean is not pulling". Duplicates are NOT counted (a re-offered held tx is
   * accepted idempotently).
   */
  public long rejectedByMempool() {
    return rejectedByMempool.get();
  }
}
