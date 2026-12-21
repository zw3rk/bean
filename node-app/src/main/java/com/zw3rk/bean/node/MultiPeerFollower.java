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

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.consensus.peras.AnchoredFragmentView;
import com.zw3rk.bean.consensus.peras.FragmentPoint;
import com.zw3rk.bean.consensus.peras.PerasChainOrder;
import com.zw3rk.bean.consensus.peras.PerasWeightSnapshot;
import com.zw3rk.bean.consensus.peras.WeightedSelectView;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.StrictWireValidation;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlock;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.network.protocols.keepalive.RttTracker;
import com.zw3rk.bean.network.protocols.peerselection.MutablePeerMetrics;
import com.zw3rk.bean.network.protocols.peerselection.PeerMetrics;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionAction;
import com.zw3rk.bean.network.protocols.peerselection.PeerSelectionTargets;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.NodeConfig.PeerGovernorMode;
import com.zw3rk.bean.node.n2n.ChainSyncPipeline;
import com.zw3rk.bean.node.n2n.N2nFollowSession;
import com.zw3rk.bean.node.n2n.PipelinedFollow;
import com.zw3rk.bean.node.p2p.PeerHealth;
import com.zw3rk.bean.node.p2p.PeerHealthMonitor;
import com.zw3rk.bean.node.p2p.ShadowGovernor;
import com.zw3rk.bean.node.p2p.TipDeliveryTracker;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Stage E: follow several peers at once, run bean's own Praos fork choice across all their
 * candidate chains, and adopt the best — never trusting any single peer (the multi-peer realisation
 * of D1). Each peer runs its own ChainSync on a virtual thread, maintaining a {@link
 * CandidateFragment} in a shared {@link CandidateRegistry}; after any candidate change a single
 * <em>synchronized</em> selection pass folds the {@link MultiPeerSelection} over every peer's tip
 * and, if a candidate beats our chain, fetches that branch's bodies from the peer that has them and
 * reorgs (B2).
 *
 * <p>Peer lifecycle (E4): a peer that serves an invalid/non-linking header or a fork deeper than
 * {@code k} is banned (its candidate dropped, no reconnect); a clean disconnect reconnects with
 * backoff; the registry bounds the concurrent peer count. Confining the decision to one monitor
 * (the selection pass) avoids races between peers racing to switch the shared chain.
 *
 * <p>The socket details sit behind {@link PeerSession} / {@link PeerSessionFactory} so the
 * orchestration (fragment maintenance, selection, ban/reconnect) is testable with a scripted peer;
 * {@link #tcpFactory} is the live mux-backed factory. The single-peer {@link NodeFollower} stays
 * the default follow path until this is proven on a live multi-peer soak (Stage F3, owner-gated).
 */
public final class MultiPeerFollower implements ForgeSyncGate.DeliveryDroughtView {

  private static final System.Logger LOG = System.getLogger(MultiPeerFollower.class.getName());

  /** M3: fragments refused because their anchor had no authoritative block number and slot. */
  private static final AtomicLong HASH_ONLY_ANCHORS = new AtomicLong();

  /**
   * M3: peers whose fragment was refused because the anchor was only a hash (cumulative; the peer
   * is not blamed). Upstream has no such anchor: every header is checked against an annotated tip,
   * {@code actualBlockNo == expectedBlockNo} (ouroboros-consensus {@code
   * Ouroboros/Consensus/HeaderValidation.hs:365-426, :309-321}).
   */
  public static long hashOnlyAnchorRefusals() {
    return HASH_ONLY_ANCHORS.get();
  }

  /**
   * A1: the ledger gate installed on EVERY reorg executor this follower builds — the legacy
   * select-and-switch path, the eager stale-fork re-anchor, and the trusted deep re-anchor all
   * commit through {@link ChainDbReorgExecutor#executeReport}, so all three carry the same gate and
   * there is no alternate unchecked adoption route. Null leaves the historical behaviour exactly.
   */
  private volatile ChainDbReorgExecutor.BranchLedgerValidator branchLedgerValidator;

  /** Install the A1 branch ledger gate (see {@link #branchLedgerValidator}). */
  public void setBranchLedgerValidator(ChainDbReorgExecutor.BranchLedgerValidator gate) {
    this.branchLedgerValidator = gate;
  }

  /**
   * Fast-sync plan W0: the per-phase timers of the catch-up path ({@code
   * -Dcardano.bean.sync.timers}). {@link SyncTimers#OFF} unless the boot installs live ones; every
   * call site then pays one boolean test.
   */
  private volatile SyncTimers syncTimers = SyncTimers.OFF;

  /** Install the per-phase timers (see {@link #syncTimers}); null means off. */
  public void setSyncTimers(SyncTimers timers) {
    this.syncTimers = timers == null ? SyncTimers.OFF : timers;
  }

  /** Build a reorg executor with the A1 gate and the timers already installed. */
  private ChainDbReorgExecutor gated(ChainDbReorgExecutor executor) {
    executor.setBranchLedgerValidator(branchLedgerValidator);
    executor.setSyncTimers(syncTimers);
    // Round 8 item 1 (owner-approved genesis-fork fix): while the immutable tip is still genesis
    // (nothing settled) and the validator seed is genesis-compatible — the same window and guard
    // as F10 — the executor may resolve an empty-anchor miss to Origin instead of refusing it
    // as too deep, so two 1-block forks from genesis converge as an ordinary sub-k switch.
    executor.setAllowOriginAncestor(
        chainDb.settledTip().isEmpty() && (fallbackStart == null || fallbackStart.isOrigin()));
    return executor;
  }

  /** One peer's ChainSync + BlockFetch, abstracted from the mux for testability. */
  public interface PeerSession extends N2nFollowSession {
    /**
     * Arm the locli fetch translator for the next {@link #fetchRangeDetailed}. A scripted session
     * leaves this as a no-op, so an unarmed fetch emits no request line.
     */
    default void armLocliFetch(
        List<BlockHeader> headers, boolean headAlreadyStored, String connectionId) {}

    /** Drop the arm after the detailed fetch returns. */
    default void disarmLocliFetch() {}

    /**
     * Bodies plus each block's arrival instant. The default wraps {@link #fetchRange} and stamps
     * {@link Instant#now()} so a scripted peer still adopts. Production overrides this and calls
     * {@link BlockFetchClient#fetchRangeDetailed}.
     */
    default List<FetchedBlock> fetchRangeDetailed(Point from, Point to) {
      List<byte[]> bodies = fetchRange(from, to);
      if (bodies == null) {
        return null;
      }
      Instant arrived = Instant.now();
      List<FetchedBlock> out = new ArrayList<>(bodies.size());
      for (byte[] body : bodies) {
        out.add(new FetchedBlock(body, arrived));
      }
      return out;
    }

    /**
     * As {@link #fetchRangeDetailed(Point, Point)}, with an explicit block-count cap for a caller
     * that already knows how many blocks the range holds (a batch of {@code maxBlocks} headers).
     * This sidesteps the slot-span heuristic inside {@code BlockFetchClient}, which under-counts
     * across Byron epoch-boundary blocks (an EBB shares its successor's slot, so a Byron range
     * holds more blocks than slots). The default keeps backwards compatibility for scripted
     * sessions by delegating to the two-arg form.
     */
    default List<FetchedBlock> fetchRangeDetailed(Point from, Point to, long maxBlocks) {
      return fetchRangeDetailed(from, to);
    }
  }

  /** Opens a {@link PeerSession} to a peer address (host:port). */
  public interface PeerSessionFactory {
    PeerSession connect(String peerAddress);
  }

  /**
   * The live mux-backed factory: connect TCP to {@code host:port}, negotiate the N2N handshake, and
   * expose ChainSync + BlockFetch over the mux. Initiator-only (no diffusion) — for tests and the
   * single-direction follow.
   */
  public static PeerSessionFactory tcpFactory(long networkMagic) {
    return tcpFactory(networkMagic, null, null, DiffusionObserver.NOOP);
  }

  /**
   * The live mux-backed factory <b>with diffusion</b> (plan {@code n2n-multipeer-diffusion.md}
   * Stage 1): same connect + handshake + ChainSync/BlockFetch initiators, but also starts the
   * {@link com.zw3rk.bean.node.relay.N2nDuplex} bundle on each peer's mux — so every one of the N
   * outbound connections also <em>serves our chain</em> (forged blocks diffuse) and pushes/pulls
   * the shared {@code mempool}. {@code reader} (e.g. {@code ChainDbChainReader} over the shared
   * ChainDb) and {@code mempool} are nullable; when {@code reader} is null this is the
   * initiator-only factory above. (Glue over the same setup {@code NodeFollower} uses; exercised by
   * the live soak — the diffusion bundle itself is unit-tested by {@code N2nDuplexTest}.)
   */
  public static PeerSessionFactory tcpFactory(
      long networkMagic,
      com.zw3rk.bean.network.protocols.ChainReader reader,
      com.zw3rk.bean.ledger.conway.Mempool mempool,
      DiffusionObserver diffusion) {
    return tcpFactory(networkMagic, reader, mempool, diffusion, null);
  }

  /**
   * As above, plus the {@link ConsumerRegistry} (nullable): every outbound connection that serves
   * our chain (the duplex responder half) is also tracked as a chain <em>consumer</em> keyed by the
   * connection id — registered once the handshake succeeds and unregistered when the session closes
   * (consumer observability, #48). The reader is wrapped so its RequestNext cadence / park-at-tip /
   * blocks served flow into the registry. Null registry ⇒ no consumer tracking (the prior
   * behaviour).
   */
  public static PeerSessionFactory tcpFactory(
      long networkMagic,
      com.zw3rk.bean.network.protocols.ChainReader reader,
      com.zw3rk.bean.ledger.conway.Mempool mempool,
      DiffusionObserver diffusion,
      ConsumerRegistry consumers) {
    // One shared per-peer KeepAlive RTT tracker across every connection this factory makes, keyed
    // by
    // peer address. These connections are OUTBOUND (we dial directly); they do NOT traverse the
    // operator's inbound reverse SSH forward (#49).
    return tcpFactory(networkMagic, reader, mempool, diffusion, consumers, new RttTracker());
  }

  /**
   * As above, but with an <b>externally-supplied</b> {@link RttTracker} so the per-peer RTT EWMA it
   * records is also readable by the SHADOW-stage governor ({@link RttView}) — the tracker otherwise
   * lives only in this closure. Behaviour is identical to the 5-arg form (the connections still
   * record into it the same way); the caller can build a {@code rttTracker::smoothed}-backed {@link
   * RttView} for {@link MultiPeerConfig#peerGovernor}. Pass a fresh tracker when no sharing is
   * needed.
   */
  public static PeerSessionFactory tcpFactory(
      long networkMagic,
      com.zw3rk.bean.network.protocols.ChainReader reader,
      com.zw3rk.bean.ledger.conway.Mempool mempool,
      DiffusionObserver diffusion,
      ConsumerRegistry consumers,
      RttTracker rttTracker) {
    // Back-compat: no live-tip era supplier ⇒ diffuse under the Conway arm — correct for a pre-fork
    // (Conway) chain and the initiator-only / test factories. A producer past the Conway→Dijkstra
    // fork MUST pass the live-tip era supplier (the overload below), else it tags a Dijkstra-shaped
    // (3-element) tx with the Conway era arm and every full-validation peer DeserialiseFailure-s
    // it.
    return tcpFactory(
        networkMagic,
        reader,
        mempool,
        diffusion,
        consumers,
        rttTracker,
        () -> com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2.CONWAY_ERA);
  }

  /**
   * As above, but tagging the diffused mempool txids/txs with the live tip era arm {@code
   * diffuseEraIndex} (LF-8, #187). The N2N {@code TxSubmission2} tx envelope is {@code [eraIndex,
   * #6.24(tx)]}: the arm names which era's {@code GenTx} decoder the peer routes the body to. On a
   * chain past the Conway→Dijkstra fork the mempool reshapes a submitted Conway 4-element tx to the
   * native Dijkstra 3-element form; the diffuse arm must move to Dijkstra in lockstep, or the peer
   * decodes the 3-element body with its 4-element-requiring Conway decoder, hits a {@code
   * DeserialiseFailure}, and tears down the mini-protocol (the leios pool-reg re-serve loop). This
   * mirrors the single-peer {@code NodeFollower} path, which already threads {@code () ->
   * currentEraIndex(chainDb)}. Pass {@code () -> TxSubmission2.CONWAY_ERA} for a Conway-only chain.
   */
  public static PeerSessionFactory tcpFactory(
      long networkMagic,
      com.zw3rk.bean.network.protocols.ChainReader reader,
      com.zw3rk.bean.ledger.conway.Mempool mempool,
      DiffusionObserver diffusion,
      ConsumerRegistry consumers,
      RttTracker rttTracker,
      IntSupplier diffuseEraIndex) {
    // #23: no liveness shed wired ⇒ tx-diffusion is never paused (byte-identical to the pre-#23
    // factory). The multi-peer producer path passes a real shed via the overload below.
    return tcpFactory(
        networkMagic,
        reader,
        mempool,
        diffusion,
        consumers,
        rttTracker,
        diffuseEraIndex,
        () -> false);
  }

  /**
   * As above, plus the #23 liveness {@code shedding} gate: the shared {@link
   * LivenessShedController} the follow loop engages when it detects a self-inflicted consensus
   * stall (tip frozen while the node is busy diffusing). While it returns true, every outbound
   * duplex's {@code MempoolTxProvider} announces nothing to its peer, so the diffusion load
   * starving consensus is paused; the follow loop releases it (and diffusion resumes) the instant
   * the tip advances. {@code () -> false} is byte-identical to the un-gated factory.
   */
  public static PeerSessionFactory tcpFactory(
      long networkMagic,
      com.zw3rk.bean.network.protocols.ChainReader reader,
      com.zw3rk.bean.ledger.conway.Mempool mempool,
      DiffusionObserver diffusion,
      ConsumerRegistry consumers,
      RttTracker rttTracker,
      IntSupplier diffuseEraIndex,
      BooleanSupplier shedding) {
    return tcpFactory(
        networkMagic,
        reader,
        mempool,
        diffusion,
        consumers,
        rttTracker,
        diffuseEraIndex,
        shedding,
        address -> true);
  }

  /**
   * As above, plus {@code trustable}: whether the operator configured a peer address. A peer that
   * is not gets upstream's per-state ChainSync timeouts (ZD222: CanAwait 10 s, MustReply random
   * 601..911 s); configured peers keep the unbounded post-AwaitReply wait. {@code address -> true}
   * is the pre-ZD222 behaviour for every peer.
   */
  public static PeerSessionFactory tcpFactory(
      long networkMagic,
      com.zw3rk.bean.network.protocols.ChainReader reader,
      com.zw3rk.bean.ledger.conway.Mempool mempool,
      DiffusionObserver diffusion,
      ConsumerRegistry consumers,
      RttTracker rttTracker,
      IntSupplier diffuseEraIndex,
      BooleanSupplier shedding,
      java.util.function.Predicate<String> trustable) {
    return address -> {
      OutboundPeerSessions.Connection conn =
          OutboundPeerSessions.connect(
              address,
              networkMagic,
              reader,
              mempool,
              diffusion,
              consumers,
              rttTracker,
              diffuseEraIndex,
              shedding,
              trustable.test(address));
      ChainSyncClient chainSync = conn.chainSync();
      BlockFetchClient blockFetch = conn.blockFetch();
      LocliBlockFetchTrace.noteNetwork(networkMagic);
      LocliBlockFetchTrace.Observer fetchTrace = new LocliBlockFetchTrace.Observer();
      blockFetch.setFetchObserver(fetchTrace);
      return new PeerSession() {
        @Override
        public ChainSyncMessage findIntersect(List<Point> points) {
          return chainSync.findIntersect(points);
        }

        @Override
        public void sendRequestNext() {
          chainSync.sendRequestNext();
        }

        @Override
        public ChainSyncMessage receiveNext() {
          return chainSync.receiveNext();
        }

        @Override
        public ChainSyncMessage receiveNext(long timeoutNanos) {
          return chainSync.receiveNext(timeoutNanos);
        }

        @Override
        public List<byte[]> fetchRange(Point from, Point to) {
          return blockFetch.fetchRange(from, to);
        }

        @Override
        public void armLocliFetch(
            List<BlockHeader> headers, boolean headAlreadyStored, String connectionId) {
          fetchTrace.arm(headers, headAlreadyStored, connectionId);
        }

        @Override
        public void disarmLocliFetch() {
          fetchTrace.disarm();
        }

        @Override
        public List<FetchedBlock> fetchRangeDetailed(Point from, Point to) {
          return blockFetch.fetchRangeDetailed(from, to);
        }

        @Override
        public List<FetchedBlock> fetchRangeDetailed(Point from, Point to, long maxBlocks) {
          return blockFetch.fetchRangeDetailed(from, to, maxBlocks);
        }

        @Override
        public void close() {
          conn.close();
        }
      };
    };
  }

  /** A {@link SelectView} any real candidate beats — our tip before any local chain exists. */
  private static final SelectView GENESIS_FLOOR =
      new SelectView(-1L, -1L, new byte[0], -1L, new byte[0]);

  /**
   * Validated headers buffered before triggering a select + a single batched BlockFetch of the run.
   * Sized to flush (fetch + adopt) well within a relay's drop cadence — a too-large batch never
   * completes before the relay resets, so the buffered run is lost and re-streamed, stalling
   * catch-up; this is small enough to make steady progress across drops yet still amortises the
   * body fetch + selection over the run (vs a request per block). Also &lt; {@code k}, so the
   * fragment never overflows mid-run.
   */
  private static final int BATCH_HEADERS = 64;

  /**
   * Hard time budget for a reorg body fetch (#125). A chain switch fetches the winning branch's
   * bodies via {@link PeerSession#fetchRange} <em>inside</em> {@code selectionMonitor}; that read
   * is bounded only by the 60 s mux timeout, so a hung/slow peer would freeze chain selection (and
   * the forge loop) for up to a minute — bean then forges on the stale fork (orphan) and reorgs ≈
   * as deep as the stall lasted (proof: reorg depth == slot span ≤ 60 s — see {@code
   * lode/research/consensus/forge-on-fork-stall.md}). Bounding the fetch to a few seconds (≪ 60 s)
   * caps the lock hold, so a dead peer costs one skipped switch (retried next tick), not a
   * minute-long tip freeze; a healthy fetch completes in &lt; 1 s.
   */
  private static final long REORG_FETCH_BUDGET_MILLIS = 4_000;

  /**
   * Reorg body fetches run on virtual threads so a budget timeout can abandon a hung read: the
   * abandoned read finishes (or hits the 60 s mux timeout) on its own unmounted vthread and is
   * discarded, while {@link #withinBudget} returns to release {@code selectionMonitor}. Safe to
   * share across co-resident networks: holds no per-network state; sizing is process-wide by
   * design. A task here is per-connection work: it reads one peer's session and, since WS81, checks
   * the bodies it read ({@link #checkOnFetchTask}).
   */
  private static final java.util.concurrent.ExecutorService REORG_FETCH_POOL =
      java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

  /**
   * Run {@code fetch} but give up after {@code budgetMillis}, returning empty rather than blocking
   * the caller — which may hold a lock — for the fetch's full duration. The work runs on {@code
   * exec} (a virtual-thread pool); on timeout the future is cancelled best-effort and its eventual
   * result discarded. Pure w.r.t. its inputs, so the budget behaviour is unit-testable without a
   * network. (#125)
   */
  public static <T> Optional<T> withinBudget(
      java.util.concurrent.Callable<Optional<T>> fetch,
      long budgetMillis,
      java.util.concurrent.ExecutorService exec) {
    java.util.concurrent.Future<Optional<T>> f = exec.submit(fetch);
    try {
      return f.get(budgetMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.TimeoutException te) {
      f.cancel(
          true); // best-effort; a blocking socket read may not interrupt — it finishes + is dropped
      return Optional.empty();
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      f.cancel(true);
      return Optional.empty();
    } catch (java.util.concurrent.ExecutionException ee) {
      return Optional.empty(); // the fetch threw — treat as a failed fetch (retry next tick)
    }
  }

  /**
   * Number of points offered in a ChainSync findIntersect (#67). Exponentially spaced back from the
   * tip (0,1,2,4,8,…), so 16 reaches 2^14 ≈ 16k blocks — well past the {@code k}=2160 rollback
   * bound (a fork deeper than k is refused anyway), while staying a short list. Enough to always
   * find a common ancestor when our tip is on a losing fork, recovering instead of wedging.
   */
  private static final int MAX_INTERSECT_POINTS = 16;

  /**
   * #69: how long the chain tip may stay frozen while peers are connected before the follow force-
   * reconnects to break a keepalive-masked ChainSync stall. Above the reconcile period (a single
   * quiet cycle must not trip it) and the steady block gap, yet well below the 4400466 stall (~6
   * min frozen). A genuine network-wide quiet stretch longer than this costs one cheap reconnect.
   */
  static final long STALL_RECOVERY_MILLIS = 150_000;

  /**
   * #177 (recalibrated to peer-ahead-by-height) the FAST stall window for a PEER-AHEAD blind
   * follow. When bean's adopted tip has been frozen this long AND a peer's validated candidate
   * chain is at a strictly greater block number ({@link #peerAheadByHeight}), the network has
   * provably produced blocks bean is not fetching (a keepalive-masked ChainSync stall whose frozen
   * candidate fragments would otherwise make {@link #stallResponse} wait a full {@link
   * #STALL_RECOVERY_MILLIS} window before reconnecting). Far below the generic 150 s window — the
   * live leios follow stall sat frozen 150-385 s — yet above the reconcile/health cadence so a
   * single quiet tick can't trip it.
   *
   * <p><b>Why peer-ahead, not wall-clock.</b> The original #177 fast watchdog fired when the frozen
   * tip was ≥45 slots <em>behind wall-clock</em>. That is miscalibrated for a low-density net
   * (leios f=0.05, 1 s slots ⇒ 70-180 s block gaps): a current head is legitimately 45+ slots
   * behind wall-clock between EVERY normal block, so the watchdog mis-fired on ordinary inter-block
   * gaps and its {@link #forceReconnectAll()} thrash prevented progress (the observed wedge). Bean
   * is genuinely behind only when a PEER advertises a higher block it is not receiving; when no
   * peer is ahead (the "network 0" state), the frozen tip is normal and a reconnect gets nothing
   * new. This is the same peer-ahead signal {@link #stallResponse} uses for {@link
   * StallResponse#RECONNECT_PEER_AHEAD}, so the fast watchdog is just a faster (45 s vs 150 s)
   * version of that reconnect.
   */
  static final long STALL_PEER_AHEAD_RECOVERY_MILLIS = 45_000;

  /**
   * #183 (LF-2): the minimum gap between two RE-ANCHOR attempts onto the same trusted peer's chain.
   * A trusted seed offering a {@code >k} fork is re-anchored to rather than banned, but if the
   * re-anchor cannot yet complete (its common ancestor is not a stored block — a full re-sync is
   * needed) we must not re-run the deep reorg on every selection tick. Backed off so the follow
   * keeps making progress (reconnect/re-intersect re-anchors the fragment shallower over time)
   * without thrashing the chain store.
   */
  static final long RE_ANCHOR_BACKOFF_MILLIS = 30_000;

  /**
   * #88 fast peer-quality eviction. The producer orphans a forged block when it is behind / on a
   * stale tip at its leader slot; the parallel-follower study (#84) traced that to slow
   * ledger-peers not evicted fast enough — the 150 s {@link #STALL_RECOVERY_MILLIS} backstop is far
   * too slow for a producer. So tick {@link PeerHealthMonitor} every {@code HEALTH_TICK_MILLIS}:
   * evict any peer that falls sustainedly behind the others (or goes silent) and top up at once,
   * keeping us caught-up. See {@link PeerHealth} + lode/plan/peer-fast-eviction.md.
   */
  private static final long HEALTH_TICK_MILLIS = 4_000;

  /**
   * The <b>adopt-stuck</b> watchdog window (see {@link AdoptStuckWatchdog}). Once a peer has been
   * meaningfully ahead AND our adopts have kept failing (a body-hash VERIFY-FAIL / CANNOT_FETCH),
   * continuously for this long without our adopted tip advancing, the follow loop raises the loud,
   * observable adopt-stuck alarm. Deliberately ABOVE the #177 fast peer-ahead reconnect window
   * ({@link #STALL_PEER_AHEAD_RECOVERY_MILLIS}, 45 s) so a genuinely blind ChainSync / single
   * bad-serving peer gets its cheap reconnect first; this fires only on the SUSTAINED residue a
   * reconnect could not clear — the validation/codec-reject class that stranded a leios producer
   * ~223 blocks behind with zero partition-watchdog fires. It NEVER auto-reconnects (a
   * deterministic reject fails identically after any restart); its value is the alarm + published
   * state.
   */
  static final long ADOPT_STUCK_WINDOW_MILLIS = 120_000;

  /**
   * The adopt-stuck lead bar: a peer must advertise a validated chain at least this many blocks
   * beyond our adopted tip to count as "meaningfully ahead". Small and conservative — a single
   * header racing adoption (lead 1-2) is a normal height race, not a stuck adoption.
   */
  static final long ADOPT_STUCK_LEAD_THRESHOLD = 3;

  /**
   * How recent the last fetch/verify failure ({@code CANNOT_FETCH}) must be to still count the
   * adopt as "failing" for the adopt-stuck watchdog. Comfortably above the health tick (4 s) and
   * the selection tick (200 ms, which re-records the failure on every stuck adopt attempt), so a
   * genuine ongoing stuck stays flagged, while a stale failure from a since-recovered follow ages
   * out.
   */
  static final long ADOPT_STUCK_OUTCOME_STALENESS_MILLIS = 30_000;

  /**
   * #23 the <b>liveness</b> watchdog window (see {@link LivenessWatchdog}): how long the adopted
   * tip may stay frozen WHILE the node is busy (a non-empty mempool driving tx-diffusion) before
   * the follow loop LOOKS for a self-inflicted consensus stall. A ~57 tx/s flood froze a live leios
   * producer's follow ~305 s; this window sits well below that so the alarm can still be raised in
   * time. Overridable with {@code -Dcardano.bean.liveness.window.millis} for a deployment with an
   * unusual block cadence.
   *
   * <p><b>The window is a schedule, not a detector (corrected 2026-08-12).</b> This comment used to
   * claim the window "never fires on a healthy producer that keeps adopting" because it sits
   * "comfortably above a normal inter-block gap". That is empirically FALSE. Block gaps are
   * exponential, not bounded: the live mainnet producer's 28 552 adopted-block runs have a 20.209 s
   * mean with {@code P(gap ≥ 75 s) = 0.02494} (modelled {@code e^(−75/20.209) = 0.02445} — a
   * near-exact fit), so with a continuously non-empty mempool the window is crossed {@code Σ⌊gap/75
   * s⌋ = 738} times over 6.678 days: 110.5/day, and 442 fires were in fact recorded at a 93-102/day
   * plateau. Nor can a larger window fix it — ~1 false positive/day needs {@code T ≈ 170 s}. The
   * fire is therefore gated on BLOCK evidence ({@link #livenessCorroborated}); this constant only
   * decides when that evidence is first consulted.
   */
  static final long LIVENESS_STALL_WINDOW_MILLIS =
      Long.getLong("cardano.bean.liveness.window.millis", 75_000L);

  /**
   * #28 (Track B) the <b>delivery-drought-while-busy</b> re-diversification window: how long the
   * adopted tip may stay frozen WHILE the node is busy (a non-empty mempool driving diffusion), NO
   * peer is ahead by height, AND fresh spare peers are reachable, before the follow forces a
   * re-diversifying top-up — reaching for the available spares rather than parking idle on the
   * current (possibly collapsed) set of silent bearers. This is the ingress-side complement of #23:
   * #23 sheds OUR outbound tx-diffusion load, this refreshes the PEERS. Kept below the #23 shed
   * window ({@link #LIVENESS_STALL_WINDOW_MILLIS}, 75 s) so the follow reaches for fresh deliverers
   * before it must shed, and above the health/reconcile cadence so a single quiet tick cannot trip
   * it. Crucially it is <b>additive only</b> — a top-up that ADDS available spares, never a blunt
   * {@link #forceReconnectAll()} — and it fires ONLY while spares exist, so it is thrash-safe on a
   * low-density net where a frozen tip with no peer ahead is a normal inter-block gap (the #177
   * anti-thrash lesson): it can never tear down a working bearer, and does nothing when there is
   * nothing to re-diversify to (the genuinely-thin-supply case). Overridable with {@code
   * -Dcardano.bean.delivery.drought.window.millis}.
   */
  static final long STALL_DELIVERY_DROUGHT_MILLIS =
      Long.getLong("cardano.bean.delivery.drought.window.millis", 45_000L);

  /**
   * #104: a fast background re-select cadence. A dedicated ticker runs {@link
   * #selectAndMaybeSwitch} every {@code SELECTION_TICK_MILLIS} so bean's adopted tip tracks the
   * best validated cross-peer chain CONTINUOUSLY — closing the 1-2 block flush lag (#100) <em>off
   * the forge thread</em>. This is the replacement for the #101 adopt-before-forge, which ran the
   * same (block-fetching, monitor-holding) switch ON the forge thread and could stall it past a
   * leader-slot boundary (#104). Far below a 1 s slot so the producer's mayForge can be a pure
   * in-memory check.
   */
  private static final long SELECTION_TICK_MILLIS = 200;

  /** #88: a just-evicted peer is not re-dialed for this long (avoid evict→re-dial churn). */
  private static final long EVICT_COOLDOWN_MILLIS = 60_000;

  /**
   * adoption-latency.md Part B / Increment 1: emit the per-field tip-delivery p50/p95 summary at
   * most this often (measurement is always on; the log is throttled so it does not spam).
   */
  private static final long TIP_LAG_LOG_MILLIS = 60_000;

  /**
   * Report a TxSubmission2 ingest ({@code tx.r}) session only once it has been silent this long.
   * Well inside the idle deadline that ends such a session, so an operator sees the wedge forming
   * and can act before the automatic recovery does — and far above any normal quiet spell, so a
   * healthy node never logs this at all.
   */
  private static final long TX_INGEST_NOTICE_MILLIS = 120_000;

  // A2.3 of the de-static plan: the tx-ingest registry warnOnStalledTxIngest reads. Defaults to
  // the process-wide registry, so every existing caller (which never wires it) is unchanged; a
  // caller (or a test) can swap it — mirrors RelayServer's `ingest` field.
  private volatile TxIngestActivity ingest = TxIngestActivity.shared();

  /**
   * Wire the tx-ingest registry {@link #warnOnStalledTxIngest} reads. Package-private: no public
   * caller needs it yet.
   */
  void ingestActivity(TxIngestActivity ingest) {
    this.ingest = ingest;
  }

  /**
   * The tx-ingest early warning (2026-08-05 mainnet incident). The producer took ZERO transactions
   * for 50.5 h because every peer's {@code tx.r} responder was parked in an unbounded receive, and
   * <em>nothing on the node said so</em> — the wedge was only readable afterwards, from the mux
   * drop log, once the peer had reset the connection. This prints the per-connection idle age of
   * any ingest session that has gone quiet, on the same 60 s cadence as the tip-delivery summary.
   *
   * <p>Silent on a healthy node: the line appears only when some session has been silent longer
   * than {@link #TX_INGEST_NOTICE_MILLIS}. The full gauge (every session, always) is on the
   * Prometheus endpoint as {@code bean_txsub2_ingest_idle_seconds}.
   */
  private void warnOnStalledTxIngest() {
    String line = describeStalledIngest(ingest, TX_INGEST_NOTICE_MILLIS);
    if (line != null) {
      LOG.log(System.Logger.Level.WARNING, line);
    }
  }

  /**
   * The pure decision behind {@link #warnOnStalledTxIngest}: the warning line, or {@code null} on a
   * healthy registry (no session silent past {@code noticeMillis}). Extracted so the logic is
   * unit-testable over a virtual clock without wiring a live TxSubmission2 session.
   */
  static String describeStalledIngest(TxIngestActivity ingest, long noticeMillis) {
    List<TxIngestActivity.Sample> samples = ingest.samples();
    if (samples.isEmpty() || samples.get(0).idleMillis() < noticeMillis) {
      return null; // samples are most-idle first, so one comparison settles it
    }
    long stalled = samples.stream().filter(s -> s.idleMillis() >= noticeMillis).count();
    return String.format(
        "⚠️ [tx-ingest] %d of %d peer(s) have answered no tx request recently — %s",
        stalled, samples.size(), ingest.describe());
  }

  /**
   * adoption-latency.md Part B / Increment 3: under {@code --peer-rank tip-delivery}, evict a peer
   * whose smoothed tip-delivery lag exceeds this (millis) even if it clears the coarse 3-block/30-s
   * gates — a chronically-slow-but-on-chain source that drags the producer's tip. The {@code
   * TipDeliveryTracker}'s min-sample floor + EWMA provide the hysteresis (no single slow header
   * trips it); {@code minKeep} still bounds how many a tick may drop. Tuned to the &lt; Δ=5&nbsp;s
   * VRF-tiebreak window: a peer &gt; 4&nbsp;s behind the field is a real propagation-race
   * liability.
   */
  private static final long SLOW_TIP_LAG_MILLIS = 4_000;

  /**
   * adoption-latency.md Part B / Increment 3: the tip-delivery-mode health thresholds — the coarse
   * gates unchanged, plus the slow-tip eviction. Selected over {@link #HEALTH_THRESHOLDS} only when
   * {@code --peer-rank tip-delivery}.
   */
  private static final PeerHealth.Thresholds HEALTH_THRESHOLDS_TIP =
      new PeerHealth.Thresholds(3, 8_000, 30_000, 6, OptionalLong.of(SLOW_TIP_LAG_MILLIS));

  /**
   * #77 follow-path fail-open — the durability fix for the tonight-outage. A single follow-path
   * header-validation false-reject bans the peer serving that header; when the header is CANONICAL
   * every peer (incl. the configured seed) serves it, so bean bans them ALL and wedges (no peer
   * left ahead of its tip). ON by default: when a quorum of distinct peers — or a configured seed —
   * all reject the SAME header, treat it as OUR bug, alert, and hold WITHOUT banning them. Set
   * {@code -Dcardano.bean.follow.failopen.off=true} to revert to the old ban-every-rejector
   * behaviour.
   */
  private static final boolean FAIL_OPEN_ENABLED =
      !Boolean.getBoolean("cardano.bean.follow.failopen.off");

  /**
   * #77 distinct-peer quorum for the seedless fail-open path ({@code
   * -Dcardano.bean.follow.failopen.quorum=N}, default {@link FailOpenDecision#DEFAULT_QUORUM}).
   * Clamped to ≥ 2 so a misconfiguration can NEVER disable adversary banning — a lone (sub-quorum)
   * bad peer is always still rejected + banned, preserving today's single-adversary safety.
   */
  private static final int FAIL_OPEN_QUORUM =
      Math.max(
          2,
          Integer.getInteger(
              "cardano.bean.follow.failopen.quorum", FailOpenDecision.DEFAULT_QUORUM));

  /**
   * #77 bound on the number of distinct rejected-header hashes tracked at once (LRU). Rejects are
   * rare (a real bug or an adversary), so this generous cap is essentially never hit; it just keeps
   * the evidence map from growing without bound over a long-lived process.
   */
  private static final int FAIL_OPEN_MAX_HASHES = 4_096;

  /** For rendering a rejected header hash in the #77 fail-open alert. */
  private static final HexFormat HEX = HexFormat.of();

  /**
   * #64: how often a WARM-held peer re-checks whether it should become hot (or be retired). Warm
   * promotion is a slow scout decision driven by the reconcile cadence, not a latency-critical path
   * (a fresh top-up peer starts hot), so a coarse poll keeps a parked warm vthread near-idle. Only
   * reached when the warm/hot split (--warm-pool) holds a peer warm; on the OFF path every peer is
   * hot and this is never hit.
   */
  private static final long WARM_HOLD_POLL_MILLIS = 1_000;

  /**
   * #88 health thresholds: evict a peer ≥ 3 blocks behind the best peer for ≥ 8 s (rides out normal
   * ±1-block propagation jitter), or one that delivered no headers for ≥ 30 s; never drop below 6
   * peers in a tick. Tuned to the experiment (followers stayed within ±1 block of the tip).
   */
  private static final PeerHealth.Thresholds HEALTH_THRESHOLDS =
      new PeerHealth.Thresholds(3, 8_000, 30_000, 6);

  /**
   * A read-only per-peer RTT lookup (smoothed EWMA, nanoseconds) the SHADOW-stage governor ranks by
   * — the {@link RttTracker}'s {@code smoothed} reading surfaced without exposing the tracker
   * itself (it lives in the {@code tcpFactory} closure, not on the follower). Empty ⇒ no RTT sample
   * for that peer. Default {@link #NONE} (no RTT information) keeps the shadow latency-blind when
   * not wired.
   */
  @FunctionalInterface
  public interface RttView {
    OptionalDouble smoothedNanos(String peer);

    /** No RTT information for any peer (the shadow then ranks on freshness + recency only). */
    RttView NONE = peer -> OptionalDouble.empty();
  }

  /**
   * #peer-governor SHADOW stage: the rollout mode (default {@link PeerGovernorMode#OFF}). SHADOW ⇒
   * each reconcile cycle computes + logs the {@code PeerSelectionGovernor}'s would-be action beside
   * what the live path did; it changes NOTHING about live peer selection (the flag/flip stages are
   * reserved). Wired once at construction ({@link MultiPeerConfig}), never mutated by the loop; a
   * {@code final} field is safely published to the reconcile-loop thread.
   */
  private final PeerGovernorMode peerGovernorMode;

  /**
   * The SHADOW-stage RTT signal source (default {@link RttView#NONE}). See {@link
   * MultiPeerConfig#peerGovernor}.
   */
  private final RttView rttView;

  /**
   * The configured root/seed peers ({@code --peers}) the SHADOW-stage governor treats as local
   * roots (never demoted/forgotten). The dynamic follow loop does not otherwise distinguish roots,
   * so they are supplied to the governor wiring. Default empty (no roots ⇒ the shadow protects
   * none). An immutable copy.
   */
  private final Set<String> shadowLocalRoots;

  /**
   * #77: the configured {@code --peers} seed/bootstrap peers — the operator's trust anchors. A
   * follow-path header reject served by a seed (or by a quorum of distinct peers) is treated as a
   * likely bean bug and fails OPEN rather than banning everyone and wedging. Default empty (no seed
   * ⇒ only the distinct-peer quorum can trigger the fail-open). Wired by the node from {@code
   * cfg.peers()}; an immutable copy. See {@link FailOpenDecision}.
   */
  private final Set<String> seedPeers;

  /** E53: our own relays' peer addresses ({@link MultiPeerConfig#ownRelays}). */
  private final Supplier<Set<String>> ownRelays;

  /**
   * Bean-scaled SHADOW-stage governor targets (documented constants; no CLI knob this stage). The
   * upstream caught-up "deadline" defaults are 60 root / 150 known / 30 established / 20 active
   * (peer-selection-governor.md), tuned for a full diffusion node holding hundreds of peers. bean
   * today follows ~{@code --ledger-peers N} (≈20) peers, treating connected ≈ active, so the
   * shadow's active target is set to {@code N} and known/established give modest headroom above it
   * — keeping the over-active shed signal meaningful at bean's scale without inventing a churn
   * regime. The active target is intentionally close to the followed count so the shadow reports
   * "shed the worst" only when the live path is genuinely over the governor's active ceiling.
   */
  static PeerSelectionTargets shadowTargets(int ledgerPeers) {
    int active = Math.max(1, ledgerPeers);
    int established = active + active / 2 + 1; // ~1.5× active headroom
    int known = established * 3; // a known pool wider than the connected set
    return new PeerSelectionTargets(0, known, established, active, 0, 0, 0);
  }

  /**
   * #64: the WARM-pool target — {@code ceil(1.5 × hotTarget)}, the established (connected) ceiling
   * the follow loop oversamples toward so a {@code hotTarget}-sized HOT set is the freshest slice
   * of a wider warm pool. Shared by the node wiring (the ledger-peer supplier target) and {@link
   * #warmPoolTargets(int)} so the oversample and the governor targets agree.
   */
  static int warmTarget(int hotTarget) {
    return (int) Math.ceil(1.5 * Math.max(1, hotTarget));
  }

  /**
   * #64: the governor targets for the warm/hot split — {@code active = hotTarget} (the FIXED hot
   * ceiling, not {@code desired.size()}), {@code established = warmTarget(hotTarget)} (the
   * oversampled connected pool), {@code known = 3× established}, plus the documentary big trio
   * 3/6/9. With the snapshot's {@code active = hot < established = connected}, the governor's
   * over-active {@code DemoteHot} fires against the HOT set by quality whenever it exceeds the
   * ceiling — the warm/hot quality trim. (The big trio is not read by {@link
   * com.zw3rk.bean.network.protocols.peerselection.PeerSelectionGovernor#decide}; it documents the
   * intended backbone reservation.)
   */
  static PeerSelectionTargets warmPoolTargets(int hotTarget) {
    int active = Math.max(1, hotTarget);
    int established = warmTarget(active);
    int known = established * 3;
    return new PeerSelectionTargets(0, known, established, active, 9, 6, 3);
  }

  /**
   * Periodic quiescent-shadow summary cadence: when the shadow is quiescent (the live path matches
   * the governor) emit a single summary line at most this often, rather than spamming "nothing to
   * do" every reconcile (~60 s). A non-empty would-be action is always logged.
   */
  private static final long SHADOW_QUIESCENT_LOG_MILLIS = 600_000L; // ~10 min

  /**
   * One peer's candidate fragment + its rollback-able validator + the count buffered since the last
   * fetch (so a run of headers is fetched in one batched BlockFetch).
   */
  private static final class PeerState {
    final CandidateFragment fragment;
    final PeerHeaderValidator validator;
    int pending;

    PeerState(CandidateFragment fragment, PeerHeaderValidator validator) {
      this.fragment = fragment;
      this.validator = validator;
    }
  }

  private final ChainDb chainDb;
  private final ReorgCoordinator coordinator;

  /**
   * The deep-re-anchor UTxO self-heal hook (RCA
   * lode/research/storage/utxo-reorg-view-corruption.md, option 3), or {@code null}. Passed to the
   * trusted deep-re-anchor executor in {@link #reAnchorToTrustedPeer} so a re-anchor below the
   * settled UTxO overlay's flushed frontier re-derives the live UTxO from local storage instead of
   * silently leaving the orphaned folded state baked into the runs.
   */
  private final ChainDbReorgExecutor.DeepReanchorGuard deepReanchorGuard;

  private final MultiPeerSelection selection;
  private final Supplier<PeerHeaderValidator> validatorFactory;
  private final CandidateRegistry registry;

  /**
   * #77: which distinct peers have rejected each header hash on the follow path — the evidence the
   * {@link FailOpenDecision} fail-open classifier reads (bounded, thread-safe). Peers record
   * concurrently on their own {@link #runPeer} threads.
   */
  private final FollowRejectTracker rejectTracker = new FollowRejectTracker(FAIL_OPEN_MAX_HASHES);

  private final PeerSessionFactory factory;
  private final Point fallbackStart;
  private final long reconnectBackoffMillis;

  /** M1 test seam: the redial backoff sleeper. Production parks the follow thread for real. */
  @FunctionalInterface
  interface RedialSleeper {
    void sleep(long millis);
  }

  private volatile RedialSleeper redialSleeper = MultiPeerFollower::sleep;

  /** M1: install a recording or no-op sleeper for the redial delay-sequence test. */
  void setRedialSleeperForTest(RedialSleeper sleeper) {
    redialSleeper = java.util.Objects.requireNonNull(sleeper, "sleeper");
  }

  // FOLLOW-9 (2026-07-13 review §A): the dynamic reconcile loop's liveness heartbeat — incremented
  // once per tick. It is the monotonic proof that the loop carrying ALL the recovery machinery
  // (the #69/#88/#136/#177 stall watchdogs + health-tick eviction + reconnect) is actually running;
  // 0 ⇒ absent. The static --peers overload now routes through the same loop, so its heartbeat
  // advances too — the observable the FOLLOW-9 regression asserts (an operator can read it as
  // well).
  private final AtomicLong reconcileTicks = new AtomicLong();
  // FOLLOW-11: how many selection ticks threw a RuntimeException. The ticker MUST survive a
  // transient
  // selection failure (a decode error at the tip, a momentarily-closed ChainDb), but a PERSISTENT
  // failure — the fork choice silently dead while the node looks alive — must be diagnosable, not
  // swallowed. This counter + a throttled stderr line surface it. 0 ⇒ no selection tick has failed.
  private final AtomicLong selectionTickErrors = new AtomicLong();

  /**
   * Piece D (lode/plan/leios-adopt-throughput-under-load.md): a monotone count of every selection
   * tick {@link #runSelectionTick} has run (success or failure alike) — the test-visible witness
   * that the ticker is respecting its cadence (the {@link #SELECTION_TICK_MILLIS} sleep, or {@link
   * CatchupCadence}'s bounded fast path) rather than busy-spinning. Package-visible via {@link
   * #selectionTickCount()}.
   */
  private final AtomicLong selectionTickCount = new AtomicLong();

  private final Map<String, PeerSession> sessions = new ConcurrentHashMap<>();
  // FOLLOW-1 (2026-07-13 review §A): the sessions with a reorg body fetch currently in flight — a
  // live BlockFetch reader on the channel, possibly one a budget expiry abandoned but could NOT
  // interrupt (MuxChannel.receive parks in awaitUninterruptibly). Single-flighted so a second
  // fetchRange never runs concurrently on the same session and poisons the channel (two readers
  // stealing each other's messages). Keyed by session identity; the value is a per-fetch TOKEN
  // (never reused), so releasing the slot is a compare-and-remove (remove(session, token)) that can
  // only free the attempt that installed it — never a newer attempt's slot. Released synchronously
  // once that attempt's own read TRULY completes: on success, right after budgetedSessionFetch's
  // `get` returns; on a budget timeout, only later, from whenComplete, when the abandoned reader
  // eventually finishes.
  private final ConcurrentHashMap<PeerSession, Object> fetchInFlight = new ConcurrentHashMap<>();

  /**
   * Where a completed fetch hands its single-flight removal. Production runs the removal
   * immediately, which is today's {@code whenComplete} behaviour. A test may defer it and run the
   * removal later, to prove that the SUCCESS path in {@link #budgetedSessionFetch} does not depend
   * on this callback having run yet — it releases its own token synchronously once {@code get}
   * returns.
   */
  private volatile Consumer<Runnable> fetchSlotRelease = Runnable::run;

  private final Object selectionMonitor = new Object();
  private long adopted; // guarded by selectionMonitor; for throttled progress logging
  // #183 (LF-2): the last wall-clock time a trusted-peer deep-fork RE-ANCHOR was attempted, per
  // peer. A trusted seed offering a chain that forks >k below our (wrong-fork) tip is re-anchored
  // to — never banned — but the re-anchor is BOUNDED/backed off (RE_ANCHOR_BACKOFF_MILLIS) so a
  // peer
  // that can't yet be adopted (its common ancestor is not a stored block) does not thrash the reorg
  // every selection tick. Guarded by selectionMonitor (only touched inside selectAndMaybeSwitch).
  private final Map<String, Long> lastReanchorAttemptMillis = new HashMap<>();
  // #184b (LF-4): the last wall-clock time a STUCK-adopt diagnostic was printed, so the precise
  // per-tick "why is the tip not advancing" line is throttled (selectAndMaybeSwitch runs every
  // SELECTION_TICK_MILLIS = 200 ms). Guarded by selectionMonitor.
  private long lastStuckDiagMillis;
  // #184b (LF-4, follow-up): throttle for the body-fetch FAILURE reason (timeout / short / verify),
  // so that if a chunk still can't be fetched the log says which — separately from
  // lastStuckDiagMillis
  // (a fetch attempt happens inside the executor's build, before the stuck line). Guarded by
  // selectionMonitor (branchBuilderFor's fetch runs inside selectAndMaybeSwitch / reAnchor).
  private long lastFetchFailDiagMillis;
  // #133: the highest validated cross-peer candidate block number, cached as a volatile long the
  // producer's forge gate reads O(1) — instead of scanning registry.candidateTips() on every (rare,
  // announce-critical) led slot. Refreshed on the FOLLOW path in selectAndMaybeSwitch (which
  // already
  // snapshots candidateTips under selectionMonitor), i.e. on every selection tick + flush — so it
  // is
  // fresh at the live forging edge. Long.MIN_VALUE until the first selection (no candidate known ⇒
  // ForgeSyncGate.onBestValidatedChain fails open, exactly as an empty scan did).
  private volatile long bestCandidateBlockNoCache = Long.MIN_VALUE;
  // P1.1 (#143): beside the height cache above, the best validated candidate's FULL Praos view +
  // its
  // tip hash, published TOGETHER as one immutable snapshot in a single volatile reference (never a
  // torn (view, hash) pair). The producer's forge gate (ForgeSyncGate.onBestValidatedChain) reads
  // it
  // O(1) to VRF-tiebreak an equal-height fork against bean's own tip — so the forge gate cannot
  // pass
  // on a sibling the cross-peer selector would reject on the VRF. Refreshed on the same follow path
  // as bestCandidateBlockNoCache (selectAndMaybeSwitch, under selectionMonitor). null until the
  // first
  // selection (no candidate ⇒ the gate fails open, exactly as an empty scan did).
  private volatile ForgeSyncGate.ForgeGateSnapshot forgeGateSnapshotCache =
      new ForgeSyncGate.ForgeGateSnapshot(null, ForgeSyncGate.WeightedBoosts.INACTIVE, null);
  // SHADOW-stage governor: last wall-clock at which a "quiescent" shadow summary was logged.
  // Touched only by the single reconcile-loop thread (like lastReconcileAtMillis), so a plain long
  // is safe — no cross-thread sharing.
  private long lastQuiescentShadowLogMillis;

  // Multi-peer producer η feed: after each adoption the WINNING validator's η — by construction the
  // selected chain's η — is published to `liveEpochNonce` for the block producer to forge with (the
  // single-peer equivalent of HeaderMonitor.liveEpochNonce(); see LiveEpochNonce). Each peer
  // captures its own validator's η in its OWN thread (nonceByPeer), so the cross-peer publish in
  // the
  // selection monitor never races a peer thread mutating its validator.
  // Wired once at construction (MultiPeerConfig); final ⇒ safely published. nullable ⇒ no producer
  // ⇒ no feed (a non-producing follow supplies Optional.empty()).
  private final LiveEpochNonce liveEpochNonce;
  // #137: the event-driven forge seam — publish each adopted tip so the producer's late-spin is
  // woken the instant a fresh tip lands (event-driven-forge-veto.md). Nullable ⇒ no consumer.
  private final TipEvents tipEvents;
  // #168 (LX2): the network header-format detector. After each committed cross-peer switch the new
  // canonical tip's Dijkstra Leios header format is fed here, so a producer in --leios-header-mode
  // auto auto-switches its forge when the network definitively moves 10→12-field. Nullable ⇒ off.
  private final com.zw3rk.bean.consensus.LeiosHeaderFormatDetector leiosHeaderDetector;
  // P0 tentative-header diffusion pipelining: the shared instance the serve-path readers consult.
  // Published in branchBuilderFor the instant a fetched run is body-hash-verified (before ledger
  // validation), reconciled after every reorg attempt. Wired once at construction
  // (MultiPeerConfig); final ⇒ safely published. Nullable ⇒ off (pre-P0 post-commit serve).
  private final com.zw3rk.bean.node.relay.TentativeHeaderPipelining tentativePipelining;
  // Pipelined-ChainSync window depth per peer (adoption-latency.md). 1 ⇒ the legacy synchronous
  // consume loop (one request per RTT), byte-identical to before this change and the DEFAULT so a
  // deploy is an explicit operator opt-in (the #136-wedge de-risk pattern). >1 ⇒ keep up to this
  // many MsgRequestNext in flight so a header backlog drains in ~one RTT per window — cutting the
  // recovery lag that makes the producer forge on a stale tip. Read once per fragment open.
  private final int pipelineDepth;
  private final Map<String, EpochNonceSnapshot> nonceByPeer = new ConcurrentHashMap<>();

  /**
   * #110 the Ouroboros common-prefix bound (security parameter k). A peer's RollBackward deeper
   * than this — measured against our adopted tip — is rejected fail-closed (the peer
   * dropped/banned), so the follow can NEVER destructively truncate settled history to a k+-deep
   * fork. Honest Praos never rolls back more than k, so a k+-deep roll is wrong-network /
   * adversarial / a stale intersect (the leios multi-peer 32 h tip-rollback: a from-genesis
   * producer rolled 117 000 slots / ≫k below its tip). Defaults to {@link
   * MultiPeerConfig#DEFAULT_SECURITY_PARAM_K} and also bounds each candidate fragment's window; the
   * node wiring keeps it in lock-step with the ChainDb's k. Tests inject a small value so the guard
   * is exercised without building a k-deep chain. Wired once at construction ({@link
   * MultiPeerConfig}).
   */
  private final int securityParamK;

  // FOLLOW-10: the OPT-IN eager per-candidate ledger seam (ADR-0023 L2.3 A2/A3, #65/#66) was
  // removed.
  // It was never wired into any production follow — only a single follower test enabled it — self-
  // documented as "net-negative for honest Praos", and duplicated the reorg body-fetch path. The
  // proven single-selected-chain A1 path (the MultiForkUtxoSink in the composite sink drives the
  // committed UTxO) is the sole live path. The standalone MultiForkCandidateLedger component (with
  // its own unit test + SyntheticMultiForkSoakIT) is retained; only the dead follower seam is gone.

  // #76 delivery-recency: wall-clock millis of the last adopted run fetched via each peer — the
  // signal the peer-stickiness governor (StickyPeers) uses to keep the peers actually serving us
  // the tip and churn the silent/slow ones, instead of churning by recency-of-addition. Stamped on
  // a SWITCHED adoption (the peer whose validated fragment won + that we BlockFetch'd from),
  // removed
  // on peer teardown. Multi-writer across peer threads ⇒ ConcurrentHashMap.
  private final Map<String, Long> lastServedAtMillis = new ConcurrentHashMap<>();

  // adoption-latency.md Part B / Increment 1: per-peer tip-delivery latency (how far behind the
  // first peer to deliver each new height a peer hands it to us). ALWAYS-ON measurement — recorded
  // on every extended header regardless of --peer-rank; it only *drives* selection when --peer-rank
  // is tip-delivery (Increment 3). This is the signal the follow lacked: lastServedAtMillis /
  // peerMetrics rank by adoption-recency (who won fork-choice), so a chronically-1-2-block-slow but
  // on-chain peer looked identical to a fast one — the residual steady-state tip-lag pipelining
  // (Part A) cannot fix. Fed from every runPeer thread ⇒ the tracker is internally concurrent.
  private final TipDeliveryTracker tipDelivery = new TipDeliveryTracker();

  // adoption-latency.md Part B / Increment 3: which per-peer signal drives retention/eviction.
  // ADOPTION (default) is byte-identical to before (StickyPeers by lastServedAtMillis, PeerHealth
  // by
  // the coarse 3-block/30-s gates only); TIP_DELIVERY ranks + evicts by the tipDelivery EWMA so the
  // producer stays anchored to the fastest deliverers. Set once at wiring (MultiPeerConfig).
  private final NodeConfig.PeerRankMode peerRank;

  /**
   * #197: the network's expected block density (active-slot coefficient / slot seconds; 0.05 on
   * preview/preprod/leios/mainnet), or 0.0 when unknown. Drives {@link #stallResponse}'s
   * quiet-plausibility judgement: a stall window whose expected block count makes zero observed
   * blocks statistically implausible escalates to the blunt reconnect on the FIRST watchdog fire
   * (the Cause-B all-peers ChainSync wedge; see
   * lode/research/consensus/follow-stall-all-peers-wedge.md), instead of preserving diffusion for a
   * second 150 s window on a "quiet network" hypothesis the density already refutes. Also gates the
   * partition watch ({@link #networkPartitionSuspected}) — the self-forge-masked delivery-drought
   * escalation — with the same default-off semantics (0.0 = unknown ⇒ off).
   */
  private final double activeSlotsPerSecond;

  /**
   * Fix 1 (adopt-side stale-own-fork re-anchor; RCA
   * lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md §6): the current
   * wall-clock slot source, used only to prove bean's tip is far behind wall-clock (a stale private
   * fork). {@code () -> Long.MIN_VALUE} (default) = unknown ⇒ the escape never arms.
   */
  private final java.util.function.LongSupplier wallClockSlot;

  // AR4-02: the receive-side maxBlockBodySize ceiling source. Defaults to 0 (unenforced) so tests
  // and unwired paths are unchanged; FullNodeMain sets it to the live BlockValidator's pparam.
  private volatile java.util.function.LongSupplier maxBlockBodySize = () -> 0;

  /** AR4-02: wire the live maxBlockBodySize source (0 ⇒ ceiling not enforced). */
  public void setMaxBlockBodySize(java.util.function.LongSupplier source) {
    this.maxBlockBodySize = source == null ? () -> 0 : source;
  }

  /**
   * CON12-2: the slot-aware receive-side ceiling. Defaults to the live tip's bound for every slot
   * (byte-identical to before); wired to the per-slot bound in force at the candidate block's slot
   * (like single-peer {@code NodeFollower}'s {@code maxBlockBodySizeAt}).
   */
  private volatile java.util.function.LongUnaryOperator maxBlockBodySizeForSlot =
      slot -> maxBlockBodySize.getAsLong();

  /** CON12-2: wire the slot-aware ceiling source ({@code null} ⇒ the live tip's bound). */
  public void setMaxBlockBodySizeForSlot(java.util.function.LongUnaryOperator source) {
    this.maxBlockBodySizeForSlot = source == null ? slot -> maxBlockBodySize.getAsLong() : source;
  }

  /**
   * RT2: a point and a factory of per-peer validators whose state is the Praos state at that point.
   * The boot seed is {@code (fallbackStart, validatorFactory)}; a live seed is the settled nonce
   * checkpoint the node last wrote, a stored settled block.
   */
  record ValidatorSeed(Point point, Supplier<PeerHeaderValidator> factory) {}

  /**
   * RT2: the live seed source, empty until wired. Without it every new peer's validator is folded
   * from the boot seed over the stored chain, so history retention could not prune past the boot
   * seed: once it did, the fold had no start and every peer that connected was banned (#78 SEED
   * GAP), and the node stopped following.
   */
  private volatile Supplier<Optional<ValidatorSeed>> liveValidatorSeed = Optional::empty;

  /**
   * RT2: seed new peers from {@code source} (the latest settled nonce checkpoint) when their anchor
   * is at or above it, as a restart would; older anchors keep the boot seed. {@code null} unwires.
   */
  public void setLiveValidatorSeed(Supplier<Optional<ValidatorSeed>> source) {
    this.liveValidatorSeed = source == null ? Optional::empty : source;
  }

  /** H1: seals the settled nonce checkpointer at shutdown; empty until wired. */
  private volatile java.util.function.LongFunction<Optional<StoredBlock>> nonceCheckpointSeal =
      ceiling -> Optional.empty();

  /** H1: wire the settled nonce checkpointer's shutdown seal ({@code null} unwires). */
  public void setNonceCheckpointSeal(java.util.function.LongFunction<Optional<StoredBlock>> seal) {
    this.nonceCheckpointSeal = seal == null ? ceiling -> Optional.empty() : seal;
  }

  /**
   * H1: seal the settled nonce checkpoint at the settled tip, but at no block above {@code
   * ceilingSlot} (no later η write), and return the block it names, or empty. Called once by the
   * shutdown hook ({@code ShutdownCheckpointAlignment}).
   */
  public Optional<StoredBlock> sealNonceCheckpoint(long ceilingSlot) {
    return nonceCheckpointSeal.apply(ceilingSlot);
  }

  /**
   * RT2: the slot history retention must not prune below: the slot of the seed a new peer is folded
   * from. {@code ImmutableDb.pruneBelow} keeps every segment whose last block is at or above the
   * horizon, so capping the horizon here keeps the seed block (a live seed) or the boot seed's
   * successor (an unstored snapshot point). {@code 0} without a seed (nothing may be pruned).
   */
  public long validatorSeedFloorSlot() {
    Optional<ValidatorSeed> live = usableLiveSeed();
    if (live.isPresent()) {
      return live.get().point().slotNo();
    }
    return fallbackStart == null || fallbackStart.isOrigin() ? 0L : fallbackStart.slotNo();
  }

  /** The live seed when it names a block this store holds. */
  private Optional<ValidatorSeed> usableLiveSeed() {
    Optional<ValidatorSeed> live;
    try {
      live = liveValidatorSeed.get();
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "[multipeer] live validator seed unavailable: " + e);
      return Optional.empty();
    }
    return live.filter(s -> s.point() != null && chainDb.get(s.point().hash()).isPresent());
  }

  /**
   * RT2: the seed to fold a new peer's validator from up to {@code anchorHash}: the live seed when
   * the anchor is that block or a stored block at or above it, else the boot seed. Package-visible
   * for tests.
   */
  ValidatorSeed seedFor(byte[] anchorHash) {
    return seedFor(anchorHash, usableLiveSeed());
  }

  /**
   * As {@link #seedFor(byte[])} with the live seed read once by the caller, so the seed a peer was
   * offered is the seed it is folded from even if the checkpointer advances meanwhile.
   */
  private ValidatorSeed seedFor(byte[] anchorHash, Optional<ValidatorSeed> live) {
    ValidatorSeed boot = new ValidatorSeed(fallbackStart, validatorFactory);
    if (live.isEmpty() || anchorHash.length == 0) {
      return boot;
    }
    ValidatorSeed seed = live.get();
    if (Arrays.equals(anchorHash, seed.point().hash())) {
      return seed;
    }
    Optional<StoredBlock> anchor = chainDb.get(anchorHash);
    Optional<StoredBlock> seedBlock = chainDb.get(seed.point().hash());
    return anchor.isPresent()
            && seedBlock.isPresent()
            && anchor.get().blockNo() >= seedBlock.get().blockNo()
        ? seed
        : boot;
  }

  // D-BSIZE: the per-block body-size judge (BlockValidator::judgeBlockBodySize). No-op until wired,
  // so tests and unwired paths are unchanged.
  private volatile BiConsumer<BlockView, Point> blockBodySizeJudge = (view, point) -> {};

  /** D-BSIZE: wire the judge every verified fork block passes through (null ⇒ none). */
  public void setBlockBodySizeJudge(BiConsumer<BlockView, Point> judge) {
    this.blockBodySizeJudge = judge == null ? (view, point) -> {} : judge;
  }

  /**
   * The Leios producer, for registering an announcing RB at HEADER time. An EB announcement rides
   * the ChainSync header this follower validates, but bean registered it only when the block was
   * later applied — measured 4-6 slots behind on magic-164, against a vote window of {@code
   * [announce+3, announce+7]}. Defaults to absent so unwired paths and tests are unchanged.
   */
  private volatile java.util.function.Supplier<com.zw3rk.bean.node.leios.LeiosProducerService>
      leiosAnnouncementSink = () -> null;

  /**
   * Gate for header-time announcement registration ({@code
   * -Dcardano.bean.leios.announce.fromHeader}). OFF by default: a header is validated but NOT yet
   * adopted, so this opens a voting context for an RB that may still lose a fork battle. The
   * protocol's {@code 3*L_hdr} equivocation window is the designed protection — voting cannot open
   * until announce+3 either way — but the change stays opt-in until the latency instrumentation
   * confirms the header really does arrive early enough to be worth it.
   */
  private static final boolean ANNOUNCE_FROM_HEADER =
      Boolean.getBoolean("cardano.bean.leios.announce.fromHeader");

  /** Wire the Leios producer so announcing RBs can register at header time. */
  public void setLeiosAnnouncementSink(
      java.util.function.Supplier<com.zw3rk.bean.node.leios.LeiosProducerService> source) {
    this.leiosAnnouncementSink = source == null ? () -> null : source;
  }

  /**
   * Fix 1 rollout mode ({@code -Dcardano.bean.follow.staleForkReanchor}). OFF (default) = never
   * re-anchor (byte-identical to today); MONITOR logs a would-re-anchor line; ENFORCE acts. Also
   * gated on {@link MultiPeerSelection#abandonsOwnForkAtEqualHeight} — armed only on the no-relay
   * multi-peer producer path (#171/#175), never a pure follower / relayed producer.
   */
  private final MultiPeerSelection.StaleForkReanchorMode staleForkReanchorMode;

  /**
   * Fix 1: how far behind wall-clock (in slots) bean's tip must be to prove a stale private fork. A
   * documented multiple ({@code 3×}) of the forge-side {@link
   * ForgeSyncGate#MAX_SLOTS_BEHIND_WALLCLOCK} (=90 ⇒ 270), chosen well ABOVE the worst-case healthy
   * inter-block gap on a low-density net (leios/magic-164: f=0.05, 1 s slots ⇒ up to ~180 s between
   * blocks, so a current head is legitimately ~180 slots behind wall-clock) yet far below a genuine
   * multi-minute freeze (the RCA wedge sat 997 slots behind). Larger than the forge-side value
   * because an adopt-side abandon discards bean's own higher chain — a strictly more consequential
   * action than a skipped forge — so it demands stronger evidence bean is genuinely stuck, not
   * merely mid-gap. This is the (b) gate of {@link MultiPeerSelection#staleForkReanchor}; (a)
   * strictly-higher-fork + (c) 45 s drought + (d) fresher-final-slot candidate are the conjunctive
   * companions that make it #175-safe.
   */
  static final long STALE_FORK_MAX_SLOTS_BEHIND_WALLCLOCK =
      3 * ForgeSyncGate.MAX_SLOTS_BEHIND_WALLCLOCK;

  /**
   * Fix 1: the last wall-clock at which the stale-fork re-anchor fired (logged in MONITOR, acted in
   * ENFORCE). Throttles the greppable line + the enforce attempt to once per drought window, so a
   * MONITOR firing (which never resets the drought) cannot spam every 200 ms selection tick, and a
   * failing ENFORCE fetch cannot thrash. Guarded by {@code selectionMonitor} (touched only inside
   * {@code selectAndMaybeSwitch}).
   */
  private long lastStaleForkReanchorFireMillis;

  /** The per-connection role a branch block that fails at adoption is counted under. */
  static final String BRANCH_ADOPT_ROLE = "branch-adopt";

  /** Bound on {@link #refusedAtAdopt}: a peer can offer any number of distinct refused blocks. */
  private static final int MAX_REFUSED_AT_ADOPT = 4096;

  /**
   * How long a block that failed at adoption stays refused. Bean cannot tell a verdict on the block
   * from a transient fault by the exception type (the sinks throw the same kinds for both), so the
   * memory expires: a permanently invalid block costs one fetch and apply per peer per lifetime,
   * and a transient fault costs at most one lifetime. The same order as the Leios park fallback
   * window and many times the reconnect backoff. Not a system property.
   */
  static final long REFUSED_AT_ADOPT_TTL_MILLIS = 120_000L;

  /** A block refused at adoption: its slot and when it was recorded. */
  private record Refusal(long slot, long recordedAtMillis) {}

  /**
   * R5-S2-15: a refused-block map key wrapping the raw 32-byte header hash — value-compared via
   * {@link Arrays#equals} / {@link Arrays#hashCode}, so lookups never pay for {@code
   * HEX.formatHex}.
   */
  private record HashKey(byte[] bytes) {
    HashKey {
      bytes = bytes.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof HashKey k && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }
  }

  /**
   * Blocks whose sink apply failed at adoption (header hash), oldest first and bounded. A candidate
   * that still carries one is not fetched or applied again until the entry is older than {@link
   * #REFUSED_AT_ADOPT_TTL_MILLIS}. In memory only: a restart forgets it. Guarded by {@code
   * selectionMonitor}.
   */
  private final java.util.LinkedHashMap<HashKey, Refusal> refusedAtAdopt =
      new java.util.LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<HashKey, Refusal> eldest) {
          return size() > MAX_REFUSED_AT_ADOPT;
        }
      };

  /** Clock for {@link #refusedAtAdopt} expiry; package-private so a test can drive it. */
  volatile java.util.function.LongSupplier refusedAtAdoptClock =
      MultiPeerFollower::watchdogNowMillis;

  /** The number of blocks currently remembered as refused at adoption (for tests). */
  int refusedAtAdoptCount() {
    synchronized (selectionMonitor) {
      return refusedAtAdopt.size();
    }
  }

  /**
   * #23 liveness watch: a read-only view of the current mempool depth (tx count) — the "is the node
   * busy?" signal the liveness watchdog keys on. Reads the mempool's existing {@code size()} getter
   * (never mutates it). Defaults to {@code () -> 0} (never busy ⇒ the liveness watchdog can never
   * fire) for a follow that wires no mempool — so the watchdog is inert unless deliberately wired,
   * the conservative default.
   */
  private final IntSupplier mempoolDepth;

  /**
   * #23 liveness watch: the shared, reversible tx-diffusion shed switch — engaged by {@link
   * #livenessTick} when a self-inflicted stall fires, read by every per-peer {@code
   * MempoolTxProvider}. Null ⇒ this follow never sheds (the liveness watchdog still alarms +
   * gauges, but takes no shed action). The same instance is wired into the diffusion factory so the
   * follow loop's engage/release is what the providers observe.
   */
  private final LivenessShedController livenessShed;

  /**
   * Partition watch: the last <b>network-delivered</b> adoption — wall-clock millis plus the
   * adopted tip block number at that instant, published together as one immutable pair (never
   * torn). Stamped ONLY when {@link #selectAndMaybeSwitch} commits a SWITCHED outcome (a
   * peer-fetched branch — the sole path by which network blocks reach our chain); a self-forged
   * {@code ChainDb.addBlock} append never stamps it. That separation is the whole fix for the
   * self-forge blind spot: the tip-FREEZE watchdogs run on the delivery-keyed {@link
   * #stallProgressVersion} (before the delivery baseline, on {@code tipVersion} — a partitioned
   * producer with no baseline yet still resets on its own forges, exactly as before), while the
   * adopt-stuck alarm and the #23 liveness shed keep {@code tipVersion} by contract. The follow
   * loop reads this stamp to judge the network-delivery DROUGHT independently of tip movement (see
   * the partition-watch block in {@link #follow}).
   *
   * <p>{@code appendsAtStamp} is {@link ChainDb#appendCount()} when the stamp was taken, so bean's
   * own forges since then are counted directly ({@link #selfForgedSince}) instead of as tip height
   * minus {@code tipBlockNo}. The height difference was wrong when the tip was read between an
   * adoption's commit and its stamp (E53: the network's own block counted as a self-forge).
   */
  public record NetworkDeliveryStamp(long atMillis, long tipBlockNo, long appendsAtStamp) {}

  /**
   * Null until the follow loop bases the drought observation (or the first SWITCHED stamps it).
   * Written by selectAndMaybeSwitch (selection ticker / peer threads, under {@code
   * selectionMonitor}) and by the follow loop (re-base / fire); races are benign — every write
   * restarts the drought window, and a volatile single reference keeps the pair torn-free.
   */
  private volatile NetworkDeliveryStamp lastNetworkDelivery;

  /** The current network-delivery stamp (null ⇒ not yet based/stamped). */
  @Override
  public NetworkDeliveryStamp lastNetworkDeliveryStamp() {
    return lastNetworkDelivery;
  }

  /**
   * The PROBLEM-1 delivery baseline for the forge-side drought gates ({@link
   * ForgeSyncGate.DeliveryDroughtView#deliveryBaselineSeen}): whether ≥1 genuine network delivery
   * was observed since process start.
   */
  @Override
  public boolean deliveryBaselineSeen() {
    return networkDeliveryBaselineSeen();
  }

  /**
   * F1: the forge-side no-delivery veto's clock — the delivery-anchored stamp (reset ONLY on a
   * genuine network delivery), NOT the partition watch's rebased working stamp ({@link
   * #lastNetworkDeliveryStamp}, re-armed on every fire/reconnect). Reading the veto from the
   * working stamp re-arms its clock faster than the window and the veto never trips.
   */
  @Override
  public NetworkDeliveryStamp vetoDeliveryAnchor() {
    return vetoDeliveryAnchor;
  }

  /**
   * Forge-on-partition guard (b): the progress version the tip-FREEZE watchdogs run on. Once a
   * delivery baseline exists it is the delivery epoch — which advances ONLY on a genuine
   * peer-fetched adoption — so our own solo forges stop resetting the stall clock (the de-masked
   * "self-forges were masking the stall watchdogs' tip-advance reset"). Before the first delivery
   * (genesis, bootstrapping, a single-producer devnet) it is the tip version — byte-identical to
   * today's behaviour, so a solo forger never trips its own stall watchdogs.
   *
   * @param baselineSeen whether ≥1 genuine network delivery was observed ({@link
   *     #networkDeliveryBaselineSeen})
   * @param deliveryEpoch the current {@link #networkDeliveryEpoch} value
   * @param tipVersion the current adopted-tip version ({@code ChainDb.tipVersion()})
   */
  public static long stallProgressVersion(
      boolean baselineSeen, long deliveryEpoch, long tipVersion) {
    return baselineSeen ? deliveryEpoch : tipVersion;
  }

  /**
   * F5: the generic (#69) watchdog's progress input — the TIP version, deliberately NOT the
   * delivery-keyed {@link #stallProgressVersion}. #69 escalates to the blunt {@code
   * forceReconnectAll}, which is only safe when the node makes no progress at all; a self-forge IS
   * progress for this gate (it keeps the diffusion duplexes warm and may still land), so it must
   * reset the window — otherwise every forging partition storm-reconnects once per window (d2: ~24
   * over 65 min). The evidence-gated fast paths (#177 peer-ahead, #28 delivery-drought) and the
   * partition watch stay delivery-keyed: the partition class is theirs. A named seam (not a bare
   * {@code tipVersion} at the call site) so the decision is pinned by {@code
   * Regression_partition_self_forge_watchdog_blindness} and a future re-keying must touch — and
   * re-justify — this line.
   *
   * @param tipVersion the current adopted-tip version ({@code ChainDb.tipVersion()})
   */
  static long genericWatchdogProgress(long tipVersion) {
    return tipVersion;
  }

  /**
   * A stamp taken now: wall-clock {@code atMillis}, tip height and the store's append count.
   *
   * <p>The append count is read lock-free after the caller read the tip, so a forge append that
   * lands in between is folded into the baseline: {@link #selfForgedSince} then undercounts by at
   * most that one block (the window is the few instructions between the two reads, and forges are
   * at least a slot apart). The error only ever delays a veto or a reconnect, never adds one.
   */
  private NetworkDeliveryStamp stampAt(long atMillis, long tipBlockNo) {
    return new NetworkDeliveryStamp(atMillis, tipBlockNo, chainDb.appendCount());
  }

  /**
   * Blocks bean appended itself since {@code since}: {@link ChainDb#appendCount()} minus the
   * stamp's. Network blocks reach the chain through fork switches, which never count, so a tip read
   * mid-adoption cannot inflate it.
   */
  @Override
  public long selfForgedSince(NetworkDeliveryStamp since) {
    return Math.max(0L, chainDb.appendCount() - since.appendsAtStamp());
  }

  /**
   * E53: what the validated peer chains show about the drought since {@code since} ({@link
   * ForgeSyncGate#classifyDrought}). Scans the registry and looks each tip up in the chain store,
   * so callers ask only after the cheap drought bar has already passed. An unknown stamp height (no
   * block there any more) sets no slot floor.
   */
  @Override
  public ForgeSyncGate.ForkEvidence forkEvidenceSince(NetworkDeliveryStamp since) {
    long afterSlot =
        since.tipBlockNo() < 0
            ? Long.MIN_VALUE
            : chainDb
                .atNumberHeader(since.tipBlockNo())
                .map(com.zw3rk.bean.storage.ImmutableDb.StoredHeader::slotNo)
                .orElse(Long.MIN_VALUE);
    return ForgeSyncGate.classifyDrought(
        peerChains(afterSlot), chainDb::contains, since.tipBlockNo(), afterSlot);
  }

  /**
   * Every peer's validated candidate tip with its hash and the number of its headers after {@code
   * afterSlot}, each read under its fragment's monitor so the three agree, and whether the peer is
   * one of our own relays ({@link MultiPeerConfig#ownRelays}).
   */
  List<ForgeSyncGate.PeerChain> peerChains(long afterSlot) {
    List<ForgeSyncGate.PeerChain> out = new ArrayList<>();
    Set<String> ownRelays = this.ownRelays.get();
    for (String peer : registry.candidateTips().keySet()) {
      CandidateFragment fragment = registry.fragment(peer).orElse(null);
      if (fragment == null) {
        continue;
      }
      synchronized (fragment) {
        Optional<SelectView> view = fragment.tip();
        Optional<byte[]> hash = fragment.tipHash();
        if (view.isEmpty() || hash.isEmpty()) {
          continue;
        }
        List<com.zw3rk.bean.network.protocols.chainsync.BlockHeader> headers = fragment.headers();
        int after = 0;
        for (int i = headers.size() - 1; i >= 0 && headers.get(i).slot() > afterSlot; i--) {
          after++;
        }
        out.add(
            new ForgeSyncGate.PeerChain(
                new ForgeSyncGate.BestCandidateTip(view.get(), hash.get()),
                after,
                ownRelays.contains(peer)));
      }
    }
    return out;
  }

  /**
   * The evidence the last PARTITION fire judged on ({@code null} before the first fire). Written by
   * the follow loop; read by tests and diagnostics.
   */
  private volatile ForgeSyncGate.ForkEvidence lastPartitionEvidence;

  /** Test seam: the partition-veto anchor (the delivery-anchored drought clock), or null. */
  NetworkDeliveryStamp vetoDeliveryAnchorForTest() {
    return vetoDeliveryAnchor;
  }

  /** Test seam: the evidence of the last PARTITION fire, or {@code null}. */
  ForgeSyncGate.ForkEvidence lastPartitionEvidence() {
    return lastPartitionEvidence;
  }

  /**
   * The net's active-slot density (blocks/second, {@code f × 1/slotLen}), the same value the
   * partition watch uses — surfaced so the producer's AHEAD-on-a-private-fork veto ({@link
   * ForgeSyncGate#aheadOnPrivateFork}) reads one source of truth. {@code 0.0} ⇒ density unknown ⇒
   * the veto (like the watch) fails open.
   */
  double activeSlotsPerSecond() {
    return activeSlotsPerSecond;
  }

  /**
   * Adopt-stuck watch: the result of the last adopt ATTEMPT that did not switch — a fetch/verify
   * failure ({@code CANNOT_FETCH}), a correctly-rejected {@code >k} deep fork ({@code
   * REJECTED_TOO_DEEP}), or a branch the enforcing ledger gate held as unjudgeable ({@code
   * HELD_UNJUDGED}) or refused ({@code REJECTED_INVALID}), C5. Written by {@link
   * #selectAndMaybeSwitch} under {@code selectionMonitor}; cleared to {@code null} on any SWITCHED
   * adoption (so a success immediately marks "not failing"). A benign {@code KEPT} (the candidate
   * did not out-score us) is deliberately NOT recorded, so it can never clobber a recent real
   * failure. Read by the follow loop's adopt-stuck tick. Volatile single reference ⇒ never torn.
   */
  record AdoptOutcomeStamp(
      long atMillis, ChainSelection.Outcome outcome, long ourTipBlockNo, String peer) {}

  private volatile AdoptOutcomeStamp lastAdoptStuckOutcome;

  /** Test seam: the last non-adopting adopt outcome (null ⇒ none since the last SWITCHED). */
  AdoptOutcomeStamp lastAdoptStuckOutcome() {
    return lastAdoptStuckOutcome;
  }

  /**
   * Adopt-stuck watch: the published adopt-stuck state — the queryable gauge external monitoring
   * reads (mirrors {@link #lastNetworkDeliveryStamp()} for the partition class). Tri-state via
   * {@code stuck}: {@code null} = never evaluated as stuck; {@code stuck=true} = the adopt-stuck
   * alarm is currently firing (peers ahead, we cannot adopt); {@code stuck=false} = a prior stuck
   * cleared (recovered / caught up). Includes the frozen tip, the best peer height, how long we
   * have been stuck, and the last adopt outcome so an operator sees WHAT is wrong at a glance.
   */
  record AdoptStuckState(
      boolean stuck,
      long atMillis,
      long ourTipBlockNo,
      long bestPeerBlockNo,
      long stuckMillis,
      ChainSelection.Outcome lastOutcome,
      String peer) {}

  private volatile AdoptStuckState adoptStuckState;

  /** The current published adopt-stuck gauge (null ⇒ never evaluated as stuck). */
  AdoptStuckState adoptStuckState() {
    return adoptStuckState;
  }

  /**
   * #23 the published <b>liveness</b> state — the queryable gauge external monitoring reads
   * (mirrors {@link #adoptStuckState()} for the adopt-stuck class). {@code null} = never evaluated
   * as stalled; {@code stalled=true} = the liveness alarm is currently firing (tip frozen while the
   * node is busy diffusing) and tx-diffusion is being shed; {@code stalled=false} = a prior stall
   * cleared (the tip advanced or the mempool drained) and diffusion resumed. Carries the frozen tip
   * version, the mempool depth, how long we have been stalled, and whether the shed is engaged, so
   * an operator sees WHAT is wrong at a glance.
   */
  record LivenessState(
      boolean stalled,
      boolean shedding,
      long atMillis,
      long tipVersion,
      int mempoolDepth,
      long stalledMillis) {}

  private volatile LivenessState livenessState;

  /** The current published liveness gauge (null ⇒ never evaluated as stalled). */
  LivenessState livenessState() {
    return livenessState;
  }

  /**
   * #28 (Track B) the published <b>delivery-drought</b> state — the queryable gauge external
   * monitoring reads (mirrors {@link #livenessState()} for the liveness class). {@code null} =
   * never evaluated; {@code droughty=true} = the follow is in a delivery-drought-while-busy state
   * (adopted tip frozen, node busy, no peer ahead by height) with fresh spare peers reachable, and
   * a re-diversifying top-up has been requested; {@code droughty=false} = a prior drought cleared
   * (recovered / connected to the spares / caught up). Carries the frozen tip version, how many
   * peers were connected, and how many fresh spares were reachable, so an operator sees whether the
   * follow collapsed toward a thin bearer set while diversity still existed to reach for.
   */
  record DeliveryDroughtState(
      boolean droughty, long atMillis, long tipVersion, int connectedPeers, int sparePeers) {}

  private volatile DeliveryDroughtState deliveryDroughtState;

  /** The current published delivery-drought gauge (null ⇒ never evaluated). */
  DeliveryDroughtState deliveryDroughtState() {
    return deliveryDroughtState;
  }

  /**
   * #23 liveness watch: the adopted tip version the shed was engaged against — the FROZEN tip at
   * fire time. The follow loop releases the shed once the live tip version differs from this (the
   * tip advanced ⇒ consensus recovered). Loop-thread-only (written/read only in {@link
   * #livenessTick}), so a plain field is safe.
   */
  private long livenessShedTipVersion = Long.MIN_VALUE;

  /**
   * BEAN-ADR-20260817-07: the previous tick's RAW peer-ahead sample as seen by the #23 gate. The
   * corroboration gate must consume the peer-ahead signal FILTERED the way {@link
   * #peerAheadPersisted} filters it for #177 (FOLLOW-4) — a lead that has held for at least one
   * full {@code HEALTH_TICK_MILLIS} — because a lead does appear at the close of an ordinary block
   * gap (the header arrived, adoption has not caught up: ~0.1-1 s) and that transient is not
   * evidence of anything. Loop-thread-only (written/read only in {@link #livenessTick}), so a plain
   * field is safe.
   */
  private boolean prevLivenessPeerAhead;

  /**
   * Partition forge-veto — the <b>delivery-anchored</b> drought clock (distinct from {@link
   * #lastNetworkDelivery}, which the reconnect cadence <em>rebases on every fire</em>). This anchor
   * is reset <b>only</b> on a genuine network delivery (a {@code networkDeliveryEpoch} bump) or
   * when a delivery baseline is first established — <b>never</b> by a partition-watch fire or the
   * other stall watchdogs. That separation is the whole PROBLEM-2 fix: the reconnect window is
   * rebased on each fire (so on a self-curing net a single episode yields at most one bar-crossing
   * and, at the default confirm bar, {@code confirmed} was never set — see {@link
   * #resolvePartitionConfirmFires} and the follow loop's veto-publish), whereas this clock keeps
   * growing across fires so the veto's "is the drought still past the bar?" signal is re-evaluated
   * every tick and stays armed for the <em>whole ongoing partition</em> (first-suspicion → the
   * curing delivery), not just the fire tick. Null until the first genuine delivery establishes the
   * baseline.
   */
  private volatile NetworkDeliveryStamp vetoDeliveryAnchor;

  /**
   * F3: whether the current {@link #vetoDeliveryAnchor} drought has seen strong evidence ({@link
   * ForgeSyncGate.DroughtEvidence#strong()}). Held until the delivery epoch changes. Follow-loop
   * local.
   */
  private boolean vetoAnchorStrongEvidence;

  /**
   * F3: the anchor's held evidence after this tick: once strong, strong until a new network
   * delivery resets it (the caller clears it on a delivery-epoch change). Pure.
   */
  static boolean holdStrongEvidence(boolean held, ForgeSyncGate.ForkEvidence now) {
    return held || now.kind().strong();
  }

  /**
   * Partition forge-veto baseline (PROBLEM-1 fix): has at least ONE genuine network delivery been
   * observed since process start? Before any delivery — cold-boot initial catch-up — {@code
   * lastNetworkDelivery} is unset so the drought would look infinite and spuriously "confirm" a
   * partition while the node is merely catching up (the live cold-boot false fire). A confirmed
   * partition means "we WERE delivering, then it stopped"; with no baseline there is nothing to
   * have stopped, so the veto must never arm. {@code networkDeliveryEpoch} starts at 0 and
   * increments only on a SWITCHED (peer-fetched) adoption, so {@code > 0} is exactly "≥1 delivery
   * seen".
   */
  boolean networkDeliveryBaselineSeen() {
    return networkDeliveryEpoch.get() > 0;
  }

  /**
   * Partition forge-veto: a monotonic counter bumped on every <b>genuine network delivery</b> — a
   * {@code selectAndMaybeSwitch} SWITCHED adoption of peer-fetched blocks (the ONE site at ~L3051,
   * next to the {@link #lastNetworkDelivery} stamp; a self-forged {@code ChainDb.addBlock} append
   * never touches it). The follow loop watches it so the partition-confirmation streak clears the
   * instant delivery resumes, keeping that streak counter follow-loop-local (race-free) while the
   * only cross-thread input is this epoch.
   */
  private final AtomicLong networkDeliveryEpoch = new AtomicLong(0);

  /**
   * Partition forge-veto signal (torn-free snapshot in one volatile reference): whether a network
   * partition is CONFIRMED, plus the drought seconds + solo-forge count at the confirming fire (for
   * the veto log). Written by the follow loop (single writer), read off the forge thread by the
   * producer's forge gate via {@link #isNetworkPartitionConfirmed()} / {@link #partitionState()}.
   */
  public record PartitionState(boolean confirmed, long droughtSeconds, long soloBlocks) {
    /**
     * No partition: the default before the follow loop observes any drought, and after recovery.
     */
    public static final PartitionState HEALTHY = new PartitionState(false, 0L, 0L);
  }

  /**
   * The <b>default</b> partition-veto confirmation bar (in consecutive partition-watch fires). Each
   * fire ran a {@link #forceReconnectAll()} that FAILED to restore delivery (the delivery epoch did
   * not bump); fire 1 is first-suspicion (a reconnect was merely attempted), so the default veto
   * waits for fire {@code 2} — a persistent partition that already survived one failed reconnect.
   * This is deliberately <b>stricter than the watchdog's reconnect bar</b> (which acts on the first
   * fire): a false reconnect is cheap, but a false FORGE veto misses a legitimate block, so the
   * veto bar is higher. Tunable per net via {@link #PARTITION_CONFIRM_FIRES_PROP} (leios sets 1 to
   * match its short ~280–380 s episodes, where every episode ends in a rollback reorg anyway and a
   * false first-fire self-clears on the next delivery).
   */
  static final int PARTITION_CONFIRM_FIRES_DEFAULT = 2;

  /** {@code -Dcardano.bean.forge.partitionVetoConfirmFires} — the confirm-fires bar (default 2). */
  static final String PARTITION_CONFIRM_FIRES_PROP = "cardano.bean.forge.partitionVetoConfirmFires";

  /**
   * F2: phase-2c (crossing rejoin) rollout mode — {@code -Dcardano.bean.follow.crossingRejoin}
   * ({@code off|monitor|enforce}, default OFF). Read once at construction (immutable thereafter),
   * like {@link #PARTITION_CONFIRM_FIRES_PROP}. OFF is byte-identical to the pre-2c abandon path.
   */
  static final String CROSSING_REJOIN_MODE_PROP = "cardano.bean.follow.crossingRejoin";

  private final MultiPeerSelection.CrossingRejoinMode crossingRejoinMode =
      MultiPeerSelection.CrossingRejoinMode.parse(System.getProperty(CROSSING_REJOIN_MODE_PROP));

  /**
   * F2 MONITOR throttle: the last reported would-be rejoin target (peer + height), so the soak line
   * logs once per NEW decision instead of every selection tick while a crossing persists. Written
   * only under {@code selectionMonitor} (the selection call sites hold it).
   */
  private String lastCrossingMonitorPeer;

  private long lastCrossingMonitorHeight = Long.MIN_VALUE;

  /**
   * Resolve the confirm-fires bar from raw property text: a valid int {@code ≥1} is used; anything
   * else (unset / blank / non-numeric / {@code <1}) falls back to the safe {@link
   * #PARTITION_CONFIRM_FIRES_DEFAULT}. Pure, so the validation is unit-testable.
   */
  static int resolvePartitionConfirmFires(String raw) {
    if (raw == null || raw.isBlank()) {
      return PARTITION_CONFIRM_FIRES_DEFAULT;
    }
    try {
      int v = Integer.parseInt(raw.trim());
      return v >= 1 ? v : PARTITION_CONFIRM_FIRES_DEFAULT; // validate ≥1; else the safe default
    } catch (NumberFormatException e) {
      return PARTITION_CONFIRM_FIRES_DEFAULT;
    }
  }

  /**
   * The effective confirm-fires bar for this follower, resolved once from {@link
   * #PARTITION_CONFIRM_FIRES_PROP} at construction (immutable thereafter).
   */
  private final int partitionConfirmFires =
      resolvePartitionConfirmFires(System.getProperty(PARTITION_CONFIRM_FIRES_PROP));

  /**
   * Pure confirmation predicate — a partition is CONFIRMED once the drought has persisted through
   * {@code confirmFires} or more partition-watch fires (i.e. ≥{@code confirmFires−1} failed
   * reconnect-alls). Extracted so the bar is unit-testable without the follow loop.
   */
  static boolean networkPartitionConfirmed(int consecutiveFires, int confirmFires) {
    return consecutiveFires >= confirmFires;
  }

  /**
   * Partition forge-veto <b>arming</b> predicate (the pure PROBLEM-1/PROBLEM-2 decision, extracted
   * so it is unit-testable without the follow loop). The veto is armed for a leader slot iff ALL
   * of:
   *
   * <ul>
   *   <li><b>a baseline delivery was seen</b> ({@code baselineSeen}) — never arm during cold-boot
   *       catch-up before the first genuine network delivery (PROBLEM 1: no baseline ⇒ HEALTHY);
   *   <li><b>the drought is CURRENTLY past the e⁻⁷ bar</b> ({@code droughtPastBar}, from the
   *       <em>delivery-anchored</em> clock that keeps growing across reconnect fires) — so the arm
   *       tracks the ongoing partition every tick and lifts the instant a delivery lands; and
   *   <li><b>the drought has persisted through ≥ {@code confirmFires} partition-watch fires</b>
   *       ({@link #networkPartitionConfirmed}) — {@code confirmFires=1} arms on the FIRST
   *       bar-crossing (during the drought, without waiting for a reconnect to fail); higher values
   *       are more conservative.
   * </ul>
   *
   * <p>This is the moment the reconnect watchdog first escalates: with {@code confirmFires=1} the
   * reconnect and the veto arm together, and the arm holds for the whole first-suspicion→delivery
   * window (the doomed solo forges that outlive a self-curing episode are exactly this window).
   */
  static boolean partitionVetoArmed(
      boolean baselineSeen, boolean droughtPastBar, int consecutiveFires, int confirmFires) {
    return baselineSeen
        && droughtPastBar
        && networkPartitionConfirmed(consecutiveFires, confirmFires);
  }

  /**
   * Partition forge-veto predicate (the producer's queryable gate input): is a network partition
   * CONFIRMED — a baseline-established delivery drought still past the e⁻⁷ bar that has persisted
   * through ≥ {@code confirmFires} partition-watch fires? Read off the forge thread. False on every
   * non-partition path by construction: <b>no delivery baseline yet (cold-boot catch-up — PROBLEM
   * 1)</b>, density unconfigured ({@code activeSlotsPerSecond ≤ 0}), no self-forge in the drought,
   * a sole/majority-producer devnet (the self-calibrating share estimate keeps the network
   * expectation ≈ 0), a healthy delivering net (a genuine delivery lifts it the same tick), the
   * single-peer follow path (no MultiPeerFollower), and before the confirm bar (first-suspicion at
   * {@code confirmFires > 1}) — see {@link #partitionVetoArmed}, {@link #networkPartitionSuspected}
   * and {@link #networkPartitionConfirmed}.
   */
  public boolean isNetworkPartitionConfirmed() {
    return partitionState.confirmed();
  }

  /** Torn-free partition evidence (confirmed flag + drought seconds + solo-forge count). */
  public PartitionState partitionState() {
    return partitionState;
  }

  /**
   * The current partition signal, published by the follow loop. Volatile single reference keeps the
   * {@link PartitionState} torn-free; the follow loop is the only writer.
   */
  private volatile PartitionState partitionState = PartitionState.HEALTHY;

  // The last wall-clock at which the periodic tip-delivery p50/p95 summary was logged (single
  // reconcile-loop thread only, like lastQuiescentShadowLogMillis — no cross-thread sharing).
  private long lastTipLagLogMillis;

  // #64: the canonical per-peer quality metric the FLAG/ENFORCE governor ranks by — bean's REAL
  // signal, replacing the freshness/RTT/recency proxy. Fed from the live follow events: an ADOPT
  // marks the winning peer served (upstreamyness) + fetched (its run's block count,
  // fetchynessBlocks);
  // a fast-evict marks the dropped peer a failure. MutablePeerMetrics is already concurrent
  // (ConcurrentHashMap-backed), so the peer threads + reconcile loop update it without extra
  // locking.
  // Keyed by ShadowGovernor.addressFor(peerString) — the same content-addressed identity the
  // governor's forward map uses — so the metric overload resolves the governor's addresses
  // directly.
  private final MutablePeerMetrics peerMetrics = new MutablePeerMetrics();
  private final ConcurrentHashMap<String, Integer> consecutiveCannotFetch =
      new ConcurrentHashMap<>();

  /**
   * The fetch-failure kind of the last body-fetch attempt the reorg executor ran (set by {@link
   * #branchBuilderFor} on every failed attempt, read by {@link #selectAndMaybeSwitchUnguarded}
   * right after the attempt, under {@code selectionMonitor} both ways — so no race). Distinguishes
   * a server-side SHORT batch (the peer answered {@code MsgNoBlocks} for headers it advertised — a
   * stale/tip-flap advertisement) from a TIMEOUT (slow peer, budget expiry), a SINGLE_FLIGHT skip
   * (a prior read still live on the session), and a VERIFY_FAIL (a body that failed its check — the
   * connection is already ended by {@link #checkOnFetchTask}). Only SHORT feeds the
   * stale-advertisement re-handshake: a reconnect re-intersects onto the peer's CURRENT chain,
   * which the peer holds by construction.
   */
  enum FetchFailureKind {
    SINGLE_FLIGHT,
    TIMEOUT,
    SHORT,
    VERIFY_FAIL
  }

  /**
   * The last failed body-fetch attempt: which peer's session ran it, that session object, the
   * candidate tip it tried to fetch, and how the fetch failed. Written by {@link #branchBuilderFor}
   * before it returns empty; consumed once by the selection pass that ran it. The session identity
   * lets the re-handshake close exactly the session that served the stale advertisement — never a
   * fresh session a reconnect has since opened.
   */
  private record FetchFailureMark(
      String peer, PeerSession session, String tipHashHex, FetchFailureKind kind) {}

  /** The failure mark of the latest failed fetch attempt (see {@link FetchFailureMark}). */
  private volatile FetchFailureMark lastFetchFailure;

  /**
   * Per-peer stale SHORT-fetch streak: consecutive {@link FetchFailureKind#SHORT} attempts against
   * the IDENTICAL (session, fragment, candidate tip). Reset whenever the candidate tip changes, a
   * different failure kind occurs, an adoption succeeds, or the session/fragment is replaced.
   * Guarded by {@code selectionMonitor} on the write path (the selection pass); a {@link
   * ConcurrentHashMap} so tests can read it without the monitor.
   */
  private record StaleShortStreak(
      PeerSession session, CandidateFragment fragment, String tipHashHex, int consecutive) {}

  private final ConcurrentHashMap<String, StaleShortStreak> staleShortFetch =
      new ConcurrentHashMap<>();

  /**
   * How many consecutive SHORT-fetch failures on the IDENTICAL (peer session, candidate tip) force
   * a targeted re-handshake of that peer (drop its stale fragment, close its session so {@code
   * runPeer} reconnects with backoff and re-intersects). At the 200 ms selection cadence this is ~1
   * s of identical stale retries — long enough for a transient header-before-body race to resolve
   * on its own, short enough that a 1-block reorg wedge (which every height-gated watchdog is blind
   * to) recovers in seconds instead of wedging. Bounded: the reconnect pays the usual {@code
   * reconnectBackoffMillis}, and nothing is ever banned on this path.
   */
  static final int STALE_SHORT_REHANDSHAKE_AFTER = 5;

  /** Consecutive SHORT-fetch streak for {@code peer} (0 when none). Test seam. */
  int staleShortStreak(String peer) {
    StaleShortStreak streak = staleShortFetch.get(peer);
    return streak == null ? 0 : streak.consecutive();
  }

  // #59/#64: the current big-ledger backbone (top-90%-stake pools' relays) the FLAG/ENFORCE trim
  // must NEVER shed — they are the fast-propagating core a forged block must reach. Supplied by the
  // node wiring (FullNodeMain caches the per-cycle GovernorPeers.bigLedger()); folded into the
  // governor's protected localRoots in governorAct. Final holder wired at construction, default
  // empty (no protection beyond the configured roots). Irrelevant on the OFF/SHADOW path (no trim).
  private final Supplier<Set<String>> bigLedgerView;

  // #64 warm/hot split (Stage 2, --warm-pool). OFF (default): every connected peer is hot
  // (consumes)
  // → the flat connect-all follow is byte-identical, and `hotFlags` stay true. ON: the follow loop
  // oversamples the ledger-peer set and promotes only the best `hotTarget` connected peers to HOT;
  // the rest hold their session WARM (diffusing our chain, not consuming theirs). Set once by the
  // node wiring at construction (MultiPeerConfig).
  private final boolean warmPool;
  private final int hotTarget; // the hot ceiling when warmPool (≈ ledgerPeers)

  // Per-peer hot flag, parallel to the follow loop's local `wanted` map: a peer's runPeer thread
  // reads it (h::get) to gate the consume loop. Created true (hot) so the OFF path consumes every
  // connected peer; the warm-pool recompute flips the surplus to warm. Touched by the single
  // reconcile-loop thread (create/apply) + read by the peer threads ⇒ ConcurrentHashMap.
  private final Map<String, AtomicBoolean> hotFlags = new ConcurrentHashMap<>();

  // #64 scout rotation cursor: the warm→hot round-robin index. Touched ONLY by the single reconcile
  // loop (recomputeHotSet), so a plain long is safe — never shared across threads.
  private long scoutCursor;

  /**
   * A peer validator's (epoch, η, projected next η + whether that projection is frozen), captured
   * in the peer's own thread for safe cross-thread publish. {@code nextNonceFrozen} travels with
   * the nonces because it is a property of the <em>validator's own fold</em> at capture time (#201)
   * — recomputing it at the publish site would read a tip that has since moved.
   */
  private record EpochNonceSnapshot(
      long epoch, byte[] nonce, byte[] nextNonce, boolean nextNonceFrozen) {
    EpochNonceSnapshot {
      nonce = nonce.clone();
      nextNonce = nextNonce.clone();
    }
  }

  /**
   * One step of the pipelined ChainSync consume: top the in-flight window up to the pipeline depth
   * (bounded by the peer's announced tip distance), issue exactly those extra {@code
   * sendRequestNext} calls, then block for one reply. An {@code AwaitReply} is intermediate — its
   * request stays in flight (the tip await); any final reply frees one slot and, if a RollForward,
   * refreshes the peer tip. Returns the reply for {@code handle()}.
   *
   * <p>Package-private + pure w.r.t. the injected {@code session} and {@code pipe}, so the window
   * behaviour is unit-testable without a network ({@code
   * Regression_forge_on_fork_pipelined_chainsync}).
   *
   * @param received the caller's highest adopted header block number, or {@code Long.MIN_VALUE}
   *     when no header has been adopted yet (⇒ assume a backlog and fill the window)
   */
  static ChainSyncMessage pipelinedReceive(
      PeerSession session, ChainSyncPipeline pipe, long received) {
    return PipelinedFollow.receive(session, pipe, received);
  }

  /**
   * Convenience constructor wiring the follower with {@link MultiPeerConfig#defaults()} — every
   * config value at its documented default, byte-identical to constructing the follower and calling
   * none of the (retired) setters. Used by the follow tests that wire nothing beyond the
   * constructor arguments.
   *
   * @param validatorFactory builds a fresh per-peer {@link PeerHeaderValidator} (each peer evolves
   *     its own nonce/opcert state along its candidate chain — see that class).
   * @param fallbackStart where to begin when our chain store is empty — the snapshot point (the
   *     validators are seeded at the snapshot epoch, so following must begin there, not at origin).
   */
  public MultiPeerFollower(
      ChainDb chainDb,
      ReorgCoordinator coordinator,
      MultiPeerSelection selection,
      Supplier<PeerHeaderValidator> validatorFactory,
      int maxPeers,
      PeerSessionFactory factory,
      Point fallbackStart,
      long reconnectBackoffMillis) {
    this(
        chainDb,
        coordinator,
        selection,
        validatorFactory,
        maxPeers,
        factory,
        fallbackStart,
        reconnectBackoffMillis,
        MultiPeerConfig.defaults());
  }

  /**
   * REUSE-4: the immutable-wiring constructor. All of the follower's post-construction wiring is
   * supplied once here as a {@link MultiPeerConfig}, replacing the nine mutable {@code setXxx}
   * setters — so the follow-carrying fields are {@code final}, safely published, and never observed
   * half-wired. Behaviour-preserving: each field is initialised exactly as its retired setter set
   * it, including {@code setSeedPeers}'s side effect of registering the seeds as the registry's
   * trust anchors (#183).
   *
   * @param validatorFactory builds a fresh per-peer {@link PeerHeaderValidator} (each peer evolves
   *     its own nonce/opcert state along its candidate chain — see that class).
   * @param fallbackStart where to begin when our chain store is empty — the snapshot point (the
   *     validators are seeded at the snapshot epoch, so following must begin there, not at origin).
   * @param config the immutable follow wiring (producer feeds, pipeline depth, k, governor, seeds,
   *     warm/hot split, big-ledger view, peer-rank mode).
   */
  public MultiPeerFollower(
      ChainDb chainDb,
      ReorgCoordinator coordinator,
      MultiPeerSelection selection,
      Supplier<PeerHeaderValidator> validatorFactory,
      int maxPeers,
      PeerSessionFactory factory,
      Point fallbackStart,
      long reconnectBackoffMillis,
      MultiPeerConfig config) {
    this.chainDb = chainDb;
    this.coordinator = coordinator;
    this.deepReanchorGuard = config.deepReanchorGuard().orElse(null);
    this.selection = selection;
    this.validatorFactory = validatorFactory;
    this.registry = new CandidateRegistry(maxPeers);
    this.factory = factory;
    this.fallbackStart = fallbackStart;
    this.reconnectBackoffMillis = reconnectBackoffMillis;
    // Config-wired fields — initialised exactly as the retired setters did (the config's compact
    // constructor already normalised/clamped/copied each value). Optional producer feeds keep the
    // follower's internal nullable no-op semantics via orElse(null).
    this.liveEpochNonce = config.liveEpochNonce().orElse(null);
    this.tipEvents = config.tipEvents().orElse(null);
    this.leiosHeaderDetector = config.leiosHeaderDetector().orElse(null);
    this.tentativePipelining = config.tentativePipelining().orElse(null);
    this.pipelineDepth = config.pipelineDepth();
    this.securityParamK = config.securityParamK();
    this.peerGovernorMode = config.peerGovernorMode();
    this.rttView = config.rttView();
    this.shadowLocalRoots = config.shadowLocalRoots();
    this.seedPeers = config.seedPeers();
    this.ownRelays = config.ownRelays();
    this.warmPool = config.warmPool();
    this.hotTarget = config.hotTarget();
    this.bigLedgerView = config.bigLedgerView();
    this.peerRank = config.peerRank();
    this.activeSlotsPerSecond = config.activeSlotsPerSecond();
    // Fix 1 (adopt-side stale-own-fork re-anchor): the wall-clock source + rollout mode.
    this.wallClockSlot = config.wallClockSlot();
    this.staleForkReanchorMode = config.staleForkReanchorMode();
    // #23 liveness watch: the mempool-depth view (never busy by default ⇒ the watchdog is inert
    // unless wired) and the shared shed switch (null ⇒ alarm-and-gauge only, no shed action).
    this.mempoolDepth = config.mempoolDepth().orElse(() -> 0);
    this.livenessShed = config.livenessShed().orElse(null);
    // #183 side effect formerly in setSeedPeers: the operator's trust anchors can NEVER be banned,
    // so a >k deep-fork from a seed re-anchors onto its authoritative chain rather than stranding
    // bean on its wrong fork (TrustedPeerReanchorPolicy + selectAndMaybeSwitch's
    // REJECTED_TOO_DEEP).
    registry.setTrustedPeers(this.seedPeers);
  }

  /** The peer/candidate registry (for inspection, tests, and the {@code /peers} JSON). */
  public CandidateRegistry registry() {
    return registry;
  }

  /**
   * #76: the wall-clock millis at which {@code peer} last delivered us an adopted run (the tip), or
   * {@link Long#MIN_VALUE} if it never has / is unknown. The peer-stickiness governor reads this to
   * keep the peers actively serving us the tip and churn the silent/slow ones.
   */
  public long servedAtMillis(String peer) {
    return lastServedAtMillis.getOrDefault(peer, Long.MIN_VALUE);
  }

  /**
   * Count of consecutive {@code CANNOT_FETCH} adoption failures for {@code peer} (cleared on {@code
   * SWITCHED}).
   */
  public int consecutiveCannotFetch(String peer) {
    return consecutiveCannotFetch.getOrDefault(peer, 0);
  }

  /**
   * The canonical per-peer quality metric the FLAG/ENFORCE governor ranks by (package-visible for
   * tests).
   */
  MutablePeerMetrics peerMetrics() {
    return peerMetrics;
  }

  /**
   * adoption-latency.md Part B / Increment 1: {@code peer}'s smoothed tip-delivery lag in millis
   * (how far behind the fastest deliverer it hands us each new tip), empty until it has enough
   * samples. Read-only, exactly like {@link RttTracker#smoothed}. Always populated (measurement).
   */
  public OptionalDouble tipLagMillis(String peer) {
    return tipDelivery.smoothedMillis(peer);
  }

  /**
   * adoption-latency.md Part B / Increment 3: a {@code servedAtMillis}-shaped stickiness signal
   * derived from tip-delivery lag, for {@link com.zw3rk.bean.node.p2p.StickyPeers} under {@code
   * --peer-rank tip-delivery}. A peer with a reported EWMA looks "served" {@code lag} millis ago —
   * so the fastest deliverer (lag≈0) looks freshly served (protected from churn) and a slow one
   * looks stale (churned first) once its lag exceeds the wrapper's hot-window. No sample yet ⇒
   * {@link Long#MIN_VALUE} (cold — falls back to the wrapper's FIFO grace for a fresh peer).
   * Encodes only the lag, not staleness, so a sparse-but-fast network (blocks 20&nbsp;s apart)
   * still reads every prompt deliverer as hot; true silence is the {@code EVICT_SILENT} gate's job.
   */
  public long tipDeliveryServedAtMillis(String peer) {
    OptionalDouble lag = tipDelivery.smoothedMillis(peer);
    if (lag.isEmpty()) {
      return Long.MIN_VALUE;
    }
    return System.currentTimeMillis() - Math.round(Math.max(0.0, lag.getAsDouble()));
  }

  /**
   * #88: each connected peer's current candidate-tip block number, for {@link PeerHealthMonitor}
   * (peers that have delivered no headers yet are absent — the monitor treats them as
   * not-yet-seen).
   */
  private Map<String, Long> peerTipHeights() {
    Map<String, Long> heights = new HashMap<>();
    registry.candidateTips().forEach((peer, view) -> heights.put(peer, view.blockNo()));
    return heights;
  }

  /**
   * adoption-latency.md Part B / Increment 3: each connected peer's smoothed tip-delivery lag
   * (millis) for the slow-tip eviction gate — only under {@code --peer-rank tip-delivery} (empty
   * otherwise, so the coarse-gate behaviour is byte-identical). Peers with no reading yet are
   * absent (⇒ never slow-tip-evicted — hysteresis).
   */
  private Map<String, Double> peerTipLags() {
    if (peerRank != NodeConfig.PeerRankMode.TIP_DELIVERY) {
      return Map.of();
    }
    Map<String, Double> lags = new HashMap<>();
    for (String peer : sessions.keySet()) {
      tipDelivery.smoothedMillis(peer).ifPresent(l -> lags.put(peer, l));
    }
    return lags;
  }

  /**
   * #88: tick the health monitor against the current per-peer tip heights and retire (clear the
   * wanted flag of) every peer it flags as slow/silent; returns the evicted set so the follow loop
   * can close their sessions. Package-visible and height-injected so the eviction wiring is
   * deterministically testable without a live registry/sessions.
   */
  Set<String> healthTick(
      PeerHealthMonitor health,
      Map<String, Long> peerHeights,
      Map<String, AtomicBoolean> wanted,
      long now) {
    return healthTick(health, peerHeights, Map.of(), wanted, now);
  }

  /**
   * As the 4-arg {@code healthTick} but also fed each peer's smoothed tip-delivery lag for the
   * slow-tip eviction gate (adoption-latency.md Part B / Increment 3). Empty {@code peerTipLags} ⇒
   * the coarse-gate-only behaviour, byte-identical to the 4-arg form.
   */
  Set<String> healthTick(
      PeerHealthMonitor health,
      Map<String, Long> peerHeights,
      Map<String, Double> peerTipLags,
      Map<String, AtomicBoolean> wanted,
      long now) {
    Set<String> active = new LinkedHashSet<>();
    wanted.forEach(
        (peer, w) -> {
          if (w.get()) {
            active.add(peer);
          }
        });
    Set<String> evict = health.tick(peerHeights, peerTipLags, active, now);
    for (String peer : evict) {
      AtomicBoolean w = wanted.get(peer);
      if (w != null) {
        w.set(false); // retire it; the reap in reconcile drops its registry slot + wanted key
      }
    }
    return evict;
  }

  /**
   * Idle gap after a tick that did not skip. Production is {@link Thread#sleep}. A test installs a
   * sleeper that still sleeps, so it can count a sleep that happens while backlog remains. Publish
   * it before {@link #startSelectionTicker}: thread start happens-before the ticker reads it.
   */
  @FunctionalInterface
  interface SelectionIdleSleep {
    void await(long millis) throws InterruptedException;
  }

  private volatile SelectionIdleSleep selectionIdleSleep = Thread::sleep;

  // ============================================================ Peras Wave P2: weight wakeup
  //
  // AUDIT (raw-blockNo policies under --peras in this class). selectAndMaybeSwitchUnguarded's
  // tip fold, stillPreferredAtCommit's re-check, preferTrustedSeedAtEqualHeight's redirect,
  // maybeReanchorStaleOwnFork (Fix 1), peerAheadByHeight (stall diagnostics) and
  // bestCandidateBlockNoCache all read raw blockNo. Under a non-empty PerasWeightSnapshot the
  // selection tick instead decides via MultiPeerSelection.bestPeerWeighted over common-anchor
  // normalized fragments (see the tick), stillPreferredAtCommit re-checks weighted, the trusted
  // redirect is refused against a heavier winner, and the stale re-anchor uses the weighted
  // form; the forge gate reads the atomic forgeGateSnapshot() (best candidate + boosts + our-tip
  // hash in ONE volatile snapshot — BLOCKER-3). weightedPeerAheadCache, published by the tick,
  // feeds the stall watchdog and liveness tick under --peras; peerAheadByHeight/maxBlockNoCache
  // remain the empty-snapshot legacy form of that signal. They never adopt a chain, so a
  // heavier-shorter candidate cannot be masked by them (adoption runs through the tick above).
  // With an empty snapshot every path below is byte-identical to legacy.

  /** Peras Wave P2: live weight-snapshot source (EMPTY ⇒ legacy selection, zero change). */
  private volatile java.util.function.Supplier<PerasWeightSnapshot> perasSnapshots =
      () -> PerasWeightSnapshot.EMPTY;

  /**
   * Peras Wave P2: fingerprint last acted on by the wakeup/ticker (init: the EMPTY fingerprint).
   */
  private volatile long lastPerasFingerprint = PerasWeightSnapshot.EMPTY.fingerprint();

  // HIGH-2: dedicated lock+condition wakeup (mirrors ChainDb.tipLock/tipChanged). The ticker
  // captures perasWakeGen before a tick and awaits only while the generation is unchanged;
  // onPerasWeightSnapshotChanged signals it and NEVER interrupts the ticker thread.
  private final java.util.concurrent.locks.ReentrantLock perasWakeLock =
      new java.util.concurrent.locks.ReentrantLock();
  private final java.util.concurrent.locks.Condition perasWakeCond = perasWakeLock.newCondition();
  private volatile long perasWakeGen = 0L;
  private volatile boolean selectionIdleSleepCustom = false;

  /** Peras Wave P2: the selection ticker thread (diagnostics; never interrupted for wakeup). */
  private volatile Thread selectionTickerThread;

  /** MEDIUM-1: weighted peer-ahead published by the selection tick for watchdog/liveness. */
  private volatile boolean weightedPeerAheadCache = false;

  /** Throttle for the fail-closed Peras view-build warning (CRITICAL-1). */
  private volatile long lastPerasFailClosedLogMillis = 0L;

  /** Peras Wave P2: install the live weight-snapshot source on this follower AND its selection. */
  void perasWeightSnapshots(java.util.function.Supplier<PerasWeightSnapshot> snapshots) {
    java.util.function.Supplier<PerasWeightSnapshot> source =
        snapshots == null ? () -> PerasWeightSnapshot.EMPTY : snapshots;
    this.perasSnapshots = source;
    selection.perasSnapshots(source);
    // Do NOT stamp lastPerasFingerprint here: a pre-populated supplier must trigger immediate
    // re-evaluation on the next onPerasWeightSnapshotChanged()/tick (HIGH-2).
    onPerasWeightSnapshotChanged();
  }

  /** Peras Wave P2: the current weight snapshot (never null). */
  PerasWeightSnapshot currentPerasSnapshot() {
    PerasWeightSnapshot snapshot = perasSnapshots.get();
    return snapshot == null ? PerasWeightSnapshot.EMPTY : snapshot;
  }

  /** Peras Wave P2: the forge gate's normalized boosts (INACTIVE with Peras off). */
  ForgeSyncGate.WeightedBoosts weightedBoosts() {
    ForgeSyncGate.ForgeGateSnapshot snap = forgeGateSnapshotCache;
    return snap == null ? ForgeSyncGate.WeightedBoosts.INACTIVE : snap.boosts();
  }

  /** CRITICAL-5: the atomic (best candidate, boosts, ourTipHash) forge-gate snapshot. */
  ForgeSyncGate.ForgeGateSnapshot forgeGateSnapshot() {
    return forgeGateSnapshotCache;
  }

  /** MEDIUM-1: whether a validated peer beats ours under weighted selection (else by height). */
  boolean weightedPeerAhead() {
    return weightedPeerAheadCache;
  }

  /**
   * Peras Wave P2 out-of-band cert wakeup: a newly diffused Peras cert bumps the snapshot
   * fingerprint; the selection ticker must re-evaluate existing {@code CandidateFragment}s
   * immediately — even with no new ChainSync RollForward. Cheap no-op when the fingerprint is
   * unchanged. Wakes the ticker via the {@code perasWakeLock}/{@code perasWakeCond} generation
   * bump (HIGH-2) — NEVER {@code Thread.interrupt()}; before the ticker starts, the next tick
   * observes the new fingerprint itself.
   */
  void onPerasWeightSnapshotChanged() {
    PerasWeightSnapshot snapshot = currentPerasSnapshot();
    // No isEmpty early return: prune-to-empty must wake too (its fingerprint differs from the
    // last non-empty one). A wake is a generation bump + signal — never Thread.interrupt().
    if (snapshot.fingerprint() == lastPerasFingerprint) {
      return;
    }
    perasWakeLock.lock();
    try {
      lastPerasFingerprint = snapshot.fingerprint();
      perasWakeGen++;
      perasWakeCond.signalAll();
    } finally {
      perasWakeLock.unlock();
    }
  }

  /** Test seam: the monotonic Peras wake generation. */
  long perasWakeGen() {
    return perasWakeGen;
  }

  /** The selection ticker's thread name (thread dumps, {@link StrayInterrupt}'s count). */
  static final String SELECT_TICKER_NAME = "chain-select";

  /** The multi-peer follow loop, as {@link StrayInterrupt} counts it (it runs on {@code main}). */
  static final String FOLLOW_LOOP_NAME = "multi-peer follow";

  void useSelectionIdleSleep(SelectionIdleSleep sleep) {
    this.selectionIdleSleep = sleep;
    this.selectionIdleSleepCustom = true;
  }

  /**
   * #104: start the continuous selection ticker — a single background thread that re-runs the
   * cross-peer fork choice every {@link #SELECTION_TICK_MILLIS}, adopting the best validated chain
   * if it beats ours. The BlockFetch + reorg happen HERE (and on peer flushes), never on the forge
   * thread, so the producer's mayForge stays a pure in-memory check and can never be stalled past a
   * slot boundary by a chain switch. Cheap no-op when already on the best chain. Exits when {@code
   * running} goes false. Best-effort: a transient selection error never kills the ticker — but
   * FOLLOW-11 makes such an error visible (counted + a throttled stderr line) instead of swallowed.
   *
   * <p>#20 carrier isolation: this ticker is the continuous driver of block ADOPTION + ledger
   * VALIDATION ({@link #selectAndMaybeSwitch} → the reorg's {@code sink.applyBlock}) — CPU-bound
   * consensus work the whole node's liveness depends on. It therefore runs on a DEDICATED PLATFORM
   * thread (via {@link ConsensusScheduler}), not a virtual one, so a tx-diffusion flood that
   * saturates the virtual-thread carrier pool can never starve it of carrier time and freeze the
   * adopted tip. This mirrors the block-producer loop, which is on a dedicated platform thread for
   * the same reason (#65/#104). The ticker does no direct blocking socket I/O — its reorg body
   * fetch is offloaded to a virtual-thread pool under a hard time budget ({@link #withinBudget} /
   * #REORG_FETCH_POOL), so the dedicated carrier is never tied up on a hung read (it only ever
   * parks on that bounded {@code Future.get}). See {@link ConsensusScheduler} for the full
   * rationale.
   *
   * <p>Package-visible so the wiring test can assert the ticker really is a platform thread (the
   * carrier-isolation guarantee), the same "expose the seam for a unit test" convention {@link
   * #runSelectionTick} uses.
   */
  Thread startSelectionTicker(BooleanSupplier running) {
    return ConsensusScheduler.startDedicatedLoop(
        SELECT_TICKER_NAME,
        () -> {
          // Piece D (lode/plan/leios-adopt-throughput-under-load.md §"no inter-tick idle sleep
          // while actively catching up"): while genuinely catching up (the tick's outcome
          // advanced our tip AND more backlog remains behind the best known peer candidate), skip
          // the unconditional 200 ms idle gap and re-tick immediately — bounded by
          // CatchupCadence.BURST_CAP so the dedicated platform thread cannot monopolise it. A
          // benign KEPT or a fetch/verify failure (CANNOT_FETCH) never moves the tip, so this
          // never busy-spins on a failing tick (see CatchupCadence for the full rule + tests).
          //
          // Stray interrupts (lode/postmortem/2026-11-21-lsm-shared-arena-close-interrupts-
          // reader.md): the ticker stops ONLY when `running` goes false (follow() clears its own
          // predicate, then interrupts to cut the idle wait short). An interrupt while `running`
          // holds is absorbed by StrayInterrupt — cleared, counted, logged — and the ticker carries
          // on. It used to return silently, leaving the node without fork selection. A status left
          // set by a tick (the reorg fetch wait's InterruptedException path re-sets it, and that
          // fetch then counts as failed) is absorbed by the idle wait or, when the wait is skipped,
          // before the next tick, so it is never carried into a later tick's channel reads.
          int burst = 0;
          selectionTickerThread = Thread.currentThread(); // Peras P2 wakeup target
          while (running.getAsBoolean()) {
            // Peras P2: observe the latest cert fingerprint each tick (the wakeup hook only
            // shortens the latency; correctness never depends on it — the tick reads the
            // supplier fresh).
            lastPerasFingerprint = currentPerasSnapshot().fingerprint();
            if (!StrayInterrupt.absorbPending(SELECT_TICKER_NAME, running.getAsBoolean())) {
              return;
            }
            long seenGen = perasWakeGen; // HIGH-2: capture before the tick
            long tipBefore = chainDb.tip().map(StoredBlock::blockNo).orElse(Long.MIN_VALUE);
            runSelectionTick(this::selectAndMaybeSwitch);
            long tipAfter = chainDb.tip().map(StoredBlock::blockNo).orElse(Long.MIN_VALUE);
            if (CatchupCadence.shouldSkipSleep(
                tipBefore, tipAfter, bestCandidateBlockNoCache, burst)) {
              burst++;
              continue; // more backlog, genuine progress — re-tick now, no idle sleep
            }
            burst = 0;
            try {
              // HIGH-2: await on the condition only while the wake generation is unchanged.
              // A custom test sleeper (installed via useSelectionIdleSleep) is honoured when
              // no wake arrived during the tick; production uses the condition directly.
              if (perasWakeGen == seenGen) {
                if (selectionIdleSleepCustom) {
                  selectionIdleSleep.await(SELECTION_TICK_MILLIS);
                } else {
                  perasWakeLock.lock();
                  try {
                    if (perasWakeGen == seenGen) {
                      perasWakeCond.await(
                          SELECTION_TICK_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                  } finally {
                    perasWakeLock.unlock();
                  }
                }
              }
            } catch (InterruptedException ie) {
              if (!StrayInterrupt.absorb(SELECT_TICKER_NAME, running.getAsBoolean())) {
                return; // the shutdown interrupt: running is false
              }
            }
          }
        });
  }

  /**
   * FOLLOW-11: run one selection tick and, on a {@link RuntimeException}, <b>surface it</b> — bump
   * {@link #selectionTickErrors} and emit one throttled stderr line — rather than swallowing it
   * silently. A persistently-failing {@code selectAndMaybeSwitch} (a decode error at the tip, a
   * closed {@link ChainDb}) previously left the cross-peer fork choice dead while the node still
   * looked alive; now it is diagnosable. Node-wide failures first invoke the fatal policy; other
   * failures leave the loop alive (a transient failure must not stop the ticker). Package-visible
   * and action-injected so the behaviour is unit-testable without a live selection.
   *
   * @param tick the tick action (normally {@code this::selectAndMaybeSwitch})
   * @return {@code true} iff the tick threw (for tests/diagnostics); the loop continues if the
   *     fatal policy returns
   */
  boolean runSelectionTick(Runnable tick) {
    selectionTickCount.incrementAndGet();
    try {
      tick.run();
      return false;
    } catch (RuntimeException ex) {
      NodeFatal.failIfNodeWide("chain-select", ex);
      long n = selectionTickErrors.incrementAndGet();
      // Throttle to powers of two (1, 2, 4, 8, …) so a hot failure loop cannot flood stderr, while
      // the first failure — and a growing count — is always visible. A dead ticker is never silent.
      if ((n & (n - 1)) == 0) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠ [chain-select] selection tick failed (%d total) — ticker survives, retrying: %s",
                n, ex));
      }
      return true;
    }
  }

  /**
   * Piece D test seam: how many selection ticks {@link #runSelectionTick} has run in total — lets a
   * test assert the ticker's cadence (bounded ticks per wall-clock window) instead of busy-spinning
   * when {@link CatchupCadence} correctly withholds the fast path (no progress).
   */
  long selectionTickCount() {
    return selectionTickCount.get();
  }

  /** FOLLOW-11: how many selection ticks have thrown (0 ⇒ the fork choice has never failed). */
  long selectionTickErrors() {
    return selectionTickErrors.get();
  }

  /**
   * The reconcile cadence a static {@code --peers} list follows at. A constant supplier never
   * churns on the periodic re-select, so this only paces the after-eviction re-dial (a
   * health-evicted peer re-appears in the constant desired set and is reconnected). 60&nbsp;s
   * matches the {@code --ledger-peers} default.
   */
  static final long STATIC_PEERS_RECONCILE_MILLIS = 60_000L;

  /**
   * The reconcile-loop liveness heartbeat (FOLLOW-9): a monotonic count of dynamic-follow ticks,
   * {@code 0} until the loop that houses the stall watchdogs + health-tick eviction + reconnect has
   * run. Package-visible so the regression can prove the static {@code --peers} overload now routes
   * through that recovery loop rather than the old watchdog-less join.
   */
  long reconcileTicks() {
    return reconcileTicks.get();
  }

  /**
   * Run the follow against the configured static {@code peers} until {@code running} goes false.
   *
   * <p>FOLLOW-9 (2026-07-13 review §A): a static list is just a CONSTANT peer supplier — route it
   * through the SAME dynamic reconcile loop that carries the #69/#88/#136/#177 recovery machinery
   * (stall watchdogs, health-tick eviction, reconnect). The old bare "start a thread per peer and
   * join" path had none of it, so a {@code --peers}-only node kept the historical keepalive-masked-
   * stall wedge exposure — the very failure the watchdogs exist to break. Snapshot the list so a
   * later caller mutation can't change the followed set mid-run (the dynamic overload re-reads the
   * supplier every cycle).
   */
  public void follow(List<String> peers, BooleanSupplier running) {
    List<String> fixed = List.copyOf(peers);
    follow(() -> fixed, running, STATIC_PEERS_RECONCILE_MILLIS);
  }

  /**
   * Run a <em>dynamic</em> follow: every {@code reconcileMillis} the followed set is re-read from
   * {@code peerSupplier} and reconciled with the live set — a newly-selected peer gets a fresh
   * {@link #runPeer} virtual thread; a peer no longer selected is signalled to stop (its thread
   * exits at the next reconnect-loop boundary; an in-flight blocking read is not interrupted, so
   * departure is best-effort, not immediate). This is the churn hook: a peer-selection governor
   * drives {@code peerSupplier} so the followed set rotates over time (eclipse resistance) without
   * ever tearing down and rebuilding the whole follow.
   *
   * <p>Like {@link #follow(List, BooleanSupplier)} this blocks until {@code running} goes false,
   * then retires every live peer and joins their threads.
   */
  public void follow(
      Supplier<List<String>> peerSupplier, BooleanSupplier running, long reconcileMillis) {
    // Per-peer "still wanted" flag: a peer's runPeer sees running == (global running && its flag),
    // so clearing one flag retires that peer at its next loop boundary without touching the others.
    Map<String, AtomicBoolean> wanted = new ConcurrentHashMap<>();
    Map<String, Thread> threads = new ConcurrentHashMap<>();
    // #69: detect a keepalive-masked stall — the tip frozen while peers stay "connected" — and
    // force-reconnect to break it (the 4400466 wedge sat ~6 min frozen this way).
    FollowStallWatchdog watchdog =
        new FollowStallWatchdog(STALL_RECOVERY_MILLIS, chainDb.tipVersion(), watchdogNowMillis());
    // #177 (recalibrated to peer-ahead-by-height): a SECOND, faster watchdog that fires only when
    // the frozen tip is ALSO behind a peer BY HEIGHT — a validated peer candidate is at a strictly
    // greater block number than our adopted tip, so blocks exist we are not fetching. This is the
    // same peer-ahead signal stallResponse uses for RECONNECT_PEER_AHEAD, just acted on faster (45
    // s
    // vs the generic 150 s window). It replaces the original wall-clock trigger, which mis-fired on
    // a low-density net (leios f=0.05, 1 s slots): a current head is legitimately 45+ slots behind
    // wall-clock between EVERY normal block, so the wall-clock watchdog reconnect-thrashed on
    // ordinary inter-block gaps and wedged the follow. When no peer is ahead (the "network 0"
    // state)
    // the frozen tip is normal and a reconnect gets nothing new — so the fast path does NOT fire.
    // Reuses the exact FollowStallWatchdog state machine.
    FollowStallWatchdog fastPeerAheadWatchdog =
        new FollowStallWatchdog(
            STALL_PEER_AHEAD_RECOVERY_MILLIS, chainDb.tipVersion(), watchdogNowMillis());
    // The adopt-stuck watchdog — DISTINCT from the reconnect watchdogs above (which key on delivery
    // droughts). This one fires when peers ARE ahead but we cannot ADOPT their chain (a body-hash
    // VERIFY-FAIL / CANNOT_FETCH), the class that stranded a leios producer ~223 blocks behind with
    // the partition watchdog silent. Its job is the loud alarm + published gauge, NOT a reconnect.
    AdoptStuckWatchdog adoptStuckWatchdog =
        new AdoptStuckWatchdog(
            ADOPT_STUCK_WINDOW_MILLIS,
            ADOPT_STUCK_LEAD_THRESHOLD,
            chainDb.tipVersion(),
            System.currentTimeMillis());
    // #23 the liveness watchdog — the THIRD stall class, DISTINCT from the reconnect/adopt-stuck
    // watchdogs above. It fires when the adopted tip is frozen WHILE the node is busy diffusing (a
    // non-empty mempool), i.e. consensus starved by our own best-effort tx-serving load, and its
    // action is to SHED that load (pause TxSubmission2 serving) — not a reconnect. Keyed on the
    // mempool depth, a signal none of the other watchdogs look at, so the classes never mask.
    LivenessWatchdog livenessWatchdog =
        new LivenessWatchdog(
            LIVENESS_STALL_WINDOW_MILLIS, chainDb.tipVersion(), watchdogNowMillis());
    // #28 (Track B) the delivery-drought-while-busy watchdog — the SIXTH stall class, DISTINCT from
    // the five above. It reuses the FollowStallWatchdog state machine (like #177's fast watchdog),
    // but its gate is "busy + no-peer-ahead + fresh spares reachable" and its action is an ADDITIVE
    // re-diversifying top-up (reach for the spares), never a blunt reconnect — so it complements
    // #23
    // (which sheds OUR outbound load) by refreshing the PEERS, and is thrash-safe on a low-density
    // net (it can only ADD available spares, never tear down a working bearer, and fires ONLY while
    // spares exist to reach for).
    FollowStallWatchdog deliveryDroughtWatchdog =
        new FollowStallWatchdog(
            STALL_DELIVERY_DROUGHT_MILLIS, chainDb.tipVersion(), watchdogNowMillis());
    // #88: tick on the fast HEALTH cadence (seconds), not the slow reconcile cadence. Each tick
    // evicts peers that fell behind the field / went silent and tops up at once; the full
    // re-select still runs every reconcileMillis; the 150 s watchdog is now only a global backstop.
    // adoption-latency.md Part B / Increment 3: under --peer-rank tip-delivery the health monitor
    // also evicts chronically-slow-tip peers (HEALTH_THRESHOLDS_TIP adds the slow-tip gate);
    // ADOPTION
    // (default) keeps the coarse-gate-only HEALTH_THRESHOLDS — byte-identical eviction.
    PeerHealth.Thresholds healthThresholds =
        peerRank == NodeConfig.PeerRankMode.TIP_DELIVERY
            ? HEALTH_THRESHOLDS_TIP
            : HEALTH_THRESHOLDS;
    PeerHealthMonitor health = new PeerHealthMonitor(healthThresholds, EVICT_COOLDOWN_MILLIS);
    // #104: keep the adopted tip continuously fresh OFF the forge thread (replaces the #101
    // adopt-before-forge stall). Started alongside the reconcile loop; stopped at shutdown below.
    // The ticker runs while the node runs AND this follow is live: the shutdown below clears
    // followLive before it interrupts the ticker, so that interrupt always reads as a stop, never
    // as a stray one (see the ticker's StrayInterrupt handling).
    AtomicBoolean followLive = new AtomicBoolean(true);
    Thread selectTicker = startSelectionTicker(() -> followLive.get() && running.getAsBoolean());
    long lastReconcileAtMillis = 0;
    // #136: the current quiet-stall streak — consecutive watchdog fires on the same frozen tip. A
    // quiet stall preserves diffusion at first, but a sustained one (no fresh peers ever arrive)
    // must escalate to a blunt reconnect or the node wedges (the d650e668 regression). Reset when
    // the tip advances (a new frozen tip version ⇒ the prior streak recovered).
    long quietStallTipVersion = Long.MIN_VALUE;
    int consecutiveQuietStalls = 0;
    // FOLLOW-4: the previous tick's raw peer-ahead sample. The fast watchdog fires only when a peer
    // is ahead on TWO consecutive ticks (peerAheadPersisted), so a one-tick transient — a header
    // that
    // arrived but is not yet adopted — can never trigger the blunt forceReconnectAll during the
    // height race. Loop-thread-only (like quietStallTipVersion), so a plain local is safe.
    boolean prevFastPeerAhead = false;
    // Partition forge-veto: consecutive partition-watch fires since the last genuine delivery. Each
    // fire ran a forceReconnectAll; the count crossing PARTITION_CONFIRM_FIRES arms the veto (a
    // per-tick partitionState publish, gated on the delivery baseline + the delivery-anchored
    // drought still being past the bar). Kept follow-loop-local (this loop is single-threaded) so
    // the increment is race-free; the only cross-thread input is the monotonic
    // networkDeliveryEpoch,
    // remembered here to detect recovery (a delivery resets the streak and the veto anchor).
    int consecutivePartitionFires = 0;
    long lastSeenDeliveryEpoch = networkDeliveryEpoch.get();
    while (running.getAsBoolean()) {
      reconcileTicks.incrementAndGet(); // FOLLOW-9: recovery-loop liveness heartbeat
      long now = System.currentTimeMillis();
      // BEAN-ADR-20260817-20: the tip-freeze WINDOWS run on a monotonic clock. `now` above stays
      // wall-clock for log stamps and for the cross-thread delivery/adopt stamps (see
      // watchdogNowMillis for why those cannot move yet).
      long watchdogNow = watchdogNowMillis();
      // adoption-latency.md Part B / Increment 1: emit the field's tip-delivery p50/p95 at most
      // once
      // per TIP_LAG_LOG_MILLIS — always on (measurement), so operators can watch whether the lag is
      // recovery-bound (Part A dominates) or chronic-slow-peer (Increment 3 dominates).
      if (now - lastTipLagLogMillis >= TIP_LAG_LOG_MILLIS) {
        lastTipLagLogMillis = now;
        TipDeliveryTracker.Percentiles p = tipDelivery.percentiles();
        if (p.peers() > 0) {
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "📊 [tip-delivery] %d peer(s) behind the field: p50=%.0f ms p95=%.0f ms"
                      + " (rank=%s)",
                  p.peers(), p.p50Millis(), p.p95Millis(), peerRank));
        }
        warnOnStalledTxIngest();
      }
      Set<String> evict = healthTick(health, peerTipHeights(), peerTipLags(), wanted, now);
      for (String peer : evict) {
        // #64: a fast-evicted peer fell behind the field / went silent — record it as a failure in
        // the canonical quality metric the FLAG/ENFORCE governor ranks by, so a repeatedly-evicted
        // peer ranks below healthy ones and is the first the trim sheds.
        peerMetrics.recordFailure(ShadowGovernor.addressFor(peer));
        PeerSession s = sessions.get(peer); // unblock its in-flight read so it exits this tick
        if (s != null) {
          try {
            s.close();
          } catch (RuntimeException ignore) {
            // racing runPeer's own teardown — the wanted flag still ends it
          }
        }
      }
      if (!evict.isEmpty()) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[multipeer] fast-evict %d slow/silent peer(s) (behind the field): %s",
                evict.size(), evict));
      }
      // Top up to target every reconcileMillis, or immediately after an eviction. Skip peers still
      // in their post-eviction cool-down so a just-dropped bad peer is not re-dialed at once.
      if (!evict.isEmpty() || now - lastReconcileAtMillis >= reconcileMillis) {
        Set<String> desired = new LinkedHashSet<>();
        for (String peer : peerSupplier.get()) {
          if (!health.coolingDown(peer, now)) {
            desired.add(peer);
          }
        }
        // peer-governor FLAG/ENFORCE: let the governor TRIM the connect-all `desired` toward the
        // active target by quality (protecting roots + big-ledger) BEFORE reconcile applies it —
        // the
        // live behaviour change. SHADOW only logs (below); OFF connects-all. governorAct swallows
        // any
        // failure and returns `desired` unchanged, so a governor bug falls back to connect-all.
        if (peerGovernorMode == PeerGovernorMode.FLAG
            || peerGovernorMode == PeerGovernorMode.ENFORCE) {
          desired = governorAct(desired);
        }
        reconcile(desired, wanted, threads, running);
        lastReconcileAtMillis = now;
        // #64 warm/hot split: after reconcile has (re)started the peer threads, recompute which
        // connected peers should be HOT (consume) vs WARM (hold + diffuse) and flip their flags. A
        // no-op when --warm-pool is off (every peer stays hot → byte-identical). Self-guarded so a
        // recompute hiccup can never strand the loop.
        if (warmPool) {
          recomputeHotSet();
        }
        // SHADOW: the live reconcile above has ALREADY made its decision and is unaffected. Only in
        // SHADOW do we compute + log the governor's would-be action over a snapshot of the live
        // loop.
        // shadowTick is self-guarded and touches no live set, so it can never alter peer selection.
        if (peerGovernorMode == PeerGovernorMode.SHADOW) {
          shadowTick(desired, shadowLocalRoots, threads.size(), evict.size(), now);
        }
      }
      long stallTipVersion = chainDb.tipVersion();
      // Forge-on-partition guard (b) — the de-masked stall progress: the EVIDENCE-GATED fast
      // paths below (#177 peer-ahead, #28 delivery-drought) run on the delivery-keyed progress,
      // so our own solo forges stop resetting their windows (before the first delivery this IS
      // the tip version — genesis/bootstrapping/devnet behaviour unchanged). The generic #69
      // watchdog deliberately stays on the TIP version (F5 decision below): its blunt reconnect
      // is only safe when the node makes no progress at all, and a self-forge IS progress. The
      // adopt-stuck alarm and the #23 liveness shed keep the tip version: their jobs are local
      // adopt progress / local business, where a self-forge genuinely is progress (and the shed's
      // reversibility is keyed on tip advance by contract).
      long stallProgress =
          stallProgressVersion(
              networkDeliveryBaselineSeen(), networkDeliveryEpoch.get(), stallTipVersion);
      // The validated cross-peer height picture for this tick, sampled ONCE and shared by every
      // gate
      // below (#69/#136, #177, #23, #28). It used to be read twice — once inside the #69 stall
      // branch
      // and once here — so the "the two never disagree" claim below held only approximately; one
      // read
      // makes it exact.
      long beanTipBlockNoNow = chainDbTipView().map(SelectView::blockNo).orElse(Long.MIN_VALUE);
      long bestPeerBlockNoNow = maxBlockNo(registry.candidateTips());
      boolean peerAhead =
          currentPerasSnapshot().isEmpty()
              ? peerAheadByHeight(beanTipBlockNoNow, bestPeerBlockNoNow)
              : weightedPeerAheadCache; // MEDIUM-1: weighted, not raw height, under --peras
      // FOLLOW-4: require the peer-ahead signal to PERSIST across two consecutive ticks — a
      // one-tick
      // transient (a header arrived but is not yet adopted, ~0.1-1 s) must not fire the blunt
      // forceReconnectAll and tear down every follow + diffusion session during the height race.
      boolean peerAheadForAFullTick = peerAheadPersisted(peerAhead, prevFastPeerAhead);
      prevFastPeerAhead = peerAhead;
      // F5: the generic watchdog runs on the TIP version, not the delivery-keyed progress. On
      // a partition WITH self-forges the delivery epoch freezes, so a delivery-keyed #69
      // escalates to a blunt reconnect every window for the whole partition (d2: ~24
      // forceReconnectAll over 65 min, tearing down the duplexes the landed blocks used; a
      // permanent storm on a dominant-producer devnet). Our own forges ARE progress for this
      // gate — they keep the diffusion duplexes warm and may still land — so a self-forge
      // resets it, exactly as before the de-masking. The partition class stays owned by the
      // delivery-anchored partition watch below (which still reconnects + arms the veto on a
      // true drought).
      if (watchdog.stalled(
          genericWatchdogProgress(stallTipVersion), !threads.isEmpty(), watchdogNow)) {
        // #136: prefer preserving diffusion over the blunt reconnect — a blanket reconnect on a
        // quiet stall (every peer caught up to us) gets nothing new and tears down our outbound
        // diffusion duplexes, so a forge right after lands 0-pull → born-orphan. BUT a quiet stall
        // that PERSISTS (no fresh peers arrive, no peer ever surfaces a higher tip) must still
        // escalate to the reconnect or the node wedges (the d650e668 regression: stuck >30 min).
        // Count consecutive fires on the same frozen tip version; reset when the tip advances
        // (F5: a self-forge IS progress for this gate, so it resets the count — no escalating
        // reconnect storm while the node forges through a partition).
        if (stallTipVersion != quietStallTipVersion) {
          quietStallTipVersion = stallTipVersion;
          consecutiveQuietStalls = 0;
        }
        consecutiveQuietStalls++;
        // #197 (recalibrated 2026-08-12): how many blocks the network is EXPECTED to have produced
        // over the freeze we have ACTUALLY OBSERVED — one STALL_RECOVERY_MILLIS window per
        // consecutive fire on the same frozen tip, so the evidence grows with the event. Feeding
        // the
        // FIXED window here made the value a per-network constant (0.05 × 150 = 7.5 on mainnet),
        // which sat above the old bar for ever: the escalation was unconditional and the #136
        // preserve-first path unreachable.
        double expectedBlocksInWindow =
            expectedBlocksInFrozenWindow(consecutiveQuietStalls, activeSlotsPerSecond);
        // BEAN-ADR-20260817-07 (extension): the peer-ahead ARM of this gate reads the SAME signal
        // #177 filters, and its action is the far more expensive one — forceReconnectAll, which
        // tears
        // down every warm bearer including the block-egress duplexes. Feed it the FILTERED sample,
        // so
        // a header that arrived one tick before the 150 s fire (the adoption lag at a gap close)
        // can
        // no longer trigger a blunt reconnect at the exact moment that block is being adopted. A
        // genuinely sustained lead is unaffected: it still reads RECONNECT_PEER_AHEAD here, and
        // #177
        // has already reconnected on it 105 s earlier.
        StallResponse response =
            stallResponse(peerAheadForAFullTick, consecutiveQuietStalls, expectedBlocksInWindow);
        switch (response) {
          case RECONNECT_PEER_AHEAD ->
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format(
                      "[multipeer] STALL: tip frozen >%ds with %d peer(s), a peer is ahead —"
                          + " forcing reconnect to break a keepalive-masked ChainSync fetch-stall",
                      STALL_RECOVERY_MILLIS / 1000, threads.size()));
          case RECONNECT_ESCALATED ->
              // BEAN-ADR-20260817-17: name the arm that actually DECIDED, not merely the arm that
              // happened to be true. On f=0.05 the density arm never decides (see escalationCause),
              // and the old wording credited it on every escalation while the one actionable reason
              // —
              // "no fresh peers" — was unreachable.
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format(
                      "[multipeer] STALL: tip frozen for %d quiet window(s) with %d peer(s)%s —"
                          + " escalating to reconnect (never-wedge fallback)",
                      consecutiveQuietStalls,
                      threads.size(),
                      switch (escalationCause(consecutiveQuietStalls, expectedBlocksInWindow)) {
                        case DENSITY_IMPLAUSIBLE ->
                            String.format(
                                ", quiet implausible (~%.1f blocks expected over the observed"
                                    + " freeze, 0 seen — the density evidence decided this, the"
                                    + " Cause-B all-peers ChainSync wedge, #197)",
                                expectedBlocksInWindow);
                        case OVER_DETERMINED ->
                            String.format(
                                ", no fresh peers AND quiet implausible (~%.1f blocks expected over"
                                    + " the observed freeze, 0 seen) — the freeze count alone would"
                                    + " have escalated, so the #197 density evidence decided"
                                    + " nothing here",
                                expectedBlocksInWindow);
                        case QUIET_WINDOWS_PERSISTED ->
                            String.format(
                                ", no fresh peers (density evidence below the bar: ~%.1f expected <"
                                    + " %.1f)",
                                expectedBlocksInWindow, BLIND_RECOVERY_EXPECTED_BLOCKS);
                      }));
          case PRESERVE_DIFFUSION ->
              LOG.log(
                  System.Logger.Level.WARNING,
                  preserveDiffusionStallLine(
                      STALL_RECOVERY_MILLIS / 1000,
                      threads.size(),
                      registry.candidateTips().size()));
        }
        if (response != StallResponse.PRESERVE_DIFFUSION) {
          forceReconnectAll(); // both RECONNECT_* responses take the blunt recovery
          // Partition watch: a blunt recovery just ran — restart the drought observation next tick
          // so the delivery watchdog measures the RECOVERED follow, not the pre-recovery drought
          // (never two blunt recoveries within a few ticks of each other).
          lastNetworkDelivery = null;
        }
      }
      // #177 (recalibrated) the FAST peer-ahead stall path — a peer is provably ahead BY HEIGHT: a
      // validated candidate chain is at a strictly greater block number than our frozen tip, so
      // blocks exist we are not fetching. Force a reconnect NOW (bounded ~45 s) rather than waiting
      // 150-300 s for the diffusion-preserving generic watchdog to escalate, so the leios tip can't
      // sit frozen while a peer holds a higher chain. Uses the SAME validated cross-peer candidate
      // (non-inflatable, drops on disconnect) that stallResponse's RECONNECT_PEER_AHEAD reads —
      // literally the same sample, read once per tick above and FOLLOW-4-filtered once, so the two
      // cannot disagree. When NO peer is ahead (the "network 0" state — the running-max peer
      // height is level with ours) the frozen tip is a normal low-density inter-block gap and a
      // reconnect gets nothing new, so this does NOT fire — the fix for the wall-clock
      // miscalibration
      // that reconnect-thrashed on ordinary gaps. Runs independently of the generic watchdog above
      // (its own frozen-window state), so a reconnect it takes advances the tip and resets both.
      if (fastPeerAheadWatchdog.stalled(
          stallProgress, !threads.isEmpty() && peerAheadForAFullTick, watchdogNow)) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[multipeer] STALL(peer-ahead): tip block %d frozen >=%ds while a peer holds a"
                    + " validated chain at block %d — the network moved past us; forcing reconnect"
                    + " to re-anchor a blind ChainSync",
                beanTipBlockNoNow, STALL_PEER_AHEAD_RECOVERY_MILLIS / 1000, bestPeerBlockNoNow));
        forceReconnectAll();
        lastNetworkDelivery = null; // partition watch: fresh drought window after the recovery
      }
      // PARTITION WATCH (the self-forge blind spot; the third, delivery-keyed watchdog).
      // The freeze watchdogs above now run on the delivery-keyed progress (see stallProgress
      // above), but this watch judges the NETWORK-DELIVERY drought directly: only a SWITCHED
      // commit (peer-fetched blocks) stamps lastNetworkDelivery; when the drought is
      // implausible under the #197 density — expected network blocks ≈ activeSlots×drought − our
      // own forges in it (see networkPartitionSuspected) — escalate the proven blunt
      // reconnect (observed live twice on leios/magic-164: ~2,400 blocks behind; earlier 61
      // orphans in ~12 min, when
      // the tipVersion-keyed watchdogs were still masked by self-forges). Density unconfigured
      // (0.0 default) keeps this OFF.
      // Partition forge-veto: clear the confirmation streak the instant a genuine NETWORK delivery
      // lands. networkDeliveryEpoch bumps ONLY on a SWITCHED (peer-fetched) adoption — never on a
      // self-forge — so a monotonic change proves delivery resumed and the veto must lift at once.
      // Watched here (not written from the peer thread) so the streak counter stays follow-loop-
      // local and race-free; only the epoch crosses threads.
      long deliveryEpochNow = networkDeliveryEpoch.get();
      // PROBLEM 1 (cold-boot false fire): the veto may arm ONLY after a genuine network delivery
      // has
      // been observed since process start. Before that (initial catch-up) there is no "we WERE
      // delivering, then it stopped" baseline, so the drought is meaningless for the veto and must
      // never confirm. networkDeliveryEpoch starts at 0 and bumps only on a SWITCHED (peer-fetched)
      // adoption, so > 0 is exactly "≥1 delivery seen". (The RECONNECT below is NOT baseline-gated
      // —
      // the #197 blind-spot escalation must still break a from-boot all-silent wedge.)
      boolean deliveryBaseline = deliveryEpochNow > 0;
      if (deliveryEpochNow != lastSeenDeliveryEpoch) {
        // A genuine NETWORK delivery landed (SWITCHED, peer-fetched — never a self-forge). Restart
        // BOTH the reconnect streak and the delivery-anchored veto clock; the per-tick publish
        // below
        // then lifts the veto at once (the anchor's drought resets to ~0 ⇒ not past the bar).
        lastSeenDeliveryEpoch = deliveryEpochNow;
        consecutivePartitionFires = 0;
        vetoDeliveryAnchor = stampAt(now, beanTipBlockNoNow);
        vetoAnchorStrongEvidence = false; // F3: a new delivery ends the held evidence
      }
      NetworkDeliveryStamp delivered = lastNetworkDelivery;
      if (delivered == null
          || threads.isEmpty()
          || beanTipBlockNoNow == Long.MIN_VALUE
          || delivered.tipBlockNo() == Long.MIN_VALUE
          || beanTipBlockNoNow < delivered.tipBlockNo()) {
        // (Re)base the drought observation: nothing observed yet, no peers to deliver, no tip to
        // measure self-forges against, or the tip moved below the baseline (a reorg landed — a
        // SWITCHED stamp races this benignly; either write restarts the window).
        lastNetworkDelivery = stampAt(now, beanTipBlockNoNow);
      } else {
        long droughtMillis = now - delivered.atMillis();
        // E53: bean's own appends since the stamp (not tip − stamp height, which counted a
        // network block read mid-adoption), and the bar from what the peers show: a competing
        // chain or frozen peers keep the e⁻⁷ bar; peers holding our blocks need the blind tail.
        long selfForgedInDrought = selfForgedSince(delivered);
        ForgeSyncGate.ForkEvidence evidence =
            networkPartitionSuspected(droughtMillis, selfForgedInDrought, activeSlotsPerSecond)
                ? forkEvidenceSince(delivered)
                : null;
        if (evidence != null
            && networkPartitionSuspected(
                droughtMillis,
                selfForgedInDrought,
                activeSlotsPerSecond,
                evidence.kind().strong())) {
          lastPartitionEvidence = evidence;
          // F3: the fire's evidence belongs to the same delivery drought as the veto anchor (both
          // clocks restart only on a delivery), and the reconnect below drops every fragment, so
          // hold it for the anchor before it is gone.
          vetoAnchorStrongEvidence = holdStrongEvidence(vetoAnchorStrongEvidence, evidence);
          // The reconnect cadence (unchanged): the fire rebases lastNetworkDelivery below, so on a
          // low-density net a single self-curing episode yields at most ONE bar-crossing here — the
          // whole reason the OLD confirm bar (which needed ≥confirmFires SEPARATE rebased-drought
          // fires) never armed the veto. The veto arming is now published from the SEPARATE
          // delivery-anchored clock (which is NOT rebased here), so confirmFires=1 arms on this
          // first
          // bar-crossing and stays armed for the whole ongoing drought.
          consecutivePartitionFires++;
          boolean armedNow =
              partitionVetoArmed(
                  deliveryBaseline, true, consecutivePartitionFires, partitionConfirmFires);
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "[multipeer] PARTITION: no network-delivered block for %ds while our own forges"
                      + " advanced the tip by %d block(s) (~%.1f network blocks expected over the"
                      + " window, 0 seen — self-forges were masking the stall watchdogs'"
                      + " tip-advance reset); evidence: %s; fire #%d/%d%s, forcing reconnect to"
                      + " re-anchor before the solo fork deepens",
                  droughtMillis / 1000,
                  selfForgedInDrought,
                  activeSlotsPerSecond * (droughtMillis / 1000.0) - selfForgedInDrought,
                  evidence.describe(),
                  consecutivePartitionFires,
                  partitionConfirmFires,
                  armedNow
                      ? " (partition CONFIRMED — forge veto armed)"
                      : !deliveryBaseline
                          ? " (first-suspicion, no delivery baseline yet — forge veto not armed)"
                          : " (first-suspicion — reconnecting, forge veto not yet armed)"));
          forceReconnectAll();
          // One recovery per drought window: restart this window, and give the freeze
          // watchdogs a fresh window too so the blunt recoveries never stack within a few ticks.
          lastNetworkDelivery = stampAt(now, beanTipBlockNoNow);
          watchdog.restartWindow(watchdogNow);
          fastPeerAheadWatchdog.restartWindow(watchdogNow);
        }
      }
      // ADOPT-STUCK WATCH (the peers-advance-while-we-cannot-adopt class; the fourth, adopt-keyed
      // watchdog). The three watchdogs above recover DELIVERY droughts — no peer offering, or zero
      // network deliveries while our own forges advance. This one covers the opposite: peers ARE
      // offering a strictly longer VALIDATED chain, but bean cannot ADOPT it (a body-hash
      // VERIFY-FAIL / CANNOT_FETCH), so the adopted tip freezes while the peers advance. A
      // reconnect
      // does NOT help (the same block fails from every peer), so this NEVER escalates a reconnect
      // by
      // default — it raises a loud, distinct alarm and publishes a queryable gauge
      // (§adoptStuckTick).
      adoptStuckTick(
          adoptStuckWatchdog,
          stallTipVersion,
          beanTipBlockNoNow,
          bestPeerBlockNoNow,
          !threads.isEmpty(),
          now);
      // #23 LIVENESS WATCH (self-inflicted starvation; the fifth, mempool-keyed watchdog). All the
      // watchdogs above key on tipVersion / peer deliveries / adopt outcomes; NONE looks at whether
      // the node is BUSY. This one does: when the adopted tip is frozen WHILE the mempool is
      // non-empty (wall-to-wall tx-diffusion), consensus is being starved by our own best-effort
      // serving — the ~57 tx/s flood that froze a leios follow ~305 s. #28 below reaches for fresh
      // deliverers first, at 45 s; this is the later, cheaper-action backstop (ADR-20260817-08). It
      // sheds
      // that load (pauses TxSubmission2 serving via livenessShed) until the tip advances, then
      // resumes. On a quiet net (empty mempool) it can never fire — that case is the drought
      // watchdogs' (§livenessTick). Gated on block evidence, not on elapsed time alone — a bare 75
      // s
      // timer crosses ~110×/day on ordinary mainnet inter-block variance (§livenessCorroborated).
      livenessTick(
          livenessWatchdog,
          stallTipVersion,
          mempoolDepth.getAsInt(),
          beanTipBlockNoNow,
          bestPeerBlockNoNow,
          watchdogNow);
      // #28 (Track B) DELIVERY-DROUGHT WATCH (re-diversify rather than park on silent bearers; the
      // sixth, delivery-keyed watchdog and the ingress-side complement of #23). When the adopted
      // tip is frozen WHILE the node is busy (a non-empty mempool) and NO peer is ahead by height,
      // yet fresh spare peers are reachable, the follow has collapsed toward a thin set of silent
      // bearers while diversity still exists (the ~57 tx/s flood that took a live follow 6-8→2). A
      // spare = a supplied peer we are not already following, not banned, and not in its
      // post-eviction cool-down. On a fire we force the reconcile top-up NOW (reach for the spares
      // within one health tick) — additive only, never a blunt forceReconnectAll, so it can never
      // reconnect-thrash on an ordinary low-density inter-block gap (#177) and does nothing when
      // there are no spares (the genuinely-thin-supply case). Complements #23, which sheds OUR
      // load.
      int connectedNow = threads.size();
      int spareNow = 0;
      for (String candidate : peerSupplier.get()) {
        if (!wanted.containsKey(candidate)
            && !registry.isBanned(candidate)
            && !health.coolingDown(candidate, now)) {
          spareNow++;
        }
      }
      if (deliveryDroughtTick(
          deliveryDroughtWatchdog,
          stallProgress,
          mempoolDepth.getAsInt() > 0,
          // Deliberately the RAW sample, not the FOLLOW-4-filtered one the two reconnect gates take
          // (BEAN-ADR-20260817-07). Here peer-ahead appears NEGATED (`!peerAhead` is a
          // precondition),
          // so the raw sample is the STRICTER input: a transient lead resets this window and
          // suppresses a top-up, whereas filtering would let the gate hold more often and fire
          // MORE.
          peerAhead,
          connectedNow > 0,
          connectedNow,
          spareNow,
          watchdogNow)) {
        // Force the next reconcile cycle (≤ one health tick away) to top up NOW — reaching for the
        // reachable spares — instead of waiting out the reconcile cadence, so a collapsed follow
        // re-diversifies promptly. Purely additive: reconcile only STARTS threads for spares not
        // yet
        // followed; it never tears down a live bearer.
        lastReconcileAtMillis = 0;
      }
      // PARTITION FORGE-VETO PUBLISH (PROBLEM 1 + PROBLEM 2) — re-evaluated EVERY tick, and the
      // SOLE
      // writer of partitionState. Judge the veto from the delivery-anchored clock (reset only on a
      // genuine delivery, above — never by a fire), so once the drought crosses the e⁻⁷ bar the
      // veto
      // stays armed for the WHOLE ongoing partition (first-suspicion → the curing delivery), not
      // just
      // the single fire tick the old set-and-hold caught. Baseline-gated (never arms in cold-boot
      // catch-up) and lifts the instant a delivery resets the anchor. See partitionVetoArmed.
      NetworkDeliveryStamp vetoAnchor = vetoDeliveryAnchor;
      boolean vetoDroughtPastBar = false;
      long vetoDroughtSeconds = 0L;
      long vetoSelfForged = 0L;
      if (deliveryBaseline
          && vetoAnchor != null
          && beanTipBlockNoNow != Long.MIN_VALUE
          && vetoAnchor.tipBlockNo() != Long.MIN_VALUE
          && beanTipBlockNoNow >= vetoAnchor.tipBlockNo()) {
        long vetoDroughtMillis = now - vetoAnchor.atMillis();
        vetoSelfForged = selfForgedSince(vetoAnchor); // E53: own appends, as in the watch above
        vetoDroughtSeconds = vetoDroughtMillis / 1000;
        if (networkPartitionSuspected(vetoDroughtMillis, vetoSelfForged, activeSlotsPerSecond)) {
          // F3: once the anchor has seen strong evidence, hold it until the next network delivery.
          // A PARTITION fire's forceReconnectAll drops every peer fragment; the reconnected peers
          // may show only our own chain for a while, and the veto must not lift on that.
          vetoAnchorStrongEvidence =
              holdStrongEvidence(vetoAnchorStrongEvidence, forkEvidenceSince(vetoAnchor));
          vetoDroughtPastBar =
              networkPartitionSuspected(
                  vetoDroughtMillis,
                  vetoSelfForged,
                  activeSlotsPerSecond,
                  vetoAnchorStrongEvidence);
        }
      }
      boolean vetoArmed =
          partitionVetoArmed(
              deliveryBaseline,
              vetoDroughtPastBar,
              consecutivePartitionFires,
              partitionConfirmFires);
      partitionState =
          vetoArmed
              ? new PartitionState(true, vetoDroughtSeconds, vetoSelfForged)
              : PartitionState.HEALTHY;
      try {
        Thread.sleep(HEALTH_TICK_MILLIS);
      } catch (InterruptedException e) {
        // Nothing in bean interrupts the follow to stop it (the node stops through `running`). A
        // stray interrupt used to `break` here and end the whole follow — ticker and peers — while
        // the node ran on. Absorbed now (cleared, counted, logged); a stop still ends the loop.
        if (!StrayInterrupt.absorb(FOLLOW_LOOP_NAME, running.getAsBoolean())) {
          break;
        }
      }
    }
    // Shutdown: stop the selection ticker, retire every peer, then wait for the threads to drain.
    followLive.set(false);
    selectTicker.interrupt();
    joinQuietly(selectTicker);
    wanted.values().forEach(w -> w.set(false));
    threads.values().forEach(MultiPeerFollower::joinQuietly);
  }

  /**
   * #69 stall recovery: close every live session so each {@link #runPeer}'s blocked read throws and
   * it reconnects — re-anchoring via the multi-point intersect (#67). This breaks a hung read/fetch
   * a peer's keepalive kept from timing out, and (since a hung BlockFetch holds the cross-peer
   * selection monitor) frees the whole follow. The peers stay "wanted"; only the sessions are torn
   * down, so {@code runPeer}'s reconnect loop re-establishes them.
   *
   * <p><b>Scope (a follow-stall reconnect must never kill outbound diffusion).</b> This closes ONLY
   * the entries in {@link #sessions} — the inbound follow-peer ChainSync/BlockFetch sessions. The
   * producer's {@code --relay} EGRESS (the diffusion dial-in to the relay's upstream-listen port,
   * e.g. 192.0.2.10:4003) is a separate {@code RelayUpstreamClient} connection started in {@code
   * FullNodeMain.startRelayClients} on its own virtual thread; it is never registered in this
   * follower, so a follow-stall reconnect leaves the egress untouched (verified by {@code
   * Regression_177_force_reconnect_preserves_egress}). Package-visible so that test can drive it.
   */
  void forceReconnectAll() {
    for (PeerSession s : sessions.values()) {
      try {
        s.close();
      } catch (RuntimeException ignore) {
        // racing runPeer's own teardown — it reconnects regardless
      }
    }
  }

  /**
   * Test seam (Fix 3 egress-scope regression): register {@code session} in the follow {@link
   * #sessions} map as if {@link #runPeer} had connected {@code peer}, so a test can assert {@link
   * #forceReconnectAll} closes exactly the follow-peer sessions and nothing else. Package-visible,
   * test-only — the live path populates {@code sessions} through {@code runPeer}.
   */
  void putSessionForTest(String peer, PeerSession session) {
    sessions.put(peer, session);
  }

  /**
   * Evaluate the adopt-stuck watchdog once against the live follow state, publish the gauge, and —
   * on a fresh fire — raise the loud, distinct alarm (and, opt-in only, take the one-shot
   * reconnect).
   *
   * <p><b>The failure class.</b> Peers advertise + validate a strictly longer chain, but bean
   * cannot ADOPT it (a body-hash VERIFY-FAIL / short fetch surfaced as {@code CANNOT_FETCH}), so
   * the adopted tip freezes while the peers advance past us — the class that stranded a leios
   * producer ~223 blocks behind while the partition (delivery-drought) watchdog reported ZERO
   * fires. It is DISTINCT from every reconnect watchdog: those key on delivery droughts (no peer
   * offering / zero network deliveries), whereas here a longer chain WAS on offer and a reconnect
   * achieves nothing (a validation/codec reject fails identically from every peer, after any
   * restart). So this watchdog <b>does not auto-reconnect</b> by default — an auto-restart on a
   * deterministic reject would only crash-loop; its value is making the state LOUD + observable so
   * it gets investigated.
   *
   * <p>Package-visible so a test can drive it with a synthetic clock after a {@code runPeer}
   * scenario has produced the real inputs (a frozen tip, a peer-ahead validated candidate, a
   * recorded {@code CANNOT_FETCH}).
   *
   * @param ourTipBlockNo our adopted tip block number, or {@link Long#MIN_VALUE} if unknown
   * @param bestPeerBlockNo the best VALIDATED cross-peer candidate block number, or {@code
   *     MIN_VALUE}
   * @param hasPeers whether any follow peer is connected (a frozen tip with none is not
   *     adopt-stuck)
   * @return whether the alarm fired on this tick
   */
  boolean adoptStuckTick(
      AdoptStuckWatchdog wd,
      long tipVersion,
      long ourTipBlockNo,
      long bestPeerBlockNo,
      boolean hasPeers,
      long now) {
    long peerLead =
        (ourTipBlockNo == Long.MIN_VALUE || bestPeerBlockNo == Long.MIN_VALUE)
            ? Long.MIN_VALUE
            : bestPeerBlockNo - ourTipBlockNo;
    // "Adopt is failing" ⇔ the last non-adopting outcome was a recent fetch/verify failure. A
    // correctly-rejected >k deep fork (REJECTED_TOO_DEEP) and a benign KEPT are NOT failures, so
    // the
    // watchdog never fires on a fork we are right to reject — only on a chain we are stuck unable
    // to
    // adopt.
    AdoptOutcomeStamp last = lastAdoptStuckOutcome;
    // C5: a candidate the enforcing ledger gate keeps holding as unjudgeable (HELD_UNJUDGED), or
    // keeps refusing (REJECTED_INVALID) while the tip stays frozen, is a chain we are stuck unable
    // to adopt as well: under enforce, a false divergence on the honest chain would otherwise stall
    // with only the throttled STUCK line.
    boolean adoptFailing =
        hasPeers
            && last != null
            && (last.outcome() == ChainSelection.Outcome.CANNOT_FETCH
                || last.outcome() == ChainSelection.Outcome.HELD_UNJUDGED
                || last.outcome() == ChainSelection.Outcome.REJECTED_INVALID)
            && now - last.atMillis() <= ADOPT_STUCK_OUTCOME_STALENESS_MILLIS;
    boolean fired = wd.stuck(tipVersion, peerLead, adoptFailing, now);
    boolean peerMeaningfullyAhead =
        peerLead != Long.MIN_VALUE && peerLead >= ADOPT_STUCK_LEAD_THRESHOLD;
    if (fired) {
      publishAndAlarmAdoptStuck(wd, ourTipBlockNo, bestPeerBlockNo, peerLead, last, now);
    } else if (!peerMeaningfullyAhead || !adoptFailing) {
      // Healthy / recovered / quiet / caught-up — clear any prior stuck flag so the gauge reflects
      // current health (mirrors the delivery-stamp re-base). While the condition is still building
      // (peer ahead + failing, window not yet elapsed) leave the prior state untouched.
      AdoptStuckState prev = adoptStuckState;
      if (prev != null && prev.stuck()) {
        adoptStuckState =
            new AdoptStuckState(
                false,
                now,
                ourTipBlockNo,
                bestPeerBlockNo,
                0L,
                last == null ? null : last.outcome(),
                last == null ? "" : last.peer());
      }
    }
    return fired;
  }

  /**
   * Publish the stuck gauge and print the loud, distinct adopt-stuck alarm (never partition
   * wording).
   */
  private void publishAndAlarmAdoptStuck(
      AdoptStuckWatchdog wd,
      long ourTipBlockNo,
      long bestPeerBlockNo,
      long peerLead,
      AdoptOutcomeStamp last,
      long now) {
    long stuckMillis = wd.stuckForMillis(now);
    long ourSlot = chainDbTipView().map(SelectView::slot).orElse(-1L);
    long peersAhead =
        registry.candidateTips().values().stream().filter(v -> v.blockNo() > ourTipBlockNo).count();
    ChainSelection.Outcome lastOutcome = last == null ? null : last.outcome();
    String lastPeer = last == null ? "?" : last.peer();
    adoptStuckState =
        new AdoptStuckState(
            true, now, ourTipBlockNo, bestPeerBlockNo, stuckMillis, lastOutcome, lastPeer);
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "🚨 [multipeer] ADOPT-STUCK: tip FROZEN at block %d (slot %d) for %ds while %d peer(s)"
                + " advertise a validated chain up to block %d (+%d ahead) that we CANNOT ADOPT"
                + " (last outcome=%s via %s) — this needs INVESTIGATION (likely a validation/codec"
                + " reject a reconnect cannot fix), NOT a reconnect",
            ourTipBlockNo,
            ourSlot,
            stuckMillis / 1000,
            peersAhead,
            bestPeerBlockNo,
            peerLead,
            lastOutcome,
            lastPeer));
  }

  /**
   * #23 Evaluate the <b>liveness</b> watchdog once against the live follow state, publish the
   * gauge, and — on a fresh fire — raise the loud, distinct liveness alarm and SHED best-effort
   * tx-diffusion; on recovery, release the shed and resume diffusion.
   *
   * <p><b>The failure class.</b> The adopted tip stops advancing WHILE the node is busy diffusing
   * (a non-empty mempool driving wall-to-wall TxSubmission2 serving) — consensus starved by
   * best-effort work, not by any network-delivery problem. A ~50 tx/s flood wedged a live leios
   * producer this way (tip + mempool frozen ~90 s, a restart was needed) while NEITHER the
   * delivery-drought watchdogs ({@link FollowStallWatchdog} / partition) nor {@link
   * AdoptStuckWatchdog} (peers-ahead-but-cannot-adopt) fired. This is the missing THIRD class, and
   * its action is unique: pause the load rather than reconnect or merely alarm.
   *
   * <p><b>Guardrails (each a test).</b> It fires only when {@code busy} (mempool non-empty) has
   * held with the adopted tip frozen past the window: a tip advancing under load never fires (the
   * watchdog resets on a tipVersion change), and an idle / quiet net (empty mempool) never fires
   * (that quiet-frozen case belongs to the delivery-drought watchdogs — the three never mask each
   * other). The shed is reversible: the instant the tip advances (or the mempool drains) it is
   * released and diffusion resumes. And it is conservative by default — a follow wiring no shed
   * controller alarms + gauges but throttles nothing.
   *
   * <p>Package-visible so a test can drive it directly with a synthetic clock (the exact pattern
   * the adopt-stuck / partition regressions use — the timing math is identical at test speed).
   *
   * <p><b>The block-evidence gate (2026-08-12).</b> The window alone is not a detector: with a
   * permanently non-empty mempool a 75 s timer crosses on ordinary mainnet inter-block variance
   * ~110×/day (the measured 93-102/day plateau). So a fire additionally requires {@link
   * #livenessCorroborated} — a peer provably ahead by height (blocks exist we have not adopted: the
   * #23 shape, at the original 75 s latency), or a blockless freeze long enough to be implausible
   * at this network's density (the never-wedge backstop, ≈240 s at f=0.05). An uncorroborated
   * window is suppressed without spending the watchdog's re-arm, so evidence arriving later fires
   * at once.
   *
   * <p><b>The peer-ahead sample is filtered here (BEAN-ADR-20260817-07).</b> A lead of one tick or
   * less is the ordinary adoption lag at a gap close, not evidence, so this method applies the same
   * {@link #peerAheadPersisted} filter #177 applies to the identical signal and passes the FILTERED
   * sample to the gate. Subtractive only: it can remove fires, never add one.
   *
   * @param wd the (per-follow) liveness watchdog state machine
   * @param tipVersion the current adopted-tip version ({@code ChainDb.tipVersion()})
   * @param mempoolDepthNow the current mempool tx count (the "busy" signal; {@code > 0} ⇒ busy)
   * @param ourTipBlockNo bean's adopted tip block number ({@link Long#MIN_VALUE} if none)
   * @param bestPeerBlockNo the highest validated cross-peer candidate ({@link Long#MIN_VALUE} if
   *     none) — the same non-inflatable signal #177 and {@link #stallResponse} read
   * @param now the monotonic watchdog clock ({@link #watchdogNowMillis}), not the wall clock
   * @return whether the alarm fired on this tick
   */
  boolean livenessTick(
      LivenessWatchdog wd,
      long tipVersion,
      int mempoolDepthNow,
      long ourTipBlockNo,
      long bestPeerBlockNo,
      long now) {
    boolean busy = mempoolDepthNow > 0;
    // BEAN-ADR-20260817-07: consume the peer-ahead signal FILTERED, exactly as #177 consumes it
    // (FOLLOW-4). The raw sample goes true at the close of every ordinary block gap for the
    // duration
    // of the adoption lag (a header arrived, we have not adopted it yet: ~0.1-1 s), and a 4 s
    // health
    // tick lands inside that lag often enough to have cost ~3-27 spurious sheds/day. Requiring the
    // lead to hold across two consecutive ticks means it must persist ≥ one full tick period, which
    // the adoption lag never does, while a genuinely sustained lead still corroborates one tick
    // later.
    boolean peerAheadNow =
        currentPerasSnapshot().isEmpty()
            ? peerAheadByHeight(ourTipBlockNo, bestPeerBlockNo)
            : weightedPeerAheadCache; // MEDIUM-1
    boolean peerAheadForAFullTick = peerAheadPersisted(peerAheadNow, prevLivenessPeerAhead);
    prevLivenessPeerAhead = peerAheadNow;
    boolean corroborated =
        livenessCorroborated(peerAheadForAFullTick, wd.stalledForMillis(now), activeSlotsPerSecond);
    boolean fired = wd.stalled(tipVersion, busy, corroborated, now);
    if (fired) {
      // A self-inflicted stall: tip frozen while busy, past the window. Engage the shed
      // (idempotent)
      // and publish + alarm. The shed is what breaks the starvation loop — with new tx-serving
      // paused, the node stops spending on diffusion and can make consensus progress again.
      livenessShedTipVersion = tipVersion; // the frozen tip we are engaging against
      boolean newlyShedding = livenessShed != null && livenessShed.engage(now);
      publishAndAlarmLiveness(wd, tipVersion, mempoolDepthNow, newlyShedding, now);
      return true;
    }
    // Not firing this tick. If the shed is currently engaged, RELEASE it the moment consensus
    // recovers — the tip advanced past the frozen version we engaged on, or the mempool drained so
    // there is no load left to shed. This is the reversibility guardrail: diffusion resumes as soon
    // as the node is healthy again, so the shed can never become a permanent throttle.
    if (livenessShed != null && livenessShed.shedding()) {
      boolean tipAdvanced = tipVersion != livenessShedTipVersion;
      if ((tipAdvanced || !busy) && livenessShed.release()) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "✅ [liveness] consensus recovered (tip advanced=%b, mempool depth=%d) — RESUMING"
                    + " tx-diffusion after %d shed engagement(s)",
                tipAdvanced, mempoolDepthNow, livenessShed.engagements()));
        livenessState = new LivenessState(false, false, now, tipVersion, mempoolDepthNow, 0L);
      }
    }
    return false;
  }

  /**
   * #23 Publish the liveness gauge and print the loud, distinct liveness alarm (never adopt-stuck /
   * partition wording — the three classes must stay unambiguous in the logs).
   */
  private void publishAndAlarmLiveness(
      LivenessWatchdog wd, long tipVersion, int mempoolDepthNow, boolean newlyShedding, long now) {
    long stalledMillis = wd.stalledForMillis(now);
    boolean shedding = livenessShed != null && livenessShed.shedding();
    livenessState =
        new LivenessState(true, shedding, now, tipVersion, mempoolDepthNow, stalledMillis);
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "🚨 [liveness] consensus stalled %ds with a non-empty mempool (%d tx) — %s tx-diffusion"
                + " (tip frozen, node busy diffusing; distinct from a delivery-drought or an"
                + " adopt-stuck)",
            stalledMillis / 1000,
            mempoolDepthNow,
            livenessShed == null ? "would SHED (no shed controller wired)" : "SHEDDING"));
    if (newlyShedding) {
      // One-time detail on the transition into shedding (subsequent re-fires keep the alarm above).
      LOG.log(
          System.Logger.Level.WARNING,
          "🚨 [liveness] tx-diffusion SHED engaged — pausing outbound TxSubmission2 serving until"
              + " the tip advances");
    }
  }

  /**
   * #28 (Track B) the pure delivery-drought-while-busy gate: bean is following peers ({@code
   * hasPeers}) and is BUSY (a non-empty mempool driving diffusion) yet NO peer is ahead of us by
   * height ({@code !peerAhead} — so #177's fast peer-ahead reconnect does not apply) while fresh
   * spare peers are reachable to connect ({@code spareCount > 0}). This is exactly the follow-stall
   * dump's state: parked on a thin set of silent bearers with demand present and fresh deliverers
   * reachable, having collapsed below the health {@code minKeep}. Requiring {@code spareCount > 0}
   * makes every fire ACTIONABLE — there is somewhere to re-diversify to — and keeps it silent on a
   * healthy steady state already connected to every available peer, where a frozen tip is a normal
   * low-density inter-block gap, not a stall (the #177 anti-thrash invariant). Pure, so the
   * decision is unit-testable.
   */
  static boolean deliveryDroughtWhileBusy(
      boolean hasPeers, boolean busy, boolean peerAhead, int spareCount) {
    return hasPeers && busy && !peerAhead && spareCount > 0;
  }

  /**
   * #28 (Track B) evaluate the delivery-drought-while-busy watchdog once against the live follow
   * state, publish the gauge, and — on a fresh fire — raise the loud, distinct alarm and signal the
   * follow loop to force a re-diversifying top-up (reach for the available spares).
   *
   * <p><b>The failure class.</b> The adopted tip stops advancing while the node is busy diffusing
   * (a non-empty mempool) and NO peer is ahead by height, yet fresh spares are reachable — the
   * follow has collapsed toward a thin set of silent bearers with diversity still available. A live
   * ~57 tx/s flood left a leios producer following only 2 (of 6–8) peers, both parked on the wire
   * waiting for deliveries that stopped, while the network advanced ~8 blocks it never saw. NONE of
   * the existing watchdogs re-diversifies here: #177 keys on a peer being AHEAD (there is none —
   * the silent bearers' candidate tips are frozen too), and #23 sheds OUR load without touching the
   * peer set. This is the missing sixth class — the ingress-side complement of #23.
   *
   * <p><b>Action: additive top-up only, never a blunt reconnect.</b> On a fire the loop forces the
   * reconcile top-up NOW so the follow reaches for the available spares within a health tick,
   * rather than waiting out the reconcile cadence — but it never {@link #forceReconnectAll()}.
   * Adding a spare can only IMPROVE diversity; it can never tear down a working (or merely quiet)
   * bearer, so unlike a blunt reconnect it cannot reconnect-thrash on an ordinary low-density
   * inter-block gap (the #177 lesson). The {@code spareCount > 0} gate in {@link
   * #deliveryDroughtWhileBusy} makes it fire ONLY when there is something to re-diversify to; on
   * the genuinely-thin testnet (no spares) it stays silent and takes no action — bean cannot
   * diversify to peers that do not exist.
   *
   * <p>Package-visible so a test can drive it directly with a synthetic clock (the exact pattern
   * the liveness / adopt-stuck regressions use).
   *
   * @param wd the (per-follow) delivery-drought watchdog state machine (a {@link
   *     FollowStallWatchdog}, reused like #177's fast watchdog)
   * @param tipVersion the current adopted-tip version ({@code ChainDb.tipVersion()})
   * @param busy whether the node is under diffusion load (a non-empty mempool)
   * @param peerAhead whether a peer is ahead of us by height ({@link #peerAheadByHeight})
   * @param hasPeers whether any follow peer is connected
   * @param connectedCount the connected follow-peer count (for the gauge/alarm)
   * @param spareCount the number of reachable fresh spares not currently followed (banned/cooling
   *     excluded)
   * @param now the monotonic watchdog clock ({@link #watchdogNowMillis}), not the wall clock
   * @return whether a re-diversifying top-up should be forced this tick
   */
  boolean deliveryDroughtTick(
      FollowStallWatchdog wd,
      long tipVersion,
      boolean busy,
      boolean peerAhead,
      boolean hasPeers,
      int connectedCount,
      int spareCount,
      long now) {
    boolean gate = deliveryDroughtWhileBusy(hasPeers, busy, peerAhead, spareCount);
    // Reuse the FollowStallWatchdog state machine (like #177's fast watchdog): it fires once the
    // gate has held continuously past the window, then re-arms — so a sustained drought forces a
    // re-diversify at most once per window (no top-up storm), and any gate change (tip advanced,
    // spares connected, a peer went ahead) resets the window.
    boolean fired = wd.stalled(tipVersion, gate, now);
    if (fired) {
      deliveryDroughtState =
          new DeliveryDroughtState(true, now, tipVersion, connectedCount, spareCount);
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🚨 [multipeer] DELIVERY-DROUGHT: tip frozen while busy with %d peer(s) connected, no"
                  + " peer ahead, and %d fresh spare(s) reachable — re-diversifying the follow set"
                  + " (reaching for the spares) rather than parking on silent bearers (the"
                  + " ingress-side complement of #23's shed of OUR outbound load)",
              connectedCount, spareCount));
      return true;
    }
    // Not firing this tick. If a prior drought was published, clear it the moment the gate no
    // longer
    // holds — the tip advanced, the spares were connected (re-diversified), or a peer surfaced
    // ahead
    // — so the gauge reflects current health (mirrors the liveness / adopt-stuck gauge-clear). This
    // is the reversibility guardrail: the drought signal can never stick after diversity recovers.
    DeliveryDroughtState prev = deliveryDroughtState;
    if (prev != null && prev.droughty() && !gate) {
      deliveryDroughtState =
          new DeliveryDroughtState(false, now, tipVersion, connectedCount, spareCount);
    }
    return false;
  }

  /**
   * One reconcile step: start a {@link #runPeer} thread for each brand-new desired peer, keep every
   * still-desired peer armed (covers a re-select while its thread is mid-drain — same thread, no
   * gap, never two sessions for one peer), signal departed peers to stop, and reap exited threads
   * so a peer can later be re-selected with a fresh thread. The start/stop decision is the pure
   * {@link #delta}; this wraps it with thread lifecycle. The threaded loop is exercised by the
   * (owner-gated) soak, like the live mux path.
   */
  private void reconcile(
      Set<String> desired,
      Map<String, AtomicBoolean> wanted,
      Map<String, Thread> threads,
      BooleanSupplier running) {
    // #130: drop banned peers (wrong network) from the desired set so ledger-peer churn never
    // (re)starts a thread for one — otherwise a re-selected cross-network relay would spawn a fresh
    // peer thread every reconcile only to exit immediately on the runPeer ban guard.
    if (desired.stream().anyMatch(registry::isBanned)) {
      desired =
          desired.stream()
              .filter(p -> !registry.isBanned(p))
              .collect(Collectors.toCollection(LinkedHashSet::new));
    }
    Delta d = delta(wanted.keySet(), desired);
    for (String peer : d.toStart()) {
      AtomicBoolean w = new AtomicBoolean(true);
      wanted.put(peer, w);
      // #64: a fresh peer starts HOT when the split is off (every peer consumes — byte-identical);
      // when --warm-pool is on it starts WARM and the post-reconcile recompute promotes the best
      // hotTarget. computeIfAbsent so a re-selected peer keeps its existing flag (no thrash).
      AtomicBoolean h = hotFlags.computeIfAbsent(peer, k -> new AtomicBoolean(!warmPool));
      threads.put(
          peer,
          Thread.ofVirtual()
              .name("peer-" + peer)
              // WS78: per-connection. runPeer reconnects on a RuntimeException; an Error ends
              // this peer thread, and its try-with-resources closes the session. Fork selection and
              // the sink apply on this thread halt the node on an Error instead (see
              // selectAndMaybeSwitch, ReorgCoordinator).
              .uncaughtExceptionHandler(
                  PeerThreadFailures.endsConnection("peer-follow", peer, () -> {}))
              .start(() -> runPeer(peer, () -> running.getAsBoolean() && w.get(), h::get)));
    }
    // Re-arm every still-desired peer already present (it may have been signalled to stop on a
    // prior cycle but not yet exited; a fresh selection keeps its existing thread following).
    for (String peer : desired) {
      AtomicBoolean w = wanted.get(peer);
      if (w != null) {
        w.set(true);
      }
    }
    for (String peer : d.toStop()) {
      AtomicBoolean w = wanted.get(peer);
      if (w != null) {
        w.set(false);
      }
      // Close the live session to UNBLOCK the peer thread's in-flight read. runPeer parks in
      // session.requestNext() (a blocking ChainSync read that can wait up to the mux read timeout,
      // ~77s) and only re-checks the wanted flag between reads, so a stop signal alone leaves the
      // thread alive — and counted in `threads.size()` — for up to that long. At a high churn rate
      // (e.g. --ledger-peers 25 re-selecting every 60s) stopped threads then pile up faster than
      // they are reaped, the connection set grows without bound, and the follow loop is starved
      // until the chain wedges (observed live). Closing throws in requestNext → runPeer's try-with-
      // resources tears the session down and the thread exits this cycle, capping the active set
      // near the desired count. Best-effort: a null/already-closed session just exits on the flag.
      PeerSession s = sessions.get(peer);
      if (s != null) {
        try {
          s.close();
        } catch (RuntimeException ignore) {
          // already closing / racing runPeer's own teardown — the wanted flag still ends it
        }
      }
    }
    threads
        .entrySet()
        .removeIf(
            e -> {
              if (e.getValue().isAlive()) {
                return false;
              }
              // The thread has exited (retired or banned). Drop its registry slot + stale candidate
              // fragment so it stops counting against maxPeers and stops influencing fork choice,
              // and clear its wanted flag so a later re-selection starts a fresh thread.
              registry.remove(e.getKey());
              wanted.remove(e.getKey());
              hotFlags.remove(e.getKey()); // #64: drop the hot flag on teardown
              lastServedAtMillis.remove(e.getKey()); // #76: drop the delivery stamp on teardown
              tipDelivery.forget(e.getKey()); // Incr 1: drop the tip-delivery reading on teardown
              consecutiveCannotFetch.remove(e.getKey());
              return true;
            });
    // Observability: surface each rotation so the churn is visible in the node log (operators need
    // to see the followed set turning over). Quiet when a cycle is a no-op (steady state).
    if (!d.toStart().isEmpty() || !d.toStop().isEmpty()) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "[multipeer] churn: +%d -%d → following %d peer(s); start=%s stop=%s",
              d.toStart().size(), d.toStop().size(), threads.size(), d.toStart(), d.toStop()));
    }
  }

  /**
   * The pure churn decision: which peers to start (in {@code desired}, not yet {@code active}) and
   * which to stop (in {@code active}, no longer {@code desired}). Insertion-ordered so tests are
   * deterministic. Package-visible for direct unit testing.
   */
  static Delta delta(Set<String> active, Set<String> desired) {
    Set<String> toStart = new LinkedHashSet<>();
    for (String peer : desired) {
      if (!active.contains(peer)) {
        toStart.add(peer);
      }
    }
    Set<String> toStop = new LinkedHashSet<>();
    for (String peer : active) {
      if (!desired.contains(peer)) {
        toStop.add(peer);
      }
    }
    return new Delta(toStart, toStop);
  }

  /** The peers to start and to stop for one reconcile step (see {@link #delta}). */
  record Delta(Set<String> toStart, Set<String> toStop) {}

  /**
   * SHADOW-stage peer-selection governor: compute the governor's would-be action from a snapshot of
   * the live follow loop, <b>without changing anything about live peer selection</b>. Returns the
   * computed {@link ShadowGovernor.Decision} when {@code mode == SHADOW} (else empty — a complete
   * no-op for OFF). Package-visible + pure w.r.t. live state (it takes copies, never a live
   * set/map/registry reference), so it can <em>structurally</em> never alter live selection — the
   * non-invasiveness property the safety tests assert. The whole computation is wrapped in a
   * swallow-everything guard: a shadow exception is the caller's problem to log, never the follow
   * loop's to crash on (the exception-isolation property). The caller (the reconcile cycle) logs
   * the returned decision; OFF callers skip both the compute and the log.
   *
   * @param desired this cycle's ledger-peer sample (the live {@code peerSupplier.get()})
   * @param connected the peers with a live session right now (the live {@code sessions} keys)
   * @param localRoots the configured root/seed peers ({@code --peers}) — never demoted/forgotten
   * @param tipBlockNo each connected peer's candidate-tip block number (freshness)
   * @param servedAtMillis each peer's last adopted-run delivery time (recency)
   * @param rtt the per-peer RTT signal (smoothed nanos)
   */
  static Optional<ShadowGovernor.Decision> shadowDecision(
      PeerGovernorMode mode,
      Set<String> desired,
      Set<String> connected,
      Set<String> localRoots,
      Map<String, Long> tipBlockNo,
      Map<String, Long> servedAtMillis,
      RttView rtt) {
    if (mode == PeerGovernorMode.OFF) {
      return Optional
          .empty(); // OFF: no compute, no log, zero overhead. SHADOW/FLAG/ENFORCE compute.
    }
    try {
      return Optional.of(
          ShadowGovernor.shadow(
              snapshotOf(desired, connected, localRoots, tipBlockNo, servedAtMillis, rtt),
              shadowTargets(desired.size())));
    } catch (RuntimeException shadowFailure) {
      logShadowFailure(shadowFailure);
      return Optional.empty();
    }
  }

  /**
   * #64: as {@link #shadowDecision(PeerGovernorMode, Set, Set, Set, Map, Map, RttView)} but rank by
   * the supplied {@link PeerMetrics} (bean's REAL {@link MutablePeerMetrics}: failures +
   * delivery/fetch recency) instead of the freshness/RTT proxy. The production FLAG/ENFORCE trim
   * ({@code governorAct}) and the SHADOW log ({@code shadowTick}) use this so the decision reflects
   * which peers actually serve/fetch us the chain, not just their momentary tip lag. The {@code
   * tipBlockNo}/{@code servedAtMillis}/{@code rtt} inputs still populate the snapshot (for the
   * mapped state) but no longer drive the ranking — {@code quality} does.
   */
  static Optional<ShadowGovernor.Decision> shadowDecision(
      PeerGovernorMode mode,
      Set<String> desired,
      Set<String> connected,
      Set<String> localRoots,
      Map<String, Long> tipBlockNo,
      Map<String, Long> servedAtMillis,
      RttView rtt,
      PeerMetrics quality) {
    if (mode == PeerGovernorMode.OFF) {
      return Optional
          .empty(); // OFF: no compute, no log, zero overhead. SHADOW/FLAG/ENFORCE compute.
    }
    try {
      return Optional.of(
          ShadowGovernor.shadow(
              snapshotOf(desired, connected, localRoots, tipBlockNo, servedAtMillis, rtt),
              shadowTargets(desired.size()),
              quality));
    } catch (RuntimeException shadowFailure) {
      logShadowFailure(shadowFailure);
      return Optional.empty();
    }
  }

  /**
   * Build the detached governor snapshot, materialising the RTT signal into a plain map (so a
   * throwing {@link RttView} surfaces inside the caller's guard) over a copy of the peer universe —
   * only peers we actually have are queried. All inputs are copied by the {@link
   * ShadowGovernor.Snapshot} record, so the result shares no live state.
   */
  private static ShadowGovernor.Snapshot snapshotOf(
      Set<String> desired,
      Set<String> connected,
      Set<String> localRoots,
      Map<String, Long> tipBlockNo,
      Map<String, Long> servedAtMillis,
      RttView rtt) {
    Map<String, Double> rttNanos = new HashMap<>();
    for (String p : connected) {
      OptionalDouble v = rtt.smoothedNanos(p);
      if (v.isPresent()) {
        rttNanos.put(p, v.getAsDouble());
      }
    }
    return new ShadowGovernor.Snapshot(
        desired, connected, localRoots, tipBlockNo, rttNanos, servedAtMillis);
  }

  /** Log a swallowed shadow-compute failure (advisory + best-effort; never reaches the loop). */
  private static void logShadowFailure(RuntimeException shadowFailure) {
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "[peer-governor] shadow computation failed (swallowed, live selection unaffected): %s",
            shadowFailure));
  }

  /**
   * #64: the SINGLE governor-decision builder used by BOTH the SHADOW log ({@link #shadowTick}) and
   * the FLAG/ENFORCE act ({@link #governorAct}) — so the two never drift. It reads {@code hot} (the
   * realised consuming set = the registry's candidate-tip keys) and {@code connected} (the held
   * sessions) in ONE pass, maps {@code active = hot} / {@code established = connected}, and ranks
   * by the real {@link #peerMetrics}. With {@code --warm-pool} OFF every connected peer consumes,
   * so {@code hot == connected} and the targets are the legacy {@code desired.size()}-scaled ones —
   * the decision is byte-identical to the pre-split path. ON, {@code active = hotTarget <
   * established = warmTarget} makes the over-active {@code DemoteHot} fire against the HOT set by
   * quality. Returns empty for OFF (no compute) or a swallowed compute failure (already logged);
   * never throws.
   *
   * @param protectedRoots the peers the governor must never demote/forget — passed as the mapped
   *     state's local roots (configured {@code --peers} for the shadow log; that ∪ the big-ledger
   *     backbone for the act path).
   */
  private Optional<ShadowGovernor.Decision> governorDecision(
      PeerGovernorMode mode, Set<String> desired, Set<String> protectedRoots) {
    if (mode == PeerGovernorMode.OFF) {
      return Optional.empty(); // OFF: no compute, no log, zero overhead.
    }
    try {
      Set<String> connected = Set.copyOf(sessions.keySet());
      // The consuming (hot) set is the registry's candidate-tip keys. Off the split, every
      // connected
      // peer consumes ⇒ hot == connected (active == established, the legacy mapping).
      Set<String> hot = warmPool ? Set.copyOf(registry.candidateTips().keySet()) : connected;
      Map<String, Long> tipBlockNo = peerTipHeights();
      Map<String, Long> served = new HashMap<>(lastServedAtMillis);
      Map<String, Double> rttNanos = new HashMap<>();
      for (String p : connected) {
        OptionalDouble v = rttView.smoothedNanos(p);
        if (v.isPresent()) {
          rttNanos.put(p, v.getAsDouble());
        }
      }
      ShadowGovernor.Snapshot snap =
          new ShadowGovernor.Snapshot(
              desired, connected, hot, protectedRoots, tipBlockNo, rttNanos, served);
      PeerSelectionTargets targets =
          warmPool ? warmPoolTargets(hotTarget) : shadowTargets(desired.size());
      return Optional.of(ShadowGovernor.shadow(snap, targets, peerMetrics));
    } catch (RuntimeException shadowFailure) {
      logShadowFailure(shadowFailure);
      return Optional.empty();
    }
  }

  /**
   * The SHADOW-stage reconcile hook: gather a snapshot of the live loop, compute the governor's
   * would-be decision ({@link #shadowDecision}), and LOG it beside what the live path did this
   * cycle. Called from {@link #follow(Supplier, BooleanSupplier, long)} AFTER the live {@code
   * reconcile} (so the live decision has already happened and is unaffected) and only when {@code
   * mode == SHADOW}. Reads only thread-safe / snapshot views — {@code sessions.keySet()}, {@code
   * registry.candidateTips()}, the {@code lastServedAtMillis} map, the {@code rttView} — and never
   * touches {@code selectionMonitor} or any live set. The whole body is additionally guarded so a
   * gather-time failure cannot escape into the loop.
   *
   * @param desired this cycle's desired set (already filtered + reconciled by the caller)
   * @param localRoots the configured roots
   * @param liveActive the live active peer count this cycle (for the comparison log)
   * @param evictedThisWindow how many peers the fast-evict dropped this window (for the log)
   * @param nowMillis the wall clock (for the quiescent-log throttle)
   */
  private void shadowTick(
      Set<String> desired,
      Set<String> localRoots,
      int liveActive,
      int evictedThisWindow,
      long nowMillis) {
    try {
      // #64: log what the REAL-metric-driven governor would do (the same ranking FLAG/ENFORCE acts
      // on), via the SAME governorDecision builder the act path uses — so the shadow preview can
      // never drift from what FLAG/ENFORCE would actually do. Warm/hot-aware (active=hot) when on.
      Optional<ShadowGovernor.Decision> decision =
          governorDecision(PeerGovernorMode.SHADOW, desired, localRoots);
      if (decision.isEmpty()) {
        return; // a swallowed shadow failure (already logged) — nothing to report
      }
      ShadowGovernor.Decision d = decision.get();
      boolean hasAction = d.action().isPresent();
      // Log every non-empty would-be action; throttle the quiescent ("nothing to do") summary so
      // SHADOW does not spam a line every ~60 s in steady state.
      if (hasAction) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "[peer-governor] shadow: would %s | live kept active=%d (evicted %d this window)",
                d.describe(), liveActive, evictedThisWindow));
      } else if (nowMillis - lastQuiescentShadowLogMillis >= SHADOW_QUIESCENT_LOG_MILLIS) {
        lastQuiescentShadowLogMillis = nowMillis;
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "[peer-governor] shadow: quiescent (live path within governor targets) | active=%d",
                liveActive));
      }
    } catch (RuntimeException ignored) {
      // Belt-and-braces: shadowDecision already guards the compute; this guards the gather/log so a
      // shadow failure can NEVER disrupt the follow loop. shadowDecision logs the compute failure.
    }
  }

  /**
   * peer-governor FLAG/ENFORCE: compute the governor's decision over the live snapshot and APPLY
   * its over-target demotion to {@code desired} — trim the connect-all set toward the active
   * target, shedding the lowest-quality peers (the governor never demotes local roots, nor — once
   * wired — big-ledger backbone peers). This is the live behaviour change vs SHADOW (which only
   * logs). FLAG runs alongside the independent health-evict (a backstop); ENFORCE treats the
   * governor as authoritative (evict stays as a hard safety net). A governor failure is swallowed →
   * falls back to connect-all (returns {@code desired} unchanged), so a governor bug can never
   * strand the loop.
   */
  private Set<String> governorAct(Set<String> desired) {
    try {
      // #59: the trim must never shed the configured roots OR the big-ledger backbone — fold both
      // into the governor's protected localRoots (the governor never demotes a local root). #64:
      // computed by the SAME governorDecision builder the SHADOW log uses (no predict/act drift),
      // ranking by the REAL metric (peerMetrics) so the shed picks the genuinely worst.
      Set<String> protectedRoots = protectedRoots(shadowLocalRoots, bigLedgerView.get());
      Optional<ShadowGovernor.Decision> decision =
          governorDecision(peerGovernorMode, desired, protectedRoots);
      Set<String> trimmed = governorTrim(desired, decision);
      if (trimmed.size() != desired.size()) {
        int activeTarget =
            (warmPool ? warmPoolTargets(hotTarget) : shadowTargets(desired.size())).active();
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "[peer-governor] %s: shed %d over-target peer(s) by quality → keeping %d (active"
                    + " target ~%d)",
                peerGovernorMode == PeerGovernorMode.ENFORCE ? "enforce" : "flag",
                desired.size() - trimmed.size(),
                trimmed.size(),
                activeTarget));
      }
      return trimmed;
    } catch (RuntimeException e) {
      // Defence in depth: shadowDecision already swallows compute failures, but the gather/log must
      // not strand the loop either — fall back to connect-all (the un-trimmed desired set).
      LOG.log(
          System.Logger.Level.WARNING,
          String.format("[peer-governor] act failed (swallowed, fell back to connect-all): %s", e));
      return desired;
    }
  }

  /**
   * #59: the set the FLAG/ENFORCE trim must never shed — the configured local roots ∪ the current
   * big-ledger backbone. Passed as the governor's {@code localRoots} (which {@link
   * PeerSelectionGovernor} excludes from the over-active {@code DemoteHot} candidates), so the
   * backbone survives the trim even when it ranks lowest by quality. Package-visible + pure so the
   * union is testable without the loop.
   */
  static Set<String> protectedRoots(Set<String> localRoots, Set<String> bigLedger) {
    Set<String> out = new LinkedHashSet<>(localRoots);
    out.addAll(bigLedger);
    return out;
  }

  /**
   * Pure: apply the governor's would-be {@code DemoteHot} to a desired set — return {@code desired}
   * minus the shed peers (the lowest-quality over-target peers the governor chose). Any other
   * action (PromoteCold / quiescent / empty / a swallowed failure) leaves {@code desired}
   * unchanged: in bean's flat connect-all model the sampled set already provides promotion, so the
   * governor's net live effect IS the over-target trim. Package-visible + pure so a test drives it
   * without the loop.
   */
  static Set<String> governorTrim(Set<String> desired, Optional<ShadowGovernor.Decision> decision) {
    if (decision.isEmpty() || decision.get().action().isEmpty()) {
      return desired;
    }
    if (!(decision.get().action().get() instanceof PeerSelectionAction.DemoteHot demote)) {
      return desired; // only DemoteHot trims the live active set in the flat connect-all model
    }
    Set<String> shed = decision.get().peers(demote.peers()); // reverse-map PeerAddress → host:port
    if (shed.isEmpty()) {
      return desired;
    }
    Set<String> trimmed = new LinkedHashSet<>(desired);
    trimmed.removeAll(shed);
    return trimmed;
  }

  // --- #64 warm/hot split (Stage 2) ------------------------------------------

  /** #64 warm/hot: peers with a held session right now (connected ⊇ hot). For tests/inspection. */
  Set<String> connectedPeers() {
    return Set.copyOf(sessions.keySet());
  }

  /**
   * Sessions open now (the 📶 sync status line) — and the F3 liveness input of the forge-side
   * no-delivery veto ({@link ForgeSyncGate.DeliveryDroughtView#connectedPeerCount}): peers present
   * RIGHT NOW, never a sticky ever-observed flag.
   */
  @Override
  public int connectedPeerCount() {
    return sessions.size();
  }

  /**
   * #64: recompute which connected peers should be HOT (consume) vs WARM (hold + diffuse) and flip
   * their {@link #hotFlags}. Runs each reconcile when {@code --warm-pool} is on. Pins the connected
   * roots + big-ledger backbone hot, fills the rest up to {@code hotTarget} by quality ({@link
   * #hotSelection}), then rotates one warm peer in as a scout ({@link #scoutRotate}). Self-guarded:
   * a recompute hiccup leaves the flags as-is rather than stranding the loop. Single-threaded
   * (reconcile loop), so reading sessions/registry without extra locking is safe.
   */
  private void recomputeHotSet() {
    try {
      Set<String> connected = Set.copyOf(sessions.keySet());
      if (connected.isEmpty()) {
        return;
      }
      Set<String> pinned = protectedRoots(shadowLocalRoots, bigLedgerView.get());
      Set<String> currentHot = currentHotPeers();
      Map<String, Long> tips = peerTipHeights();
      Set<String> newHot =
          hotSelection(connected, currentHot, pinned, tips, this::rttNanosFor, hotTarget);
      newHot = scoutRotate(newHot, connected, pinned, tips, this::rttNanosFor);
      for (String p : connected) {
        AtomicBoolean h = hotFlags.get(p);
        if (h != null) {
          h.set(newHot.contains(p));
        }
      }
    } catch (RuntimeException recomputeFailure) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[multipeer] warm/hot recompute failed (swallowed, flags unchanged): %s",
              recomputeFailure));
    }
  }

  /** The peers whose hot flag is currently set (the realised intent, not the registry). */
  private Set<String> currentHotPeers() {
    Set<String> hot = new LinkedHashSet<>();
    hotFlags.forEach(
        (p, h) -> {
          if (h.get()) {
            hot.add(p);
          }
        });
    return hot;
  }

  /** The smoothed RTT (nanos) for a peer via the shared {@link RttView} (empty when unknown). */
  private OptionalDouble rttNanosFor(String peer) {
    return rttView.smoothedNanos(peer);
  }

  /**
   * #64: the pure, deterministic hot-set pick. From {@code connected}, choose which peers run HOT
   * (consume our fork choice) vs hold WARM. Invariants:
   *
   * <ul>
   *   <li>every {@code pinned} peer that is connected is ALWAYS hot — configured roots + the
   *       big-ledger backbone (a forged block must reach the fast-propagating core; they are never
   *       starved);
   *   <li>the remaining hot slots up to {@code hotTarget} are filled with the best-ranked connected
   *       peers: a peer with a known candidate tip (already consuming) outranks one without; among
   *       those, the freshest (highest blockNo) first; then lower RTT; then a currently-hot peer
   *       (stickiness, to avoid hot↔warm thrash); then the peer string (a stable, total tiebreak).
   * </ul>
   *
   * The result is {@code ⊆ connected}; {@code |result| = min(hotTarget, |connected|)} unless the
   * pinned set forces more. Package-visible + pure ⇒ unit-testable without the loop.
   */
  static Set<String> hotSelection(
      Set<String> connected,
      Set<String> currentHot,
      Set<String> pinned,
      Map<String, Long> tipBlockNo,
      Function<String, OptionalDouble> rttNanos,
      int hotTarget) {
    LinkedHashSet<String> hot = new LinkedHashSet<>();
    // 1. pin connected roots + big-ledger backbone — always hot, never starved.
    for (String p : connected) {
      if (pinned.contains(p)) {
        hot.add(p);
      }
    }
    // 2. fill the rest up to hotTarget by quality (best-first).
    Comparator<String> bestFirst = hotRank(currentHot, tipBlockNo, rttNanos);
    List<String> rest = connected.stream().filter(p -> !hot.contains(p)).sorted(bestFirst).toList();
    for (String p : rest) {
      if (hot.size() >= hotTarget) {
        break;
      }
      hot.add(p);
    }
    return hot;
  }

  /** Best-first ranking for the hot pick: freshness ≫ RTT ≫ stickiness ≫ stable string order. */
  private static Comparator<String> hotRank(
      Set<String> currentHot,
      Map<String, Long> tipBlockNo,
      Function<String, OptionalDouble> rttNanos) {
    // R5-S2-14: one comparator lambda — primary: a peer with a known tip (consuming) before one
    // without; among known, higher first. Secondary: lower RTT first (unknown RTT ranks after any
    // known — treated as +∞). Tertiary: a currently-hot peer first (stickiness — avoid
    // demote/re-promote thrash). Finally stable string order.
    return (a, b) -> {
      int c =
          Long.compare(
              tipBlockNo.getOrDefault(b, Long.MIN_VALUE),
              tipBlockNo.getOrDefault(a, Long.MIN_VALUE));
      if (c != 0) {
        return c;
      }
      c =
          Double.compare(
              rttNanos.apply(a).orElse(Double.POSITIVE_INFINITY),
              rttNanos.apply(b).orElse(Double.POSITIVE_INFINITY));
      if (c != 0) {
        return c;
      }
      c = Integer.compare(currentHot.contains(a) ? 0 : 1, currentHot.contains(b) ? 0 : 1);
      if (c != 0) {
        return c;
      }
      return a.compareTo(b);
    };
  }

  /**
   * #64 scout rotation: a WARM peer never ChainSyncs, so it never reveals a candidate tip and could
   * rank last forever ({@code risk 1}, warm-pool freshness blindness). Each recompute promote ONE
   * warm, non-pinned peer (round-robin by stable order) into the hot set in place of the
   * lowest-ranked non-pinned hot peer, so every warm peer is periodically sampled. A no-op when no
   * warm peer exists, or when every hot peer is pinned (nothing to give up). Loop-private (mutates
   * {@link #scoutCursor}, touched only by the single reconcile thread).
   */
  private Set<String> scoutRotate(
      Set<String> hot,
      Set<String> connected,
      Set<String> pinned,
      Map<String, Long> tipBlockNo,
      Function<String, OptionalDouble> rttNanos) {
    List<String> warm =
        connected.stream().filter(p -> !hot.contains(p)).sorted(Comparator.naturalOrder()).toList();
    if (warm.isEmpty()) {
      return hot; // nothing to scout — every connected peer is already hot
    }
    // The swap victim is the worst-ranked NON-pinned hot peer (pinned peers are never given up).
    // R5-S2-14: max() on the best-first rank — no intermediate sorted list.
    Optional<String> victim =
        hot.stream().filter(p -> !pinned.contains(p)).max(hotRank(hot, tipBlockNo, rttNanos));
    if (victim.isEmpty()) {
      return hot; // all hot peers are pinned — keep the scout warm this cycle
    }
    String scout = warm.get((int) Math.floorMod(scoutCursor++, warm.size()));
    LinkedHashSet<String> out = new LinkedHashSet<>(hot);
    out.remove(victim.get()); // worst-ranked hot non-pinned peer
    out.add(scout);
    return out;
  }

  /** #136: how to respond to a watchdog-detected stall — see {@link #stallResponse}. */
  enum StallResponse {
    /** A peer is genuinely ahead of us (a real fetch-stall): reconnect to re-anchor the read. */
    RECONNECT_PEER_AHEAD,
    /**
     * A quiet stall (no peer ahead) that PERSISTED past the preserve window: reconnect as the
     * never-wedge fallback. Preserving alone can wedge the node when the top-up brings no fresh
     * peers (observed live: stuck &gt;30 min, {@code churn: +0 -N … start=[]}) — so a sustained
     * quiet freeze must still fall back to the blunt recovery rather than hold diffusion forever.
     */
    RECONNECT_ESCALATED,
    /** A quiet stall within the preserve window: keep the diffusion duplexes, await fresh peers. */
    PRESERVE_DIFFUSION
  }

  /**
   * #136: preserve diffusion for this many consecutive quiet-stall windows before escalating to a
   * blunt reconnect. 1 ⇒ hold the first ~{@code STALL_RECOVERY_MILLIS} window (long enough for a
   * transient quiet stall to self-recover via a fresh peer — live stalls recovered in &lt;100 s),
   * then fall back. Bounds any wedge to ~2 windows.
   */
  static final int STALL_PRESERVE_QUIET_WINDOWS = 1;

  /**
   * #136: the pure stall-response decision. When the #69 watchdog sees the tip frozen &gt;150 s, a
   * blunt {@link #forceReconnectAll()} is warranted if a peer is genuinely <b>ahead</b> of our tip
   * — blocks we should be fetching but are stuck on (a real fetch-stall a reconnect re-anchors).
   * When every connected peer is caught up to us — a quiet network or a uniformly poor/wedged peer
   * set, the common case (see {@code chainsync-stall-rca.md}) — reconnecting the same peers gets
   * nothing new and only tears down our outbound diffusion duplexes ({@code N2nDuplex} per
   * connection), so a forge landing right after lands <b>0-pull → born-orphan</b>. So on the
   * <em>first</em> quiet window we {@link StallResponse#PRESERVE_DIFFUSION} and let the periodic
   * reconcile + #88 health-evict bring fresh peers. But preserving <em>indefinitely</em> wedges the
   * node when no fresh peers arrive ({@code start=[]}) and none ever surfaces a higher tip — so
   * once the same frozen tip has survived {@link #STALL_PRESERVE_QUIET_WINDOWS} windows we {@link
   * StallResponse#RECONNECT_ESCALATED} (the never-wedge fallback). {@code consecutiveQuietStalls}
   * is the count of consecutive watchdog fires on the current frozen tip (reset when the tip
   * advances). Order-independent over the candidate tips.
   */
  static StallResponse stallResponse(
      long ourTipBlockNo, Collection<Long> candidateTipBlockNos, int consecutiveQuietStalls) {
    return stallResponse(ourTipBlockNo, candidateTipBlockNos, consecutiveQuietStalls, 0.0);
  }

  /**
   * The PRESERVE_DIFFUSION stall diagnosis. mithril-boot-stall (2026-11-18): it used to say "all N
   * peer(s) caught up to us" whenever no candidate was ahead, which is also what an EMPTY registry
   * reads as — every peer refused (hash-only anchor), held, or silent. On a fresh snapshot boot six
   * hours behind it told the operator the node was caught up. Only peers with a candidate chain can
   * be caught up; with none, say so.
   */
  static String preserveDiffusionStallLine(long frozenSeconds, int peerThreads, int withCandidate) {
    if (withCandidate == 0) {
      return String.format(
          "[multipeer] STALL: tip frozen >%ds and none of the %d peer(s) offers a candidate chain"
              + " — NOT caught up: nothing to compare (refused, held or silent; the 📶 sync line"
              + " names why) — preserving diffusion, awaiting fresh peers (no blanket reconnect)",
          frozenSeconds, peerThreads);
    }
    return String.format(
        "[multipeer] STALL: tip frozen >%ds but all %d peer(s) with a candidate chain (of %d)"
            + " caught up to us — preserving diffusion, awaiting fresh peers (no blanket"
            + " reconnect)",
        frozenSeconds, withCandidate, peerThreads);
  }

  /**
   * #197: how many expected-but-unseen blocks over the stall window refute the "quiet network"
   * hypothesis. At 7 the zero-block probability is (1−f)^(window/slot) ≈ e^−7 ≈ 0.09% — on the live
   * nets (f=0.05, 1 s slots, 150 s window ⇒ 7.5 expected) a genuinely quiet window occurs ~2×/day,
   * each costing one cheap reconnect, while a real wedge is caught 150 s earlier. A net whose
   * expectation is below the bar (or unknown, 0.0) keeps the #136 preserve-first response — the
   * #177 anti-thrash lesson (never blunt-reconnect on a plausible ordinary gap).
   */
  static final double QUIET_IMPLAUSIBLE_EXPECTED_BLOCKS = 7.0;

  /**
   * #197: is a zero-block stall window statistically implausible on this network — i.e. the
   * watchdog-detected freeze cannot be explained as a quiet network? Pure, so the response policy
   * is unit-testable ({@code Regression_197_dense_net_quiet_stall_first_fire_reconnect}).
   */
  static boolean quietWindowImplausible(double expectedBlocksInWindow) {
    return expectedBlocksInWindow >= QUIET_IMPLAUSIBLE_EXPECTED_BLOCKS;
  }

  /**
   * The evidence bar an action must clear when it is taken <b>blind</b> — with no positive evidence
   * that any peer holds something we lack. 12 expected-but-unseen blocks ⇒ {@code P(zero) = e⁻¹² ≈
   * 6.1e-6} per window; against mainnet's ~4300 inter-block gaps/day that is ~0.03 chance fires/day
   * (one per ~34 days), versus the ~2/day the e⁻⁷ bar admits.
   *
   * <p><b>Why higher than {@link #QUIET_IMPLAUSIBLE_EXPECTED_BLOCKS} (2026-08-12 mainnet
   * review).</b> The e⁻⁷ bar is calibrated for the partition watch, which is ALREADY gated on
   * positive evidence (bean's own forges advanced the tip through the delivery drought) and so
   * needs only to rule out a quiet net. A blind blunt reconnect / diffusion shed has no such gate:
   * it is applied to a window SELECTED for being empty, where "0 blocks seen" carries no
   * information, so it must clear the base rate on its own. It did not: on mainnet {@code f × 150 s
   * = 7.5 ≥ 7.0} was a CONSTANT, the escalation was unconditional, and 26 of 27 fires over 8 days
   * were ordinary 154-217 s gaps whose next block was minted 1-64 s after the reconnect had already
   * torn down every warm bearer.
   */
  static final double BLIND_RECOVERY_EXPECTED_BLOCKS = 12.0;

  /**
   * How many blocks the network was expected to produce over the freeze we have <b>actually
   * observed</b> — the evidence a blind recovery is judged on.
   *
   * <p>The stall watchdog restarts its window on every fire, so {@code consecutiveStallWindows}
   * consecutive fires on the SAME frozen tip prove the tip has been frozen for at least that many
   * {@link #STALL_RECOVERY_MILLIS} windows (an external {@code restartWindow} only ever delays a
   * fire, so this is a strict lower bound — the estimate can never overstate the evidence).
   *
   * <p>This is the fix for the #197 base-rate defect: the response used to be judged on {@code f ×
   * STALL_RECOVERY_MILLIS}, a per-network CONSTANT that carried no information about the event and
   * made the escalation unconditional wherever it happened to sit above the bar. Scaling with the
   * observed freeze makes the evidence grow with the event, exactly as a likelihood must.
   *
   * <p>Density unknown ({@code activeSlotsPerSecond ≤ 0}, the default) ⇒ 0.0, i.e. no evidence at
   * all — preserving the pre-#197 behaviour bit-for-bit on a net whose density bean does not know.
   */
  static double expectedBlocksInFrozenWindow(
      int consecutiveStallWindows, double activeSlotsPerSecond) {
    if (activeSlotsPerSecond <= 0.0 || consecutiveStallWindows <= 0) {
      return 0.0;
    }
    return activeSlotsPerSecond * (consecutiveStallWindows * (STALL_RECOVERY_MILLIS / 1000.0));
  }

  /**
   * Is a blind recovery — one taken with no peer provably ahead — warranted by the observed
   * blockless freeze alone? Judged against {@link #BLIND_RECOVERY_EXPECTED_BLOCKS}. Pure, so the
   * policy is unit-testable ({@code Regression_197_mainnet_quiet_stall_not_a_constant}).
   */
  static boolean blindRecoveryWarranted(double expectedBlocksInFrozenWindow) {
    return expectedBlocksInFrozenWindow >= BLIND_RECOVERY_EXPECTED_BLOCKS;
  }

  /**
   * Which arm of {@link #stallResponse} actually decided a {@link
   * StallResponse#RECONNECT_ESCALATED} — the answer an operator reading the escalation log needs
   * (BEAN-ADR-20260817-17).
   */
  enum EscalationCause {
    /**
     * The density arm alone: the observed blockless freeze is implausible at this network's density
     * and the freeze has NOT yet outlived the #136 preserve window. This is the only case in which
     * the #197 recalibration changes an outcome.
     */
    DENSITY_IMPLAUSIBLE,
    /**
     * The #136 count alone: the frozen tip outlived {@link #STALL_PRESERVE_QUIET_WINDOWS} windows
     * while the density evidence stayed below the bar (or the density is unknown).
     */
    QUIET_WINDOWS_PERSISTED,
    /**
     * Both arms hold, so the reconnect is over-determined and the density evidence decided
     * <b>nothing</b> — the freeze count alone would have escalated identically. This is the case on
     * every f=0.05 bean network, and the log must say so rather than credit the predicate.
     */
    OVER_DETERMINED
  }

  /**
   * Attribute an escalation to the arm that decided it. Pure, so the log's honesty is
   * unit-testable.
   *
   * <p><b>Why this exists.</b> The escalation log used to select its wording with {@code
   * blindRecoveryWarranted(expectedBlocksInWindow)} alone, so whenever the density arm happened to
   * be true it printed "quiet implausible …" and credited the density evidence — even when the #136
   * window count had already made the same decision. On the four bean networks that is
   * <em>always</em> the case, and the consequence is worse than cosmetic: the {@code ", no fresh
   * peers"} wording is unreachable at f=0.05, so the one reason an operator could act on is the one
   * never printed.
   *
   * <p><b>The density arm is inert on every bean network.</b> With {@link
   * #STALL_PRESERVE_QUIET_WINDOWS} = 1, {@link #BLIND_RECOVERY_EXPECTED_BLOCKS} = 12 and {@link
   * #STALL_RECOVERY_MILLIS} = 150 s, {@code expectedBlocksInFrozenWindow(n, f) = 150 f n}:
   *
   * <ul>
   *   <li>{@code n = 1} at f=0.05 ⇒ 7.5 &lt; 12, density false, count false ⇒ PRESERVE.
   *   <li>{@code n ≥ 2} at f=0.05 ⇒ density true, but {@code n > 1} is true too ⇒ OVER_DETERMINED.
   * </ul>
   *
   * The arms therefore agree for every n, and diverge only at {@code n = 1} when {@code f ≥ 0.08},
   * which no bean network uses (all four run f = 0.05). The arm is kept rather than deleted because
   * it IS load-bearing on a denser net and the #197 regressions pin that behaviour; what is fixed
   * is the claim the log made about it. Deleting it would have been the alternative, and would have
   * required deleting those dense-net assertions — the wrong trade for a predicate that is dormant,
   * not wrong.
   *
   * @param consecutiveQuietStalls consecutive watchdog fires on the current frozen tip
   * @param expectedBlocksInFrozenWindow see {@link #expectedBlocksInFrozenWindow}
   * @throws IllegalArgumentException if neither arm holds — then the response is PRESERVE_DIFFUSION
   *     and there is no escalation to attribute
   */
  static EscalationCause escalationCause(
      int consecutiveQuietStalls, double expectedBlocksInFrozenWindow) {
    boolean density = blindRecoveryWarranted(expectedBlocksInFrozenWindow);
    boolean persisted = consecutiveQuietStalls > STALL_PRESERVE_QUIET_WINDOWS;
    if (density && persisted) {
      return EscalationCause.OVER_DETERMINED;
    }
    if (density) {
      return EscalationCause.DENSITY_IMPLAUSIBLE;
    }
    if (persisted) {
      return EscalationCause.QUIET_WINDOWS_PERSISTED;
    }
    throw new IllegalArgumentException(
        "no escalation to attribute: neither arm holds (windows="
            + consecutiveQuietStalls
            + ", expected="
            + expectedBlocksInFrozenWindow
            + ")");
  }

  /**
   * #23 (recalibrated 2026-08-12): is a frozen-and-busy liveness window corroborated by block
   * evidence — i.e. does the frozen adopted tip mean anything at all?
   *
   * <p><b>The defect this closes.</b> The liveness watchdog was a bare {@link
   * #LIVENESS_STALL_WINDOW_MILLIS} elapsed-time timer. Mainnet adopted-block gaps are exponential
   * with a 20.209 s mean (measured over 28 552 runs; observed {@code P(gap ≥ 75 s) = 0.02494} vs
   * modelled 0.02445), so a producer whose mempool is never empty crosses the window {@code
   * Σ⌊gap/75 s⌋ = 738} times over 6.678 days — 110.5/day, matching the 93-102/day plateau actually
   * observed. Raising the threshold cannot fix it: ~1 false positive/day needs {@code T ≈ 170 s},
   * above the 90 s incident the watchdog exists for.
   *
   * <p><b>Two independent corroborations, either of which suffices.</b>
   *
   * <ul>
   *   <li><b>Positive evidence</b> — a peer has been ahead BY HEIGHT ({@link #peerAheadByHeight})
   *       for at least one full health tick ({@link #peerAheadPersisted}), so a block provably
   *       EXISTS that we have not adopted. That is the #23 failure shape itself (consensus starved
   *       by our own tx-serving while the network moves on) and it keeps the original 75 s latency.
   *       It is also strictly stronger than a bare timer here, because #177 has already
   *       force-reconnected on a sustained peer-ahead at 45 s — so a peer STILL ahead at 75 s while
   *       our tip is frozen is anomalous by construction.
   *       <p><b>The one-tick filter is load-bearing (BEAN-ADR-20260817-07).</b> This arm used to
   *       read the RAW sample under the claim that it "cannot fire on an ordinary gap: during one
   *       there is no block for any peer to be ahead with". That is false, and the correction is
   *       twelve lines of the same loop away: at the CLOSE of an ordinary gap a peer IS ahead by
   *       height for the duration of the adoption lag (~0.1-1 s), which is exactly why #177 filters
   *       the identical signal. A 4 s tick landing inside that lag cost ~3-27 spurious sheds/day.
   *       The filter is purely subtractive — {@code peerAheadPersisted(now, prev)} implies {@code
   *       now} — so it can only ever remove fires, never add one.
   *   <li><b>Statistical evidence</b> — the blockless freeze has become implausible at this
   *       network's density ({@link #blindRecoveryWarranted}: 12 expected blocks, ≈240 s at
   *       f=0.05). This is the never-wedge backstop for a stall so total that the peers' candidate
   *       tips froze with it, where no peer can ever look ahead. Density unknown ⇒ this path is off
   *       and only positive evidence can fire, exactly as the other density-gated watchdogs behave.
   *       <p><b>This — not the positive arm — is what covers the recorded #23 incident
   *       (BEAN-ADR-20260817-08).</b> Its RCA ({@code
   *       lode/research/performance/follow-stall-under-diffusion-load.md}) records zero
   *       RollForwards on the 2 connected bearers, so no peer was ever ahead by height and the ~305
   *       s freeze was detected here, at ~240 s. The 75 s latency is deliberately NOT restored for
   *       that shape: it would mean firing on the window alone whenever no peer is ahead, i.e. the
   *       110/day rule this gate exists to replace. The RCA's own remedy is the right one — #28's
   *       delivery-drought watchdog covers that exact state (busy, no peer ahead, fresh spares
   *       reachable) at 45 s with an ADDITIVE top-up, so the fast path belongs to the cheap action
   *       and #23 stays the late backstop.
   * </ul>
   *
   * <p>Pure, so the gate is unit-testable ({@code Regression_23_liveness_requires_block_evidence}).
   *
   * @param ourTipBlockNo bean's adopted tip block number, or {@link Long#MIN_VALUE} if none
   * @param bestPeerBlockNo the highest validated cross-peer candidate, or {@link Long#MIN_VALUE}
   * @param frozenMillis how long the adopted tip has been continuously frozen while busy
   * @param activeSlotsPerSecond the network's block density, or {@code ≤ 0} when unknown
   */
  static boolean livenessCorroborated(
      long ourTipBlockNo, long bestPeerBlockNo, long frozenMillis, double activeSlotsPerSecond) {
    return livenessCorroborated(
        peerAheadByHeight(ourTipBlockNo, bestPeerBlockNo), frozenMillis, activeSlotsPerSecond);
  }

  /**
   * As above, but taking the peer-ahead evidence as an already-FILTERED sample. This is the form
   * the live loop must use: {@link #livenessTick} passes {@link #peerAheadPersisted}, so a lead
   * that has not survived a full health tick is not evidence (BEAN-ADR-20260817-07). The 4-argument
   * overload evaluates the RAW sample and is kept for the pure unit tests of the two arms — the
   * same raw-vs-live split {@link LivenessWatchdog#stalled(long, boolean, long)} uses for its
   * window.
   *
   * @param peerAheadPersisted a peer has been ahead by height for at least one full health tick
   * @param frozenMillis how long the adopted tip has been continuously frozen while busy
   * @param activeSlotsPerSecond the network's block density, or {@code ≤ 0} when unknown
   */
  static boolean livenessCorroborated(
      boolean peerAheadPersisted, long frozenMillis, double activeSlotsPerSecond) {
    if (peerAheadPersisted) {
      return true;
    }
    if (activeSlotsPerSecond <= 0.0 || frozenMillis <= 0) {
      return false;
    }
    return blindRecoveryWarranted(activeSlotsPerSecond * (frozenMillis / 1000.0));
  }

  /**
   * Partition watch (the self-forge blind spot): is a <b>network-delivery drought</b> of {@code
   * droughtMillis} — zero peer-fetched blocks adopted — statistically implausible on this network,
   * given that bean itself forged {@code selfForgedInDrought} blocks over the same window?
   *
   * <p><b>Chosen approach.</b> The #197 math judges zero observed blocks against the expected count
   * {@code activeSlotsPerSecond × window}; a partitioned <em>producer</em> needs that expectation
   * computed over NETWORK blocks only, i.e. scaled by {@code (1 − ourElectionShare)} — but bean's
   * share is not statically known. Instead it is estimated live from the window itself: on a
   * healthy net bean's own forges are its share of the total, so <b>expected network blocks ≈
   * expected total − our own forges in the window</b> ({@code E[S] = share × f × W} makes {@code
   * f×W − S} an unbiased estimate of {@code (1−share)×f×W}). This is self-calibrating across the
   * whole share range with no new config: a ~30% leios producer crosses the e⁻⁷ bar at ~200 s of
   * zero deliveries; a sole/majority producer on a tiny devnet forges ≈ the full density itself, so
   * the network expectation stays ≈ 0 and the watch never fires on its legitimately-quiet peers.
   *
   * <p><b>Gating.</b> Density unknown ({@code activeSlotsPerSecond ≤ 0}, the default) ⇒ never —
   * mirroring #197's opt-in, so a sparse/unknown net can never false-fire. {@code
   * selfForgedInDrought < 1} ⇒ never: with no self-forge the tip is genuinely frozen and the proven
   * #69/#136/#177/#197 machinery owns recovery — this predicate covers ONLY the masked regime those
   * watchdogs cannot see (their tip-advance reset is exactly the blind spot). Judged by the same
   * {@link #quietWindowImplausible} e⁻⁷ bar as #197. Pure, so the decision is unit-testable ({@code
   * Regression_partition_self_forge_watchdog_blindness}).
   */
  static boolean networkPartitionSuspected(
      long droughtMillis, long selfForgedInDrought, double activeSlotsPerSecond) {
    return networkPartitionSuspected(
        droughtMillis, selfForgedInDrought, activeSlotsPerSecond, true);
  }

  /**
   * E53: {@link #networkPartitionSuspected(long, long, double)} with the bar set by the peers'
   * evidence ({@link ForgeSyncGate#classifyDrought}). {@code strongEvidence} (a competing chain, or
   * peers frozen at or below the stamp height) keeps the e⁻⁷ bar ({@link
   * #QUIET_IMPLAUSIBLE_EXPECTED_BLOCKS}); peers that hold our own blocks with no competing chain
   * are judged on the blind tail ({@link #BLIND_RECOVERY_EXPECTED_BLOCKS}). At f=0.05 and one
   * self-forge that is 160 s versus 260 s: a natural Poisson gap after our own block no longer
   * reads as a partition, while a frozen follow or a fork still does at the old bar.
   */
  static boolean networkPartitionSuspected(
      long droughtMillis,
      long selfForgedInDrought,
      double activeSlotsPerSecond,
      boolean strongEvidence) {
    if (activeSlotsPerSecond <= 0.0 || selfForgedInDrought < 1) {
      return false;
    }
    double expectedNetworkBlocks =
        activeSlotsPerSecond * (droughtMillis / 1000.0) - selfForgedInDrought;
    return strongEvidence
        ? quietWindowImplausible(expectedNetworkBlocks)
        : blindRecoveryWarranted(expectedNetworkBlocks);
  }

  /**
   * As {@link #stallResponse(long, Collection, int)} but with the network-density evidence (#197):
   * {@code expectedBlocksInFrozenWindow} is the block count the network was expected to produce
   * over the freeze we have <b>observed so far</b> ({@link #expectedBlocksInFrozenWindow}). When
   * that expectation clears the blind-recovery bar ({@link #blindRecoveryWarranted}), a
   * no-peer-ahead stall is a WEDGE, not quiet — the live Cause-B shape: every followed peer's
   * ChainSync silent from the same instant, keepalives alive, the candidate tips frozen WITH the
   * stall so no peer can ever look "ahead" — and the response escalates to the (proven-effective)
   * blunt reconnect at once. {@code 0.0} (unknown density) keeps the pre-#197 preserve-first
   * behaviour bit-for-bit.
   *
   * <p><b>2026-08-12 recalibration.</b> The caller used to pass {@code f × STALL_RECOVERY_MILLIS} —
   * a per-network constant, so on mainnet ({@code 0.05 × 150 = 7.5 ≥ 7.0}) this branch was taken on
   * EVERY first fire and the #136 preserve-first path was unreachable. It cost ~3.4 blunt
   * reconnects a day against ordinary 154-217 s inter-block gaps. Two changes fix it: the evidence
   * now scales with the observed freeze, and a blind recovery must clear {@link
   * #BLIND_RECOVERY_EXPECTED_BLOCKS} rather than the partition watch's e⁻⁷ bar.
   *
   * <p><b>And the arm is now DORMANT on every bean network (BEAN-ADR-20260817-17).</b> The
   * recalibration succeeded so completely that at f = 0.05 the density arm can no longer change an
   * outcome: it is false on the first window (7.5 &lt; 12) and, from the second window on, the #136
   * count has already escalated. It first diverges at {@code n = 1} with {@code f ≥ 0.08}, which no
   * bean network uses. Keep reading it as a dense-net safeguard, not as the thing deciding the live
   * escalations — {@link #escalationCause} is what the log must consult so that distinction reaches
   * the operator.
   */
  static StallResponse stallResponse(
      long ourTipBlockNo,
      Collection<Long> candidateTipBlockNos,
      int consecutiveQuietStalls,
      double expectedBlocksInFrozenWindow) {
    boolean peerAheadEvidence = false;
    for (long candidate : candidateTipBlockNos) {
      if (candidate > ourTipBlockNo) {
        peerAheadEvidence = true; // a peer has blocks beyond our tip
        break;
      }
    }
    return stallResponse(peerAheadEvidence, consecutiveQuietStalls, expectedBlocksInFrozenWindow);
  }

  /**
   * As above, but taking the peer-ahead evidence as an already-FILTERED sample — the form the live
   * loop drives (BEAN-ADR-20260817-07). The loop passes {@link #peerAheadPersisted}, so a lead that
   * has not survived a full health tick cannot take {@link StallResponse#RECONNECT_PEER_AHEAD} and
   * with it the blunt {@link #forceReconnectAll()}. That matters more here than on the #23 path: at
   * the close of an ordinary gap a header has arrived and is not yet adopted, and this gate's
   * action tears down every warm bearer — including the outbound diffusion duplexes a forge needs —
   * precisely while that block is being fetched.
   *
   * <p><b>Rate, derived rather than asserted.</b> Mainnet crosses this 150 s window {@code 4 275 ×
   * P(gap ≥ 150 s) = 2.56×/day}, but a fire can only land inside the adoption lag when the window
   * elapses DURING it — {@code P(150 s < gap ≤ 154 s) = 1.07e-4} — times the {@code lag/tick ≈
   * 0.125} chance the tick samples the lag at all: <b>~0.06 spurious blunt reconnects/day, one per
   * ~17 days</b>. Two orders of magnitude rarer than the #23 sheds the same raw signal cost
   * (3-27/day), because #23's 75 s window re-arms repeatedly inside a long gap whereas this one
   * fires once and then escalates on the count. Small — but the action is the expensive one: on a σ
   * ≈ 0.0000855 producer with ~1 elected slot per 5-day epoch, one torn-down diffusion set near an
   * elected slot is a lost block.
   *
   * <p>Detection of a genuine stall is untouched: a sustained lead still reads {@code
   * RECONNECT_PEER_AHEAD} here (and #177 has already reconnected on it at 45 s, 105 s earlier), and
   * the quiet-stall arms below are unchanged. The collection-taking overload keeps evaluating the
   * raw sample and is the pure form the #136/#197 unit tests drive.
   */
  static StallResponse stallResponse(
      boolean peerAheadEvidence, int consecutiveQuietStalls, double expectedBlocksInFrozenWindow) {
    if (peerAheadEvidence) {
      return StallResponse.RECONNECT_PEER_AHEAD; // a peer has blocks beyond our tip — real stall
    }
    // #197 (recalibrated 2026-08-12): zero blocks over the freeze we have ACTUALLY OBSERVED — not
    // over a fixed window — refutes the quiet-network hypothesis once the expectation clears the
    // blind-recovery bar. Then this is the all-peers ChainSync wedge (or a total upstream outage;
    // either way only a reconnect helps, and it is proven cheap + effective), so escalate without
    // waiting for the #136 window count. Below the bar the freeze is indistinguishable from an
    // ordinary inter-block gap and the blunt recovery would be a false positive.
    if (blindRecoveryWarranted(expectedBlocksInFrozenWindow)) {
      return StallResponse.RECONNECT_ESCALATED;
    }
    // All caught up to us (quiet). Preserve the first window(s); escalate once it persists so a
    // no-fresh-peers freeze can never wedge the node (the d650e668 regression).
    return consecutiveQuietStalls > STALL_PRESERVE_QUIET_WINDOWS
        ? StallResponse.RECONNECT_ESCALATED
        : StallResponse.PRESERVE_DIFFUSION;
  }

  /**
   * BEAN-ADR-20260817-20: the clock the tip-freeze watchdog WINDOWS are measured on — monotonic, so
   * a window is a duration and not a difference between two wall-clock readings.
   *
   * <p><b>The hazard this closes.</b> Every watchdog window used {@code
   * System.currentTimeMillis()}. That is tolerable for a bare timer and is not for {@link
   * #livenessCorroborated}, which converts the elapsed value into a <em>statistical claim about the
   * network</em>: a forward NTP step of ≥ 240 s with a non-empty mempool makes {@code f ×
   * frozenSeconds ≥ 12} true and logs a 240 s consensus stall that never happened, engaging the
   * shed. A backward step is the mirror image — it disarms the 75 s #23 window and the 150 s stall
   * watchdog for its duration. This repository has already lost an epoch's block to wall-clock
   * gating (#201), and the txsub2 path is the in-repo model to copy ({@code TxIngestActivity} takes
   * {@code System::nanoTime}).
   *
   * <p><b>Scope, and what deliberately still uses the wall clock.</b> The four tip-freeze windows
   * (#69/#136, #177, #23, #28) are driven entirely from the follow loop, so moving them is
   * self-contained. Two clocks are NOT moved here:
   *
   * <ul>
   *   <li>the partition watch and its forge-veto anchor, because {@code
   *       NetworkDeliveryStamp.atMillis} is written from the peer threads AND read by {@link
   *       ForgeSyncGate#aheadOnPrivateFork} against a caller-supplied wall-clock now — a forge-veto
   *       contract that has to move in one piece, with its own tests;
   *   <li>{@link AdoptStuckWatchdog}, whose tick compares the same wall-clock {@code
   *       AdoptOutcomeStamp} written by the peer threads. Its action is an alarm, never a
   *       reconnect, so a clock step misreports rather than misacts.
   * </ul>
   *
   * <p>Log stamps stay on the wall clock, which is what they are for. No expression mixes the two:
   * the loop keeps {@code now} for stamps and logs and {@code watchdogNow} for windows, and nothing
   * subtracts one from the other.
   */
  static long watchdogNowMillis() {
    return System.nanoTime() / 1_000_000L;
  }

  /**
   * #177 (recalibrated): is a peer provably ahead of bean BY HEIGHT — the highest validated
   * cross-peer candidate block number strictly exceeds bean's adopted tip block number? True only
   * when both heights are known and the peer's is strictly greater. {@link Long#MIN_VALUE} for
   * either (no adopted tip yet / no peer candidate yet) ⇒ false — the fast peer-ahead stall path
   * stays off (the generic 150 s watchdog still backstops), and this is the "network 0" state where
   * a frozen tip is a normal low-density inter-block gap, not a stall. Reads the same validated
   * candidate a liar's unvalidatable headers cannot inflate ({@link #maxBlockNo}). Pure, so the
   * fast-stall decision is unit-testable in the regression suite.
   */
  static boolean peerAheadByHeight(long beanTipBlockNo, long bestPeerBlockNo) {
    if (beanTipBlockNo == Long.MIN_VALUE || bestPeerBlockNo == Long.MIN_VALUE) {
      return false;
    }
    return bestPeerBlockNo > beanTipBlockNo;
  }

  /**
   * FOLLOW-4 (2026-07-13 review §A): whether the fast peer-ahead watchdog may fire this tick — a
   * peer is ahead BY HEIGHT ({@link #peerAheadByHeight}) NOW <em>and was also ahead on the previous
   * tick</em>. The #177 watchdog measured the frozen window over time but sampled peer-ahead
   * instantaneously, so once the window had elapsed a single tick landing in the
   * header-arrived-but-not-yet-adopted gap (~0.1-1 s, far shorter than the {@link
   * #HEALTH_TICK_MILLIS} tick) fired the blunt {@link #forceReconnectAll()} — tearing down every
   * follow + diffusion session exactly during the height race. Requiring peer-ahead on two
   * consecutive ticks means the peer must be ahead for ≥ one tick period, filtering the transient
   * while a genuine sustained peer-ahead still fires (~one tick later). Pure, so the fast-stall
   * decision is unit-testable.
   */
  static boolean peerAheadPersisted(boolean peerAheadNow, boolean peerAheadPrev) {
    return peerAheadNow && peerAheadPrev;
  }

  private static void joinQuietly(Thread t) {
    try {
      t.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Round 8 item 2: the first redial starts fast. The base redial wait a fresh failure sleeps
   * before re-dialling; consecutive quick failures double it up to the configured bound.
   */
  static final long EARLY_RECONNECT_BASE_MILLIS = 1_000L;

  /**
   * Round 8 item 2: the redial wait after {@code consecutiveQuickFailures} consecutive quick
   * failures — the base, doubling per failure, bounded by the configured steady-state backoff
   * ({@code capMillis}). A zero cap (tests) stays zero.
   */
  static long reconnectDelayMillis(int consecutiveQuickFailures, long capMillis) {
    int failures = Math.min(Math.max(consecutiveQuickFailures, 0), 30);
    return Math.max(0L, Math.min(capMillis, EARLY_RECONNECT_BASE_MILLIS << failures));
  }

  /**
   * Round 8 item 2: the failure count for the next redial — reset when the session just lived at
   * least the bound (a healthy session's drop, not a flap), else grown by one (clamped so the shift
   * in {@link #reconnectDelayMillis} can never overflow).
   */
  static int nextQuickFailures(long livedMillis, long capMillis, int consecutiveQuickFailures) {
    if (livedMillis >= capMillis) {
      return 0;
    }
    return Math.min(consecutiveQuickFailures + 1, 30);
  }

  /** One peer's connect → intersect → follow → reconnect loop. Package-visible for testing. */
  void runPeer(String peer, BooleanSupplier running) {
    // Stage-1 default (#64): every wanted peer is HOT (consumes the chain) — byte-identical to the
    // flat connect-all follow. The warm/hot split (Stage 2, --warm-pool) supplies a real `hot`
    // predicate so the surplus connected peers hold their session WARM (diffusing) without
    // consuming.
    runPeer(peer, running, () -> true);
  }

  /**
   * #64 warm/hot seam: connect + {@code sessions.put} + the per-connection serve-our-chain bundle
   * (KeepAlive + N2nDuplex, started in the factory) run FIRST — so a connected peer diffuses our
   * forged blocks the instant it is up, INDEPENDENT of whether we consume its chain. The CONSUME
   * loop (findIntersect + a registered candidate fragment + the requestNext stream) runs only while
   * {@code hot}; a WARM peer parks holding the session so its duplex keeps diffusing. A hot→warm
   * demotion drops the candidate fragment but NEVER closes the session (only a stop signal — {@code
   * running} going false — closes it), so diffusion reach = connected ≥ today. Package-visible for
   * testing.
   */
  void runPeer(String peer, BooleanSupplier running, BooleanSupplier hot) {
    // Round 8 item 2 (owner-approved boot redial): fast early redials — the first retry waits
    // the base (~1 s), doubling per consecutive quick failure up to the configured bound — so a
    // fresh cluster peers before either side forges alone, while steady-state redial stays at
    // the bound. A session that lived at least the bound resets the growth (a healthy long
    // session's drop is transient, not a flap), so only a quick-failure streak backs off.
    int consecutiveQuickFailures = 0;
    while (running.getAsBoolean() && !registry.isBanned(peer)) {
      long sessionStartMillis = watchdogNowMillis();
      try (PeerSession session = factory.connect(peer)) {
        sessions.put(peer, session);
        if (!serveWhileConnected(peer, session, running, hot)) {
          return; // the consume open was permanently refused (banned or at the registry bound)
        }
      } catch (WrongNetworkPeerException wrongNet) {
        // #130: a permanent wrong-network / version-data refusal — ban so the finally + loop guard
        // exit and ledger-peer churn (via reconcile) never re-dials it. NOT a routine reconnect.
        registry.ban(peer);
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[multipeer] peer %s BANNED — wrong network / version, no reconnect: %s",
                peer, wrongNet.reason()));
      } catch (OutboundPeerSessions.MalformedPeerAddressException malformed) {
        // ZD161: an unparsable host:port can never dial — ban so it is not re-dialled forever.
        registry.ban(peer);
        LOG.log(
            System.Logger.Level.WARNING,
            String.format("[multipeer] peer %s BANNED — %s", peer, malformed.getMessage()));
      } catch (RuntimeException disconnect) {
        if (!running.getAsBoolean()) {
          return;
        }
        // WS81 item 3: a storage failure (reading the chain store for this peer, or adopting its
        // chain) is node-wide, not a reason to reconnect: upstream consensusRethrowPolicy
        // (Node/RethrowPolicy.hs:55-90) shuts the node down for it even on a peer's thread.
        NodeFatal.failIfNodeWide("peer-follow on " + peer, disconnect);
        // A bare relay drop is routine (logged elsewhere as "mux ingress loop terminated"), but a
        // sink-apply failure rethrown by ReorgCoordinator (which now rolls chain+sinks back to stay
        // consistent, σ-drift #35) reaches here too — surface it so the trigger is never silent.
        if (disconnect.getClass() != com.zw3rk.bean.network.mux.MuxException.class) {
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "[multipeer] peer %s adoption error (reconnecting): %s", peer, disconnect));
        }
      } finally {
        sessions.remove(peer);
        // FOLLOW-2 (2026-07-13 review §A): drop this peer's candidate fragment too. Without this,
        // selection.bestPeer folds over registry.candidateTips() which still held the disconnected
        // peer's STALE tip — and while that ghost won the fold, selectAndMaybeSwitch hit
        // `fragment == null || session == null → return` and abandoned the WHOLE pass every tick
        // (never trying the next-best CONNECTED peer), so bean adopted nothing; the same stale tip
        // fed bestCandidateBlockNoCache and suppressed forging. The reconcile reap (registry.remove
        // when the THREAD exits) fired only on ban/retire, so a reconnecting or gone-for-good peer
        // left the fragment stranded. Dropping it here means a gone peer can neither win nor abort
        // the fold; a reconnect rebuilds the fragment via openFragment.
        registry.remove(peer);
        // Drop this connection's η snapshot; a disconnected peer (no session) is never a select
        // winner, so a stale entry would never be read — removing it just keeps the map bounded.
        nonceByPeer.remove(peer);
      }
      if (registry.isBanned(peer)) {
        return; // never reconnect to a banned peer
      }
      // M1: the session's lived time is read BEFORE the backoff sleep, so the sleep never feeds
      // the reset below. Reading it after the sleep counted the backoff as lived time: after a
      // bound-length sleep the counter reset and the delays cycled 1/2/4/5 s against a dead peer
      // instead of holding the bound.
      long livedMillis = watchdogNowMillis() - sessionStartMillis;
      redialSleeper.sleep(reconnectDelayMillis(consecutiveQuickFailures, reconnectBackoffMillis));
      consecutiveQuickFailures =
          nextQuickFailures(livedMillis, reconnectBackoffMillis, consecutiveQuickFailures);
    }
  }

  /**
   * #64: serve one held connection, toggling between CONSUME (hot) and WARM-HOLD as the {@code hot}
   * predicate flips, until the peer should reconnect/stop. While HOT it opens a candidate fragment
   * and streams headers (the fork-choice + BlockFetch source). On a hot→warm demotion it drops the
   * fragment ({@code registry.remove}) but KEEPS the session — the per-connection N2nDuplex keeps
   * diffusing our chain, so a forged block still reaches this peer. While WARM it parks, polling
   * for promotion to hot or for the peer to be unwanted/banned. Returns {@code false} only when the
   * consume open is permanently refused (the caller stops the peer); {@code true} to reconnect.
   *
   * <p>With {@code hot} always true (Stage-1 default / {@code --warm-pool} off) the consume loop is
   * the only branch ever taken and exits exactly as before (handle ⇒ reconnect, or {@code running}
   * falls), so the live OFF path is byte-identical.
   */
  private boolean serveWhileConnected(
      String peer, PeerSession session, BooleanSupplier running, BooleanSupplier hot) {
    while (running.getAsBoolean() && !registry.isBanned(peer)) {
      if (hot.getAsBoolean()) {
        PeerState state = openFragment(peer, session);
        if (state == null) {
          // Trusted-seed hold (an IntersectNotFound that was NOT banned, see openFragment):
          // no fragment, but the seed is still wanted — keep this session (its diffusion
          // duplex stays up) and re-intersect on it with backoff instead of quitting the
          // peer thread. The next intersect re-anchors onto whatever the seed holds then,
          // so a transient divergence (e.g. after sitting on a 1-block orphaned fork)
          // recovers without ever banning the seed. Banned peers keep the old quit
          // behaviour; a seed at the registry bound retries here (holding no fragment
          // slot) instead of quit-restart cycling.
          if (!registry.isBanned(peer) && seedPeers.contains(peer)) {
            sleep(reconnectBackoffMillis);
            continue;
          }
          return false; // could not register (banned or at the bound)
        }
        boolean cursorPositioned = false;
        // Pipelined ChainSync (adoption-latency.md): with depth > 1 keep a bounded window of
        // MsgRequestNext in flight so a header backlog drains in ~one RTT per window instead of one
        // RTT per header — cutting the recovery lag that makes the producer forge on a stale tip.
        // depth ≤ 1 ⇒ pipe is null ⇒ the exact legacy synchronous requestNext() loop
        // (byte-identical
        // default). One pipeline per fragment session, reset on reconnect/re-open.
        int depth = pipelineDepth;
        ChainSyncPipeline pipe = depth > 1 ? new ChainSyncPipeline(depth) : null;
        while (running.getAsBoolean() && !registry.isBanned(peer) && hot.getAsBoolean()) {
          ChainSyncMessage reply;
          if (pipe == null) {
            reply = session.requestNext(); // legacy synchronous path — byte-identical
          } else {
            // Ground-truth `received` from the live fragment tip (reorg-safe; no drift), so the
            // window never over-requests past the peer tip. Empty ⇒ MIN_VALUE ⇒ fill the window.
            long received = state.fragment.tip().map(SelectView::blockNo).orElse(Long.MIN_VALUE);
            reply = pipelinedReceive(session, pipe, received);
          }
          if (!handle(peer, session, state, reply, cursorPositioned)) {
            return true; // Done / re-intersect / banned → reconnect (or stop)
          }
          cursorPositioned = true;
        }
        // Demoted hot→warm while still connected + wanted: stop consuming and drop the candidate
        // fragment, but do NOT close the session (its duplex keeps diffusing). Only a stop signal
        // (running → false) closes it (via the try-with-resources in runPeer). #64 safety
        // invariant.
        if (running.getAsBoolean() && !registry.isBanned(peer)) {
          // NET43-1: drain the pipelined in-flight window before dropping the fragment, so a
          // re-promotion's findIntersect never reads a stale MsgRollForward left over from this
          // session. A drain failure propagates and closes/evicts the session — a desynchronized
          // channel is never reused on re-promotion.
          if (!hot.getAsBoolean() && pipe != null) {
            pipe.drainInFlight(session);
          }
          registry.remove(peer);
          nonceByPeer.remove(peer);
        }
      } else {
        // Warm hold: the KeepAlive + N2nDuplex run on their own threads (started in the factory),
        // so
        // we just park — polling for a warm→hot promotion or for the peer to be retired/banned.
        sleep(WARM_HOLD_POLL_MILLIS);
      }
    }
    return true;
  }

  /**
   * Build the per-peer fragment: offer a multi-point findIntersect, fast-forward a fresh validator
   * to the anchor the peer agrees on, and register a fragment verified by it. Returns {@code null}
   * if registration is refused.
   */
  private PeerState openFragment(String peer, PeerSession session) {
    // Offer a MULTI-POINT intersect (#67): our chain-store tip plus exponentially-spaced ancestors.
    // The newest point is the tip, so a peer that has it anchors there exactly as before — the
    // resume-from-tip behaviour (NOT resumeStart's min(tip, snapshot): the snapshot point is FIXED,
    // so the min re-streamed from the snapshot on every reconnect and discarded all catch-up
    // progress — a bug a live run surfaced). The older points are the recovery path: when our tip
    // is
    // on a LOSING fork (a block we forged that lost the height race), no peer has it, so a single-
    // point intersect returns IntersectNotFound and the follow wedges, re-offering the same dead
    // tip
    // forever. The spaced list lets the peer match the deepest COMMON ancestor instead, from which
    // its longer chain rolls forward and the cross-peer select reorgs off our orphan. Empty only on
    // a truly fresh store ⇒ resume from the snapshot/overlay point (never origin: the validators
    // are
    // seeded at the snapshot epoch, so pre-snapshot headers could not be validated anyway).
    List<Point> intersectPoints = new ArrayList<>();
    for (ChainExtension.Parent b : chainDb.recentCheckpointParents(MAX_INTERSECT_POINTS)) {
      intersectPoints.add(Point.at(b.slotNo(), b.hash()));
    }
    if (intersectPoints.isEmpty()) {
      // #110 real-tip anchor. The intersect must be sourced from the node's REAL current chain, NOT
      // the from-genesis η-fold seed captured at boot: on the snapshot-less leios producer the seed
      // (fallbackStart) is only the per-peer validator's η/σ state, and offering it as the
      // intersect
      // anchor rolled the tip back 32 h onto a stale point. So when the store holds ANY block —
      // even if recentCheckpoints momentarily came up empty (a boot-time index hiccup) — anchor on
      // the live tip. Only a GENUINELY empty store falls back to the trusted bootstrap anchor (the
      // snapshot point on the snapshot path, the seed point / origin from genesis).
      Optional<StoredBlock> liveTip = chainDb.tip();
      if (liveTip.isPresent()) {
        intersectPoints.add(Point.at(liveTip.get().slotNo(), liveTip.get().hash()));
      } else {
        intersectPoints.add(fallbackStart != null ? fallbackStart : Point.ORIGIN);
      }
    }
    // P4a (lode/plan/leios-fork-recovery.md): also OFFER the seed point, LAST. The seed is a
    // state-consistent checkpoint — point + η + epoch + op-cert counters at that exact point — so a
    // peer that intersects there can be seeded exactly (fastForwardToAnchor's seed-point fast
    // path). A peer whose best common ancestor is BELOW the seed is refused and banned for the
    // process lifetime, which is the fork trap; offering the seed converts that class into an
    // ordinary, seedable intersection. Last means lowest priority — findIntersect takes the first
    // offered point the peer holds — so #110's real-tip lead is untouched, and a peer that shares
    // something more recent still anchors there.
    // RT2: the live seed too (a stored settled block), in slot order among our points: the peer
    // answers with the first offered point it holds, so a peer whose best common ancestor is just
    // below an offered point but at or above the seed anchors at the seed and is seeded from it,
    // not from an older point the (possibly pruned) boot seed would have to be folded to.
    Optional<ValidatorSeed> liveSeed = usableLiveSeed();
    if (liveSeed.isPresent() && !intersectPoints.contains(liveSeed.get().point())) {
      insertBySlotDescending(intersectPoints, liveSeed.get().point());
    }
    if (fallbackStart != null && !intersectPoints.contains(fallbackStart)) {
      intersectPoints.add(fallbackStart);
    }
    // F10 (round 6, owner-approved "Offer Origin while young"): also offer Point.ORIGIN,
    // appended LAST (lowest priority — findIntersect takes the first offered point the peer
    // holds — after the seed), but ONLY while the local immutable tip is still genesis: no
    // block is k-deep yet, i.e. bean's durable-settled tip (chainDb.settledTip: the newest
    // immutable block covered by a completed force, empty when no settled block is durable
    // yet) is empty. Mirror of upstream: the ChainSync client's fragment is anchored at
    // genesis until k blocks are immutable, so genesis is always selectable then. Once the
    // immutable tip is past genesis, Origin leaves the offer (the converse regression pins
    // this). SEC-F-3 is untouched: Origin is now an OFFERED point, so the offered-points
    // guard below still applies — a peer answering a point we did not offer is still banned,
    // and IntersectNotFound still bans.
    if (chainDb.settledTip().isEmpty() && !intersectPoints.contains(Point.ORIGIN)) {
      intersectPoints.add(Point.ORIGIN);
    }
    ChainSyncMessage intersect = session.findIntersect(intersectPoints);
    // SEC-F-3: fail closed on anchor loss. An IntersectNotFound is never an anchor — ban and
    // refuse the fragment (the rollback path below re-opens from origin on reconnect). And the
    // returned point must be one we OFFERED: the GENESIS/PROVENANCE gate below used to map an
    // unoffered ORIGIN to the empty bootstrap anchor, adopting off an anchor the peer invented.
    if (!(intersect instanceof ChainSyncMessage.IntersectFound found)) {
      // #183 doctrine: an operator-configured TRUSTED seed is NEVER banned — banning both seeds
      // on a transient re-intersect failure (e.g. after sitting on a 1-block orphaned fork while
      // the network moved on) removes the only path back to canonical and wedges the node
      // completely, with no unban path (only header-reject bans are fail-open-unbannable). Hold
      // instead: no fragment this round; serveWhileConnected re-intersects on the live session
      // with backoff until the seed's chain converges with ours.
      // Untrusted behaviour is unchanged (a >16k-deep divergence is a long-range-attack defense).
      if (seedPeers.contains(peer)) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[multipeer] trusted seed %s returned no intersection among the %d points we"
                    + " offered — holding WITHOUT banning (NOT adopted); reconnect re-intersects",
                peer, intersectPoints.size()));
        return null;
      }
      registry.ban(peer);
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[multipeer] peer %s BANNED — no intersection found among the %d points we offered."
                  + " Rejecting the fragment; no adopt.",
              peer, intersectPoints.size()));
      return null;
    }
    if (!intersectPoints.contains(found.point())) {
      registry.ban(peer);
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[multipeer] peer %s BANNED — returned intersection %s is not one of the %d points"
                  + " we offered (does not descend from our chain). Rejecting the fragment; no"
                  + " adopt.",
              peer, found.point(), intersectPoints.size()));
      return null;
    }
    Point anchorPoint = found.point().isOrigin() ? null : found.point();
    // GENESIS / PROVENANCE GATE (incident #52). A peer can return ANY point as the ChainSync
    // intersection — it is NOT constrained to the points we offered. The cross-network adoption
    // that
    // wedged a Preview producer onto the Preprod chain entered here: the foreign peer passed the
    // magic-2 handshake (cross-testnet pool-key reuse) and returned a Preprod block hash as the
    // intersection, which bean trusted blindly. From an empty (fresh-from-snapshot) store the reorg
    // executor's bootstrap path then adopts the whole foreign branch with no ancestor check.
    //
    // INVARIANT: bean only ever adopts a chain that intersects its OWN chain at a real, verified
    // point. The verified points are exactly the ones we OFFERED — our chain-store checkpoints, or
    // the trusted fallback-start (snapshot/overlay) point when our store is empty. So the returned
    // intersection MUST be one of `intersectPoints`. Anything else is a chain that does not descend
    // from our genesis: reject the fragment, ban the peer, and never adopt — regardless of the
    // magic
    // handshake or the Praos crypto check passing (both are defeated by cross-testnet key reuse).
    if (anchorPoint != null && !intersectPoints.contains(anchorPoint)) {
      registry.ban(peer);
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[multipeer] peer %s BANNED — foreign/non-descending chain: returned intersection %s"
                  + " is not one of the %d points we offered (does not descend from our chain)."
                  + " Rejecting the fragment; no adopt.",
              peer, anchorPoint, intersectPoints.size()));
      return null;
    }
    byte[] anchor = anchorPoint != null ? anchorPoint.hash() : new byte[0];
    // RT2: the live seed (the latest settled nonce checkpoint) when the anchor is at or above it.
    ValidatorSeed seed = seedFor(anchor, liveSeed);
    PeerHeaderValidator validator = seed.factory().get();
    // Fail-loud (incident #52, gap 2): seed the validator up to the anchor. A non-empty anchor that
    // is neither the fallback-start nor a real stored block cannot be fast-forwarded to — adopting
    // off it would follow a mis-seeded validator on a non-descending chain. Defence-in-depth behind
    // the offered-points gate above (which the empty anchor / fallback-start bootstrap passes).
    if (!fastForwardToAnchor(validator, chainDb, seed.point(), anchor)) {
      registry.ban(peer);
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[multipeer] peer %s BANNED — intersection %s is not on our chain (not the"
                  + " fallback-start and absent from the chain store). Rejecting the fragment; no"
                  + " adopt.",
              peer, anchorPoint));
      return null;
    }
    // #184: inject our committed-chain oracle so the k-bounded window HOLDS its anchor at our
    // committed tip during a forward catch-up — the trusted seed's canonical (or any peer's chain)
    // can be far more than k blocks AHEAD of us on a respin / after we fell behind, and without
    // this
    // the window slides its anchor above our tip, the reorg executor loses its stored common
    // ancestor
    // and misreads the pure linear catch-up as an unrecoverable ">k fork", wedging the node (the
    // leios LF-3 symptom: tip frozen while the seed held a validated chain far ahead). chainDb.get
    // is
    // an O(1) stored-block check; the fragment lock never nests under chainDb's the other way, so
    // the
    // fragment→chainDb order here is deadlock-free.
    ChainExtension.Parent anchorParent =
        chainDb.extensionParent(anchor).orElseGet(() -> ChainExtension.Parent.hashOnly(anchor));
    if (!anchorParent.positioned() && !isOriginAnchor(anchor)) {
      // M3: a hash-only anchor admits any first block number (and slot), which preferCandidate
      // would then prefer. Upstream always checks the first header against an annotated tip, so
      // refuse until the anchor is positioned (a snapshot tip, a stored block, or a settled one).
      HASH_ONLY_ANCHORS.incrementAndGet();
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[multipeer] peer %s stopped — anchor %s has no authoritative block number/slot"
                  + " (hash-only anchor refused, M3); peer is not blamed",
              peer, anchorPoint));
      return null;
    }
    if (chainDb.enforcesExactChainExtensions() && !anchorParent.positioned()) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[multipeer] peer %s stopped — exact chain-extension enforcement has no"
                  + " authoritative local block number/slot for anchor %s; refusing to infer"
                  + " snapshot height"
                  + " (peer is not blamed)",
              peer, anchorPoint));
      return null;
    }
    CandidateFragment fragment =
        new CandidateFragment(
            anchorParent,
            validator,
            securityParamK,
            chainDb::contains,
            chainDb.enforcesExactChainExtensions());
    if (!registry.register(peer, fragment)) {
      return null;
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "[multipeer] peer %s connected; following from %s",
            peer, anchorPoint != null ? anchorPoint : "origin"));
    return new PeerState(fragment, validator);
  }

  /**
   * RT2: insert {@code point} into {@code points} (newest first) before the first point with a
   * lower slot, or at the end. Package-visible for tests.
   */
  static void insertBySlotDescending(List<Point> points, Point point) {
    int at = 0;
    while (at < points.size() && points.get(at).slotNo() >= point.slotNo()) {
      at++;
    }
    points.add(at, point);
  }

  /** The empty (origin) anchor: the chain's start, which the store positions as block -1. */
  private static boolean isOriginAnchor(byte[] anchor) {
    return anchor.length == 0;
  }

  /**
   * Evolve a fresh validator (seeded at the snapshot) through the on-chain headers up to {@code
   * anchorHash} so its nonce/opcert state is current at the fragment's anchor before it validates
   * the candidate suffix.
   *
   * <p>Returns {@code true} on a valid seed: either a legitimate no-op — the anchor is our chain's
   * start (the empty anchor, or the trusted fallback-start / snapshot point, which is not a stored
   * block) so the seed state is already correct there — or the validator was fast-forwarded through
   * the settled headers up to a real stored anchor. F10 adds one more no-op: the empty anchor is
   * also accepted while the immutable tip is still genesis (settledTip empty) with a
   * genesis-compatible seed, so an offered Origin anchors at genesis. Returns {@code false}
   * <em>fail-loud</em> (incident #52, gap 2) when the anchor is non-empty, is NOT the
   * fallback-start, and is absent from the chain store: there is nothing to fast-forward to, so
   * seeding a validator at it and adopting off it would mis-seed against a chain that does not
   * descend from ours — the caller must reject the fragment and ban the peer rather than silently
   * follow a mis-seeded validator. Costs one walk of the stored chain from the seed per peer
   * connect.
   *
   * <p>{@code fallbackStart} is the seed point: the boot seed, or the live seed of {@link #seedFor}
   * (RT2). The settled catch-up stage seeds its validating validator over a stored chain with this
   * very code (review R7) instead of a copy of it.
   */
  static boolean fastForwardToAnchor(
      PeerHeaderValidator validator, ChainDb chainDb, Point fallbackStart, byte[] anchorHash) {
    if (anchorHash.length == 0) {
      // SEC-F-3: the empty (origin) anchor bootstraps ONLY from an empty store at the seed point —
      // a non-empty store has real checkpoints to anchor on, and seeding it from origin would
      // validate pre-snapshot history the validators were never seeded for.
      // F10 (round 6, owner-approved "Offer Origin while young"): an OFFERED Origin (appended in
      // openFragment while the immutable tip is still genesis) must anchor AT GENESIS, never at an
      // invented anchor — so the empty anchor is also accepted while nothing is durable yet
      // (settledTip empty) provided the validator seed is genesis-compatible (from-genesis cold
      // boot passes a null seed point, or an origin one; a snapshot-seeded validator still
      // refuses, exactly as before). The per-peer validator is fresh from the factory here, so
      // the local volatile blocks are irrelevant: a genesis-seeded validator validates the peer's
      // chain from block 0, as upstream's genesis-anchored fragment does until k blocks are
      // immutable. (tip() empty implies settledTip() empty, so the old empty-store cases still
      // pass through this same condition.)
      return chainDb.settledTip().isEmpty() && (fallbackStart == null || fallbackStart.isOrigin());
    }
    if (fallbackStart != null && Arrays.equals(anchorHash, fallbackStart.hash())) {
      return true; // bootstrap from the seed-point anchor: the seed state is already right
    }
    Optional<StoredBlock> anchor = chainDb.get(anchorHash);
    if (anchor.isEmpty()) {
      return false; // a non-empty, non-seed anchor absent from our chain — fail loud, don't seed
    }
    // Where the validator's seed state is valid: the fallback-start point — the bootstrap snapshot,
    // or (the #78 fix) a persisted PraosNonceCheckpoint at a settled tip. The fast-forward folds
    // the
    // settled headers AFTER the seed point up to the anchor, one at a time; fastForwardThrough
    // folds
    // each into the validator's nonce/opcert state and discards it, so memory stays O(1) (#174 — an
    // earlier eager List<BlockHeader> per connect exhausted the heap on an N-peer catch-up).
    byte[] seedHash = fallbackStart != null ? fallbackStart.hash() : null;
    Optional<StoredBlock> seedBlock =
        seedHash != null && seedHash.length > 0 ? chainDb.get(seedHash) : Optional.empty();
    if (seedBlock.isPresent()) {
      // Checkpoint seed: the seed point is a STORED block C (a nonce checkpoint at a settled tip,
      // or
      // the snapshot point if it happens to be stored). Fold its successors [C+1 … anchor]; a peer
      // BEHIND C (anchor below C) cannot be seeded from C's forward-only state — refuse it.
      if (anchor.get().blockNo() < seedBlock.get().blockNo()) {
        return false;
      }
      validator.fastForwardThrough(trustedHeaderStream(chainDb::next, seedHash, anchorHash));
      return foldReachedAnchor(validator, anchor.get(), seedHash);
    }
    // Snapshot seed: the seed point is the (unstored) snapshot base, so the fold starts at the
    // store's EARLIEST retained block. #78 seed-contiguity guard: that earliest block MUST be the
    // seed point's successor (its prev-hash == the seed point) — else the store's history sits
    // ABOVE
    // the seed (a stale db vs a swapped-in older snapshot, or a multi-epoch gap), and folding would
    // SKIP the gap's blocks and evolve a wrong η that VRF-false-rejects the canonical tip, wedging
    // the follow (the #78 outage: the store's first block was ~10 epochs above the seed). Refuse
    // (fail loud) rather than seed a bogus η; a nonce checkpoint at the tip closes the gap.
    Optional<StoredBlock> earliest = chainDb.next(null);
    if (fallbackStart != null && earliest.isPresent()) {
      byte[] earliestPrev = BlockHeader.decode(earliest.get().header()).prevHash();
      if (!Arrays.equals(earliestPrev, fallbackStart.hash())) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[multipeer] #78 SEED GAP: chain store's earliest block (slot %d) does not descend"
                    + " from the seed point %s — refusing to fast-forward a wrong η (stale db vs"
                    + " snapshot). Wipe the chain store, or resume with a nonce checkpoint at the"
                    + " tip.",
                earliest.get().slotNo(), fallbackStart));
        return false;
      }
    }
    validator.fastForwardThrough(trustedHeaderStream(chainDb::next, null, anchorHash));
    return foldReachedAnchor(validator, anchor.get(), seedHash);
  }

  /**
   * Confirm a fast-forward actually folded through the anchor — the #78 defence-in-depth strengthen
   * of the seed-gap guard from "the first retained block links to the seed" to "the settled chain
   * is <em>gapless all the way to the anchor</em>". The trusted stream stops at the anchor and
   * slots are monotone, so a complete Conway fold leaves the validator's last-folded slot exactly
   * at the anchor's slot; a lower slot means the {@code next()} walk truncated before the anchor (a
   * store gap between the seed and the anchor). Fail loud rather than seed a partial, wrong η off a
   * truncated fold (the wedge class). Only asserted for a Conway anchor (the follow is Conway-only;
   * a pre-Conway anchor is never on this path — the guard stays silent rather than false-fail).
   */
  private static boolean foldReachedAnchor(
      PeerHeaderValidator validator, StoredBlock anchor, byte[] seedHash) {
    if (!BlockHeader.decode(anchor.header()).isParsed()) {
      return true; // an unparsed (pre-Conway) anchor: not foldable into η here — nothing to assert
    }
    if (validator.lastFoldedSlot() < anchor.slotNo()) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[multipeer] #78 FOLD TRUNCATED (store gap): fast-forward from seed %s reached slot"
                  + " %d but the anchor is at slot %d — the settled chain is not gapless to the"
                  + " anchor; refusing to seed a partial η.",
              seedHash == null || seedHash.length == 0
                  ? "<snapshot base>"
                  : HEX.formatHex(seedHash),
              validator.lastFoldedSlot(),
              anchor.slotNo()));
      return false;
    }
    return true;
  }

  /**
   * A <b>lazy</b> stream of decoded settled headers from the chain start to (and including) {@code
   * anchorHash}: it decodes one header per {@code next()} and never materialises the chain, so a
   * consumer that folds-and-discards (like {@link PeerHeaderValidator#fastForwardThrough}) runs in
   * O(1) memory regardless of chain length. Mirrors the prior eager walk exactly — same headers,
   * same order, emits the anchor's header then stops. Package-visible + parameterised by the {@code
   * next} walker so a test can drive it with a counting source and assert the laziness (the
   * catch-up-OOM regression, #174).
   */
  static Iterable<BlockHeader> trustedHeaderStream(
      Function<byte[], Optional<StoredBlock>> next, byte[] anchorHash) {
    return trustedHeaderStream(next, null, anchorHash);
  }

  /**
   * As {@link #trustedHeaderStream(Function, byte[])} but starting from the block <em>after</em>
   * {@code startAfterHash} (null ⇒ from the store's earliest retained block). The #78 fix folds a
   * resumed validator from its seed point's successor — the snapshot base (earliest block) or a
   * nonce checkpoint's settled tip (its stored successor) — so the fold range matches the seed and
   * no gap is silently skipped.
   */
  static Iterable<BlockHeader> trustedHeaderStream(
      Function<byte[], Optional<StoredBlock>> next, byte[] startAfterHash, byte[] anchorHash) {
    return () ->
        new Iterator<>() {
          private Optional<StoredBlock> cur = next.apply(startAfterHash);
          private boolean stopped = false;

          @Override
          public boolean hasNext() {
            return !stopped && cur.isPresent();
          }

          @Override
          public BlockHeader next() {
            StoredBlock b = cur.get();
            BlockHeader h = BlockHeader.decode(b.header());
            if (Arrays.equals(b.hash(), anchorHash)) {
              stopped =
                  true; // emit the anchor's header, then stop (matches the prior break-after-add)
            } else {
              cur = next.apply(b.hash());
            }
            return h;
          }
        };
  }

  /**
   * Handle one ChainSync message for a peer: maintain its fragment, then (on a forward) run the
   * cross-peer selection. Returns {@code false} when the inner loop should end (Done, re-intersect,
   * or the peer was banned).
   */
  private boolean handle(
      String peer,
      PeerSession session,
      PeerState state,
      ChainSyncMessage message,
      boolean cursorPositioned) {
    // #175 fix 1 (leios follow fork-convergence): observe EVERY peer's advertised ChainSync tip —
    // RollForward AND RollBackward both carry the peer's best-known tip — BEFORE the parse/extend
    // gates below feed the producer's caught-up gate (ForgeSyncGate, via LiveEpochNonce). It used
    // to fire only AFTER a successful fragment.extend(), so a peer advertising a heavier/ahead tip
    // whose current header bean could not yet link+validate (a not-yet-parsed era, a transient
    // non-link, a header its per-peer validator holds under #77 fail-open) had its ahead tip
    // DROPPED — the caught-up gate went blind to that frontier and bean forged a stale sibling (the
    // "📊 lat … network 0" symptom). The gate clamps the announced tip to wall-clock, so an
    // advertised future-slot lie can only cost a missed slot, never a bad block.
    if (liveEpochNonce != null) {
      advertisedTipSlot(message).ifPresent(liveEpochNonce::observeNetworkTip);
    }
    switch (message) {
      case ChainSyncMessage.AwaitReply ignored -> {
        flush(peer, state); // peer at its tip — adopt the buffered run now (one batched fetch)
        return true;
      }
      case ChainSyncMessage.Done ignored -> {
        flush(peer, state); // adopt what is buffered before reconnecting
        return false;
      }
      case ChainSyncMessage.IntersectFound ignored -> {
        return true;
      }
      case ChainSyncMessage.IntersectNotFound ignored -> {
        return false; // re-open from origin on reconnect
      }
      case ChainSyncMessage.RollForward rollForward -> {
        SyncTimers timers = syncTimers;
        SyncTimers.Span intake = timers.start();
        BlockHeader header = BlockHeader.decode(rollForward.header());
        timers.stop(SyncTimers.Phase.FOLLOW_HEADER_INTAKE, intake, 1);
        if (!header.isParsed()) {
          // Skip only eras bean does not parse (pre-Conway legacy). Conway AND Dijkstra (the
          // Leios/magic-164 ranking blocks) ARE parsed and must be adopted — gating on isConway()
          // here silently skipped every Dijkstra header, so the multi-peer follow adopted nothing
          // on the Dijkstra (pv-12 magic-164) net: the committed tip froze at the boot tip, the
          // intersect went stale, and the settled db never advanced (the single-peer NodeFollower
          // already uses isParsed() at the same gate, which is why only --peers regressed). #110.
          return true;
        }
        // The fragment's verifier IS this peer's validator, so a successful extend has already
        // enforce-validated the header and evolved the validator's nonce/opcert state. Bodies are
        // NOT fetched here — we buffer a run of validated headers and fetch them in one batch.
        SyncTimers.Span headerCheck = timers.start();
        boolean extended = state.fragment.extend(header);
        timers.stop(SyncTimers.Phase.FOLLOW_HEADER_CHECK, headerCheck, 1);
        if (!extended) {
          // #77 follow-path fail-open: a failed extend does NOT unconditionally ban the peer. A
          // false-reject of a CANONICAL header (a bean σ/nonce bug — the tonight-outage class) is
          // served by EVERY honest peer incl. the configured seed; banning them all leaves the node
          // with no peer ahead of its tip and WEDGES it. So record the distinct rejectors of THIS
          // header hash and, once a quorum — or a configured seed — agree, fail open: do NOT ban,
          // do
          // NOT adopt (validation is never weakened; we hold + keep re-trying), and alert loudly. A
          // single / sub-quorum adversary's header is still rejected + banned, exactly as before.
          failOpenOrBan(peer, header);
          // Either way, end this peer's consume cycle: a banned peer's runPeer exits on the
          // isBanned
          // guard; a failed-open peer reconnects + re-intersects (holds, keeps trying) with
          // backoff.
          return false;
        }
        // Increment 1 (adoption-latency.md Part B): the header validated + extended THIS peer's
        // fragment — record how far behind the first peer to deliver this height it handed it to
        // us.
        // Always-on measurement (no behaviour change); it only *drives* selection under --peer-rank
        // tip-delivery (Increment 3). Keyed by block number so the shared first-seen dedupes across
        // peers; a chronically-slow-but-on-chain peer accrues a positive EWMA the coarse health
        // gates never catch.
        tipDelivery.record(peer, header.blockNo(), System.currentTimeMillis());
        // Locli trace seam (follower): one line per accepted header; dropped when the trace is
        // off. The peer map carries the remote endpoint as known at this seam (no local side).
        // Supplier form so the hex/map work runs only when installed, inside the guard.
        com.zw3rk.bean.node.LocliTraceHookup.emit(
            () ->
                com.zw3rk.bean.observability.trace.TraceEvents.downloadedHeader(
                    java.util.Map.of("connectionId", peer),
                    header.slot(),
                    com.zw3rk.bean.node.LocliTraceHookup.hex(header.headerHash()),
                    header.blockNo()));
        // The header is validated and on this peer's fragment, but its BODY is not fetched until
        // the buffered run flushes — so an EB announcement registered here beats block-apply by
        // the whole batch. hasLeiosHeaderExtension() is a two-array-header re-read, so a non-Leios
        // chain pays nothing; a 12-field header_body means the FORMAT is present, not that this RB
        // announces, and observeHeader skips a non-announcing one cleanly.
        if (ANNOUNCE_FROM_HEADER && header.isDijkstra() && header.hasLeiosHeaderExtension()) {
          LeiosAnnouncementBlockSink.observeHeader(
              leiosAnnouncementSink.get(), header.slot(), header.headerHash(), header.rawHeader());
        }
        com.zw3rk.bean.node.leios.LeiosIngestProbe.noticed(header); // off by default
        // Flush a full run during bulk catch-up (one batched fetch); but when this header has
        // reached the peer's reported tip, flush NOW so we track the live edge block-by-block.
        // (requestNext absorbs AwaitReply internally, so the peer's tip in RollForward is the only
        // "caught up" signal we get — without this, bean buffers up to a full batch at the tip and
        // its chain freezes between flushes.)
        // The peer's announced tip is published to the producer's caught-up gate (ForgeSyncGate)
        // at the TOP of handle() now, unconditionally, so a peer whose header bean cannot yet
        // extend still contributes its ahead tip (#175 fix 1). Here we only need it locally to
        // decide when to flush the buffered run at the live edge.
        long peerTipSlot = rollForward.tip().point().slotNo();
        boolean reachedPeerTip = header.slot() >= peerTipSlot;
        if (++state.pending >= BATCH_HEADERS || reachedPeerTip) {
          flush(peer, state);
        }
        return true;
      }
      case ChainSyncMessage.RollBackward rollBackward -> {
        if (cursorPositioned && !rollBackward.point().isOrigin()) {
          // #110 deep-rollback guard (defense in depth). A RollBackward deeper than k below our
          // adopted tip would truncate settled history — honest Praos never rolls back more than
          // the
          // security parameter, so a k+-deep roll is wrong-network / adversarial / a stale
          // intersect
          // (the leios multi-peer 32 h tip-rollback: 117 000 slots ≫k below the tip). Drop (ban)
          // the
          // peer and roll NOTHING; the settled chain is left intact. The committed-chain switch is
          // independently k-guarded (ChainDb#switchToFork), so this is a fail-closed second gate
          // that
          // also stops us re-following a peer that keeps offering the bad fork.
          if (rollbackDeeperThanK(rollBackward.point())) {
            // #183 (LF-2): an UNTRUSTED peer's k+-deep RollBackward is dropped + banned (as
            // before).
            // But a TRUSTED seed's deep RollBackward is a re-anchor request onto its authoritative
            // chain, not an attack — never ban it (that would strand bean + wedge it). We still
            // roll
            // NOTHING here (this ChainSync gate never truncates settled history); the committed
            // re-anchor happens in selectAndMaybeSwitch's REJECTED_TOO_DEEP path once the seed's
            // fragment out-scores our wrong-fork tip. Drop this peer's cursor so it re-intersects.
            if (TrustedPeerReanchorPolicy.isTrusted(peer, seedPeers)) {
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format(
                      "[multipeer] trusted seed %s requested a rollback to %s deeper than k=%d —"
                          + " NOT banning (it is authoritative); re-intersecting to re-anchor"
                          + " (#183)",
                      peer, rollBackward.point(), securityParamK));
              return false;
            }
            registry.ban(peer);
            LOG.log(
                System.Logger.Level.WARNING,
                String.format(
                    "[multipeer] peer %s BANNED — rollback to %s is deeper than k=%d below our tip;"
                        + " refusing to truncate settled history (#110)",
                    peer, rollBackward.point(), securityParamK));
            return false;
          }
          if (!state.fragment.rollback(
              rollBackward.point().slotNo(), rollBackward.point().hash())) {
            return false; // below the anchor or mismatched (slot, hash) → re-intersect on reconnect
          }
          // Rewind the validator's nonce/opcert state in lock-step with the fragment.
          // BEAN-AR-20260818-15: false means the undo journal could not reach that point — it had
          // already dropped steps, which the #184 anchor-hold makes reachable because the fragment
          // retains far more headers than the journal keeps. The nonce is then still evolved past
          // the rollback point, so every header of the re-anchored fork would false-reject against
          // a
          // wrong eta. Take the existing re-intersect path instead of continuing with state we
          // cannot vouch for.
          if (!state.validator.rollbackTo(rollBackward.point().slotNo())) {
            LOG.log(
                System.Logger.Level.WARNING,
                String.format(
                    "[multipeer] peer %s: nonce undo journal does not reach %s — dropping this"
                        + " peer's validator state to re-intersect rather than follow on a"
                        + " mis-evolved eta (BEAN-AR-20260818-15)",
                    peer, rollBackward.point()));
            return false; // re-intersect on reconnect, same as a below-anchor fragment rollback
          }
          state.pending = 0; // the buffered run was truncated; re-buffer from the new tip
        }
        return true;
      }
    }
  }

  /**
   * #77: react to a follow-path header {@code extend} failure — either ban {@code peer} (a genuine
   * single / sub-quorum adversary, unchanged behaviour) or FAIL OPEN (a likely bean bug: a quorum
   * of distinct peers, and/or the configured seed, all reject the SAME header). The pure
   * ban-vs-open choice is {@link FailOpenDecision}; the evidence is {@link #rejectTracker}.
   *
   * <p><b>Chosen fail-open action — hold, don't ban, keep trying.</b> Failing open does
   * <em>not</em> adopt the rejected header (validation is never weakened — the ledger stays
   * byte-correct); it only declines to ban and alerts. The caller then reconnects + re-intersects
   * this peer, so bean holds at its current tip and keeps retrying while the operator fixes the
   * underlying validation bug (or the σ/nonce settles at the next boundary). This is strictly safer
   * than "adopt-and-alert to unstick" (which would build on an unvalidated header) and it is what
   * un-wedges the node: the seed and every honest peer stay in service, so there is always a peer
   * to recover from. When the fail-open is globally disabled ({@code
   * -Dcardano.bean.follow.failopen.off}) this always bans.
   */
  private void failOpenOrBan(String peer, BlockHeader header) {
    String hashHex = HEX.formatHex(header.headerHash());
    FollowRejectTracker.Snapshot evidence = rejectTracker.record(hashHex, peer);
    FailOpenDecision.Result decision =
        FailOpenDecision.classify(evidence.rejectors(), seedPeers, FAIL_OPEN_QUORUM);
    if (FAIL_OPEN_ENABLED && decision.failOpen()) {
      // FOLLOW-7: reverse the earlier sub-quorum bans on this same header. Before the quorum
      // tripped,
      // each rejector of this hash was a lone / sub-quorum reject and so was BANNED (the else
      // branch
      // below). Now that the hash has flipped to FAIL_OPEN — a likely bean bug, not adversaries —
      // those honest peers were banned by mistake; lift the bans so they become followable again on
      // their next reconnect + re-register. Without this each false-rejected canonical header
      // permanently costs up to quorum-1 honest peers (the ban set only ever grew), the exact
      // durability hole #77 set out to close. Idempotent: a later rejector re-enters this branch
      // but
      // unban() no-ops for the already-lifted peers, so nothing is re-logged.
      // NET2-2: lift the earlier bans only when a configured seed vouched for this header
      // (seedRejected) or when no seeds are configured at all (the seedless quorum path). With
      // seeds configured and none among the rejectors, the quorum is pure non-seed agreement —
      // possibly sybils in a revolving door — so the earlier bans stand; the current peer still
      // fails open below (no new ban, hold + retry).
      List<String> lifted = new ArrayList<>();
      if (decision.seedRejected() || seedPeers.isEmpty()) {
        for (String rejector : evidence.rejectors()) {
          if (registry.unban(rejector)) {
            lifted.add(rejector);
          }
        }
      }
      // Alert only when a NEW distinct peer joins the rejector set — so the reconnect-poll re-offer
      // of the same header from the same peer never spams the log, but a growing agreement does.
      if (evidence.added()) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠ [follow-fail-open] %d peer(s)%s serve rejected header %s… at slot %d — likely a"
                    + " bean validation bug, not adversaries; NOT banning, holding + retrying"
                    + " (rejectors=%s)",
                decision.distinctRejectors(),
                decision.seedRejected() ? " incl. configured seed" : "",
                hashHex.substring(0, Math.min(16, hashHex.length())),
                header.slot(),
                evidence.rejectors()));
      }
      if (!lifted.isEmpty()) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠ [follow-fail-open] lifted %d earlier ban(s) on the now-fail-open header %s…: %s",
                lifted.size(), hashHex.substring(0, Math.min(16, hashHex.length())), lifted));
      }
      return; // failed open — the peer is NOT banned; the follow does not wedge
    }
    registry.ban(peer); // single / sub-quorum adversary → still banned, as today
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "[multipeer] peer %s BANNED — invalid/non-linking header at slot %d",
            peer, header.slot()));
  }

  /** Adopt the buffered run (if any): run the cross-peer select, which fetches it in one batch. */
  private void flush(String peer, PeerState state) {
    if (state.pending == 0) {
      return;
    }
    state.pending = 0;
    // Capture this peer's validator η in ITS OWN thread (this runs on the peer's runPeer thread),
    // so
    // the cross-peer publish in selectAndMaybeSwitch never races a peer mutating its validator. The
    // map always holds each peer's latest η; the winner's is published to the producer on adoption.
    if (liveEpochNonce != null) {
      nonceByPeer.put(
          peer,
          new EpochNonceSnapshot(
              state.validator.currentEpoch(),
              state.validator.epochNonce(),
              state.validator.nextEpochNonce(),
              state.validator.nextEpochNonceFrozen()));
    }
    // FOLLOW-10: the eager per-candidate body application (setEagerCandidateLedger) was removed —
    // it
    // was a no-op on every production follow. The committed single-selected-chain A1 path drives
    // the
    // UTxO; the cross-peer fork choice runs next.
    selectAndMaybeSwitch();
  }

  /**
   * WS78: fork selection is node-wide work wherever it runs — on the {@code chain-select} ticker or
   * on a peer's thread at the end of its flush. It may leave the chain store and the sinks
   * half-switched, so an {@link Error} inside it halts the node (NodeFatal) instead of ending only
   * the thread it happened to run on. Every exception keeps its existing handling: the ticker
   * counts it ({@link #runSelectionTick}), a peer thread reconnects ({@link #runPeer}), and the
   * reorg rolls the store and the sinks back first ({@link ReorgCoordinator}). A peer's fetched
   * body is checked on the per-connection fetch task (WS81, {@link #checkOnFetchTask}), so a body
   * that fails its check ends that peer's connection and never reaches this guard.
   *
   * <p>One exception is turned into an outcome: a branch block that fails when it is applied to the
   * ledger sinks ends only its own candidate, and selection goes on with the others ({@link
   * #onBranchBlockRejected}), as upstream does ({@code ouroboros-consensus}, {@code
   * release-ouroboros-consensus-4.2.0.0}, {@code Storage/ChainDB/Impl/ChainSel.hs:1160-1183} and
   * {@code :1313-1344}).
   */
  void selectAndMaybeSwitch() {
    try {
      selectAndMaybeSwitchUnguarded();
    } catch (Error fatal) {
      NodeFatal.fail(Thread.currentThread().getName() + " (fork selection)", fatal);
      throw fatal;
    } catch (RuntimeException failed) {
      // WS81 item 3: a storage failure is node-wide on whichever thread fork selection runs.
      NodeFatal.failIfNodeWide(Thread.currentThread().getName() + " (fork selection)", failed);
      throw failed;
    }
  }

  /**
   * The single cross-peer decision: pick the best candidate over all peers, and if it beats our
   * chain, fetch its branch from that peer and reorg. Synchronized so only one switch happens at a
   * time (peers maintain fragments concurrently; the chain mutates serially).
   */
  private void selectAndMaybeSwitchUnguarded() {
    // INVARIANT (DEF-6a/#125): no unbudgeted network read may run inside selectionMonitor — route
    // any fetch through budgetedSessionFetch (4s budget, abandon-on-expiry -> CANNOT_FETCH, retry
    // next tick). A bare fetch here lets one hung peer freeze the adopted tip for the full mux
    // timeout (forge-on-fork orphans, deep reorgs). Pinned by ArchitectureTest
    // .everyMultiPeerFetchRangeIsBudgetedOrTheAdapterDelegation +
    // Regression_125_reorg_fetch_budget.
    synchronized (selectionMonitor) {
      long tickStartNanos = System.nanoTime();
      SelectView ourTip = chainDbTipView().orElse(GENESIS_FLOOR);
      Map<String, SelectView> tips = registry.candidateTips();
      // #133: refresh the producer's best-validated-candidate cache from THIS snapshot (off the
      // forge path), so the forge gate reads a volatile instead of re-scanning candidateTips.
      bestCandidateBlockNoCache = maxBlockNo(tips);
      // P1.1 (#143): also publish the best validated candidate's FULL view + tip hash together as
      // one
      // consistent snapshot, so the forge gate can VRF-tiebreak an equal-height fork (not just
      // compare heights). Read on this same follow path, off the forge thread.
      // CRITICAL-5: publish the atomic forge-gate snapshot (best candidate + boosts + ourTipHash)
      // in ONE volatile write; per-iteration weighted publication below overwrites before use.
      PerasWeightSnapshot perasSnap = currentPerasSnapshot();
      forgeGateSnapshotCache = buildForgeGateSnapshot(perasSnap, tips);
      if (tips.isEmpty()) {
        weightedPeerAheadCache = false;
        maybeReanchorStaleOwnFork(ourTip, tips);
        return;
      }
      Map<String, AnchoredFragmentView> remainingCandViews = new java.util.HashMap<>();

      Map<String, SelectView> remainingTips = tips;
      while (!remainingTips.isEmpty()) {
        final SelectView tipForDecision = ourTip; // ourTip is re-read after a switch below
        java.util.function.Consumer<MultiPeerSelection.CrossingRejoinDecision> crossingMonitor =
            cross -> {
              // Throttled to one line per NEW would-be target: a persisting crossing must not
              // spam every selection tick while the soak collects it.
              if (!cross.peer().equals(lastCrossingMonitorPeer)
                  || cross.candidate().blockNo() != lastCrossingMonitorHeight) {
                lastCrossingMonitorPeer = cross.peer();
                lastCrossingMonitorHeight = cross.candidate().blockNo();
                LOG.log(
                    System.Logger.Level.WARNING,
                    String.format(
                        "[crossing-rejoin MONITOR] would rejoin to peer %s at height %d slot"
                            + " %d (out-of-window smaller VRF, no mirror); outcome: kept ours"
                            + " at height %d (monitor — no adopt)",
                        cross.peer(),
                        cross.candidate().blockNo(),
                        cross.candidate().slot(),
                        tipForDecision.blockNo()));
              }
            };
        Optional<String> winner;
        if (!perasSnap.isEmpty()) {
          // CRITICAL-1: evaluate weighted selection INSIDE the loop on EVERY iteration, over
          // views rebuilt for the current tip/peers. NEVER fall through to legacy bestPeer.
          AnchoredFragmentView perasOurView = null;
          Map<String, AnchoredFragmentView> candViews = new java.util.HashMap<>();
          try {
            perasOurView = ourFragmentView().orElse(null);
            if (perasOurView != null) {
              candViews = splicedCandViews(perasOurView, remainingTips.keySet());
            }
          } catch (RuntimeException viewFailure) {
            perasOurView = null;
            candViews = new java.util.HashMap<>();
          }
          if (perasOurView == null) {
            // Fail closed: keep ours, publish INACTIVE forge boosts, throttled warning.
            weightedPeerAheadCache = false;
            forgeGateSnapshotCache =
                buildForgeGateSnapshot(PerasWeightSnapshot.EMPTY, remainingTips);
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastPerasFailClosedLogMillis >= 15_000L) {
              lastPerasFailClosedLogMillis = nowMs;
              LOG.log(
                  System.Logger.Level.WARNING,
                  "[multipeer] Peras weighted views unavailable — failing closed (keeping ours,"
                      + " no legacy raw-blockNo adoption)");
            }
            return;
          }
          remainingCandViews = candViews;
          forgeGateSnapshotCache =
              forgeSnapshotFromViews(perasSnap, perasOurView, candViews, remainingTips);
          winner =
              selection.bestPeerWeighted(
                  perasOurView,
                  candViews,
                  chainDb.maxRollbackDepth(),
                  crossingRejoinMode,
                  crossingMonitor);
          // MEDIUM-1 + follow-up: only the FIRST iteration publishes peer-ahead — a CANNOT_FETCH
          // retry over the shrunken remaining set must not clobber it back to false.
          if (remainingTips.size() == tips.size()) {
            weightedPeerAheadCache = winner.isPresent();
          }
        } else {
          winner =
              selection.bestPeer(
                  tipForDecision, remainingTips, crossingRejoinMode, crossingMonitor);
          if (remainingTips.size() == tips.size()) {
            weightedPeerAheadCache =
                peerAheadByHeight(ourTip.blockNo(), maxBlockNo(remainingTips)); // MEDIUM-1
          }
          forgeGateSnapshotCache =
              new ForgeSyncGate.ForgeGateSnapshot(
                  bestCandidateSnapshot(remainingTips),
                  ForgeSyncGate.WeightedBoosts.INACTIVE,
                  currentTipHash());
        }
        if (winner.isEmpty()) {
          // Fix 1 (adopt-side fork-lock escape): bestPeer kept bean's own chain. On the leios
          // producer
          // path a strictly-HIGHER stale own-fork has no other escape (clause-1 needs the network
          // to
          // out-grow us by block-number — unbounded), so actively re-anchor to a fresher network
          // candidate when the far-behind + drought + fresher-slot gate holds. Default OFF (no-op).
          if (remainingTips.size() == tips.size()) {
            maybeReanchorStaleOwnFork(ourTip, tips);
          }
          return; // our chain is preferred (or no remaining candidate beats our tip)
        }
        // #184 (LF-3): prefer the operator-trusted seed's chain at an equal-height DIVERGENCE. When
        // the
        // strict-Praos winner is an UNTRUSTED peer whose tip is the same height as a trusted seed's
        // but
        // a DIFFERENT block (a genuine competing fork — e.g. an untrusted --ledger-peers peer that
        // forked from the seed's canonical), adopt the TRUSTED seed's block instead: the seed is
        // authoritative, so building on the untrusted sibling strands bean on a minority fork it
        // must
        // then reorg back off. This only redirects the knife-edge equal-height tie — a
        // strictly-longer
        // chain (from either) still wins by length, so an untrusted peer on the SAME chain as the
        // seed
        // keeps serving fast catch-up unchanged (the seed is not a throughput gate).
        // Peras P2 AUDIT (preferTrustedSeedAtEqualHeight): the redirect compares raw equal
        // HEIGHT only. Under --peras it must never displace a HEAVIER weighted winner for a
        // lighter trusted sibling at the same height — gateTrustedRedirect refuses the redirect
        // when the seed's normalized total weight is strictly below the winner's (empty
        // snapshot: legacy). Single assignment keeps `peer` effectively final for the lambdas.
        String trustedChosen = preferTrustedSeedAtEqualHeight(winner.get(), remainingTips);
        String peer =
            gateTrustedRedirect(trustedChosen, winner.get(), perasSnap, remainingCandViews);
        if (!peer.equals(winner.get())) {
          // HIGH-4: warn only AFTER gateTrustedRedirect approves the redirect.
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "[multipeer] equal-height divergence at block %d: preferring trusted seed %s over"
                      + " untrusted %s (converge on canonical, not a minority fork; #184)",
                  remainingTips.get(winner.get()).blockNo(), peer, winner.get()));
        }
        CandidateFragment fragment = registry.fragment(peer).orElse(null);
        PeerSession session = sessions.get(peer);
        if (fragment == null || session == null) {
          if (remainingTips == tips) {
            remainingTips = new HashMap<>(tips);
          }
          remainingTips.remove(peer);
          remainingCandViews.remove(peer);
          continue; // the peer vanished mid-decision
        }
        // FOLLOW-3 (2026-07-13 review §A): take the (anchorHash, headers) pair ATOMICALLY. Reading
        // the
        // two separately can straddle a concurrent extend() at maxLength — the window slides the
        // anchor
        // past the headers between the reads, the executor's linkage fails, and an honest catch-up
        // peer
        // is banned for the torn read. The snapshot guarantees the anchor links to headers[0].
        // Reused
        // below for the header-format observation + fetch metric so the whole pass sees one view.
        CandidateFragment.Snapshot fragSnap = fragment.snapshot();
        BlockHeader alreadyRefused = firstRefusedAtAdopt(fragSnap.headers());
        if (alreadyRefused != null) {
          dropRefusedCandidate(
              peer,
              session,
              new ProtocolException(
                  "candidate carries the block at slot "
                      + alreadyRefused.slot()
                      + " that this node already refused at adoption"));
          if (remainingTips == tips) {
            remainingTips = new HashMap<>(tips);
          }
          remainingTips.remove(peer);
          remainingCandViews.remove(peer);
          continue;
        }
        ChainDbReorgExecutor executor =
            gated(new ChainDbReorgExecutor(chainDb, coordinator, branchBuilderFor(peer, session)));
        // FOLLOW-5 (2026-07-13 review §A): the candidate tip this switch adopts. The reorg
        // re-checks
        // it
        // against the LIVE tip immediately before committing (stillPreferredAtCommit), so a forge
        // that
        // lands on our tip during the body fetch (ForgeLoop.addBlock runs off selectionMonitor) is
        // not
        // rolled off without the equal-height VRF tie-break.
        List<BlockHeader> snapHeaders = fragSnap.headers();
        SelectView candidateTip =
            snapHeaders.isEmpty()
                ? ourTip
                : SelectView.from(snapHeaders.get(snapHeaders.size() - 1));
        // The pre-attempt fetch-failure mark: the builder below overwrites it on every failed
        // fetch, so identity-unchanged afterwards means this attempt never fetched (e.g. the
        // torn-anchor early return) and there is no SHORT to fold into the stale streak.
        FetchFailureMark fetchFailureBefore = lastFetchFailure;
        ChainDbReorgExecutor.ExecReport report =
            executor.executeReport(
                fragSnap.anchorHash(),
                snapHeaders,
                () -> stillPreferredAtCommit(peer, candidateTip));
        // P0: the attempt above may have adopted (or rejected) the tentatively published block.
        reconcileTentative();
        ChainSelection.Outcome outcome = report.outcome();
        // The shallow report stays in `report` (rollback depth and the detector's header list).
        // Round 11 item 2: the committed tip is traced at the store switch, so no report needs
        // to be carried for tracing anymore.
        boolean trustedSeedReanchorHeld = false;
        if (report.rejected() != null) {
          // A rejection that kept a prefix never reaches the SWITCHED call below. Trace that
          // prefix here. A deep rejection is traced inside reAnchorToTrustedPeer, from its report.
          traceCommitted(report);
          onBranchBlockRejected(peer, session, report.rejected());
          // A forward extension keeps the valid blocks before the rejected one: compare the
          // remaining candidates with the tip as it is now.
          ourTip = chainDbTipView().orElse(GENESIS_FLOOR);
        }
        if (outcome == ChainSelection.Outcome.REJECTED_TOO_DEEP) {
          // #183 (LF-2): a candidate whose preferred chain forks DEEPER THAN k below our tip. The
          // ban
          // here is a long-range-attack defense for UNTRUSTED peers — honest Praos never needs a >k
          // fork. But when the peer is an operator-configured TRUSTED seed/bootstrap, that same
          // divergence means BEAN adopted the wrong fork (a minority fork after a fast resync, or a
          // testnet respin), NOT that the seed is attacking: the seed is authoritative. Banning it
          // strands bean on its wrong fork with no path back to canonical and WEDGES the node (the
          // live symptom: frozen at block N while the seed held a validated chain ahead). So a
          // trusted
          // peer is NEVER banned — instead we RE-ANCHOR onto its chain via a bounded deep rollback.
          switch (TrustedPeerReanchorPolicy.onDeepFork(peer, seedPeers)) {
            case BAN -> {
              registry.ban(
                  peer); // a >k fork honest Praos never requires (untrusted → attack defense)
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format("[multipeer] peer %s BANNED — fork deeper than k", peer));
            }
            case REANCHOR -> {
              ReanchorResult deep =
                  reAnchorToTrustedPeer(peer, fragment, session, report); // never ban the seed
              outcome = deep.outcome();
              // A HELD re-anchor (the ancestor settled off the store) must end the tick — see the
              // fall-through guard below.
              trustedSeedReanchorHeld = outcome != ChainSelection.Outcome.SWITCHED;
            }
          }
        }
        // #184b (LF-4): the tip did NOT advance this tick while a candidate out-scored us — pin
        // WHY,
        // precisely and throttled, so a live run says the death point (a forward catch-up whose
        // byte-
        // chunked body fetch still timed out vs a genuine deep fork the coordinator refused)
        // instead
        // of
        // guessing. This is the instrumentation the prior LF passes lacked.
        if (outcome != ChainSelection.Outcome.SWITCHED) {
          logStuckAdopt(peer, report, outcome);
          // Adopt-stuck watch: remember the last ATTEMPTED-but-not-adopted outcome so the follow
          // loop's adopt-stuck watchdog can tell "peers ahead + we cannot fetch/verify their
          // bodies"
          // (CANNOT_FETCH — the alarming class) from a correctly-rejected >k deep fork
          // (REJECTED_TOO_DEEP) or a benign KEPT (the candidate did not out-score us — NOT
          // recorded,
          // so a KEPT tick can never clobber a recent real failure).
          // C5: an enforcing gate's HELD_UNJUDGED (preferred, fetched, not judgeable here) and its
          // REJECTED_INVALID are recorded too, so a hold, or a refusal of the chain the peers are
          // ahead on, that persists is an alarm, not a silent stall. Neither is a ban or a peer
          // failure.
          if (outcome == ChainSelection.Outcome.CANNOT_FETCH
              || outcome == ChainSelection.Outcome.REJECTED_TOO_DEEP
              || outcome == ChainSelection.Outcome.HELD_UNJUDGED
              || outcome == ChainSelection.Outcome.REJECTED_INVALID) {
            lastAdoptStuckOutcome =
                new AdoptOutcomeStamp(
                    System.currentTimeMillis(), outcome, report.tipBlockNo(), peer);
          }
          if (outcome == ChainSelection.Outcome.CANNOT_FETCH) {
            consecutiveCannotFetch.merge(peer, 1, Integer::sum);
            peerMetrics.recordFailure(ShadowGovernor.addressFor(peer));
            // Stale-SHORT re-handshake: an equal-height 1-block reorg whose bodies the peer
            // keeps refusing (MsgNoBlocks) is invisible to every height-gated watchdog, so a
            // bounded identical streak actively re-intersects instead of retrying forever.
            trackStaleShortFetch(peer, session, fragment, snapHeaders, fetchFailureBefore);
          }
          // DEF-01 (R-M1b/c): fall through in the same tick to the next candidate whose tip beats
          // ours
          //
          // EXCEPT after a HELD trusted-seed re-anchor. reAnchorToTrustedPeer's contract is to
          // "hold without banning, letting the reconnect / multi-point re-intersect (#67)
          // re-anchor the fragment shallower over the following ticks" — a deliberate WAIT. Falling
          // through here would defeat it twice over: the seed has just been removed from
          // remainingTips, so preferTrustedSeedAtEqualHeight can no longer redirect to it, and the
          // next candidate may be an UNTRUSTED peer holding the equal-height sibling fork that
          // #184 (LF-3) exists to refuse. Adopting it strands bean on the minority fork the seed
          // was about to pull it off — the #183 wedge, re-entered through the fall-through. So a
          // held re-anchor ends the tick, exactly as it did before DEF-01.
          if (trustedSeedReanchorHeld) {
            return;
          }
          // F-TICK: the fall-through must not multiply the #125 lock-hold bound. A budget timeout
          // is a CANNOT_FETCH too, so N hung candidates used to hold selectionMonitor for N x 4 s
          // (the ticker AND every peer thread's flush wait on it). Once this tick has spent one
          // fetch budget, end it; the remaining candidates are retried next tick. Fast refusals
          // still fall through in the same tick, as DEF-01 intends.
          if ((System.nanoTime() - tickStartNanos) / 1_000_000 >= REORG_FETCH_BUDGET_MILLIS) {
            return;
          }
          if (remainingTips == tips) {
            remainingTips = new HashMap<>(tips);
          }
          remainingTips.remove(peer);
          remainingCandViews.remove(peer);
          continue;
        }
        // outcome == ChainSelection.Outcome.SWITCHED:
        consecutiveCannotFetch.remove(peer);
        staleShortFetch.remove(peer);
        adopted++;
        // Adopt-stuck watch: a successful adoption clears the failing state at once, so the
        // watchdog
        // (and the published gauge) recover the instant we make progress.
        lastAdoptStuckOutcome = null;
        // #168 (LX2): the fragment's last header is now bean's canonical tip. Feed its Dijkstra
        // Leios header format (10- vs 12-field) to the detector so a producer in AUTO mode
        // auto-switches its forge once the network definitively moves. Only canonical adopts are
        // observed (a losing fork never reaches here), so a 10-field block a 12-field network
        // rejects never pollutes the window.
        // A-MED-14: first un-observe what this switch rolled OFF the canonical chain (0 on a plain
        // forward extend), so a reorged-away run of 12-field adopts cannot keep the v2 verdict
        // latched. On the #183 trusted deep re-anchor the depth is the shallow attempt's, measured
        // over the same fork point.
        rollbackAdoptedHeaderFormat(report.rollbackDepth());
        // Round 11 item 2: the success case was already emitted post-commit by the coordinator;
        // only a rejected branch's kept prefix still needs its post-hoc line (see
        // traceCommitted).
        observeAdoptedHeaderFormat(committedHeaders(fragSnap.headers(), report));
        // FOLLOW-10: the eager winner-adopt (adoptEagerWinner) was removed — the committed chain
        // store + A1 sink already switched via the coordinator above, and the eager live-view swap
        // was never wired in production.
        // #76: this peer just delivered the freshest chain (its fragment won + we fetched the run
        // from it) — record it as a tip-server so the stickiness governor protects it from churn.
        lastServedAtMillis.put(peer, System.currentTimeMillis());
        // #64: feed the canonical peer-quality metric the FLAG/ENFORCE governor ranks by. This peer
        // served the winning chain (markServed = upstreamyness) and we BlockFetch'd its run
        // (markFetched = fetchynessBlocks; the adopted batch's header count). Keyed by the same
        // content-addressed identity the governor's forward map uses (ShadowGovernor.addressFor).
        PeerAddress qualityId = ShadowGovernor.addressFor(peer);
        peerMetrics.markServed(qualityId);
        peerMetrics.markFetched(qualityId, fragSnap.headers().size());
        // Publish the selected chain's η to the producer (multi-peer η feed): the winner's
        // validator
        // — captured in its own thread — folded every block of the now-selected chain, so its η IS
        // this chain's network η. The producer reads it via LiveEpochNonce#forEpoch.
        if (liveEpochNonce != null) {
          EpochNonceSnapshot snap = nonceByPeer.get(peer);
          if (snap != null) {
            liveEpochNonce.set(
                snap.epoch(), snap.nonce(), snap.nextNonce(), snap.nextNonceFrozen());
          }
        }
        // One line per adopted run (each is a batch of up to BATCH_HEADERS blocks, seconds apart),
        // and (#137) publish the new tip so the producer's event-driven late-spin wakes at once.
        long adoptedRun = adopted;
        chainDb
            .tip()
            .ifPresent(
                t -> {
                  // Partition watch: a peer-fetched branch just advanced our chain — a genuine
                  // NETWORK delivery. Stamp wall-clock + adopted height so the follow loop's
                  // delivery-drought clock restarts; self-forged appends (ForgeLoop.addBlock)
                  // never stamp this, which is the whole point of the blind-spot fix.
                  lastNetworkDelivery = stampAt(System.currentTimeMillis(), t.blockNo());
                  // Partition forge-veto: bump the monotonic delivery epoch so the follow loop
                  // clears any partition-confirmation streak and lifts the forge veto at once.
                  networkDeliveryEpoch.incrementAndGet();
                  LOG.log(
                      System.Logger.Level.INFO,
                      String.format(
                          "[multipeer] adopted run via %s → tip block %d at slot %d (run #%d)",
                          peer, t.blockNo(), t.slotNo(), adoptedRun));
                  if (tipEvents != null) {
                    tipEvents.publish(
                        new TipEvent(
                            t.slotNo(), t.blockNo(), t.hash(), System.currentTimeMillis()));
                  }
                });
        return;
      }
    }
  }

  /**
   * Fix 1 (adopt-side fork-lock escape; RCA
   * lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md §6). Called from {@link
   * #selectAndMaybeSwitch} under {@code selectionMonitor} exactly when {@link
   * MultiPeerSelection#bestPeer} kept bean's own chain. On the leios producer path bean can freeze
   * on a strictly-HIGHER stale own-fork the network takes minutes-per-block to out-grow (the 17-min
   * freeze the RCA root-caused); this converts that passive, unbounded reclaim into an active bound
   * (~drought window) by re-anchoring to a fresher network candidate.
   *
   * <p>Delegates the decision to the pure {@link MultiPeerSelection#staleForkReanchor} (the
   * conjunctive (a)-(d) gate). Gated OFF by default, and additionally only ever armed on the
   * no-relay multi-peer PRODUCER path ({@link MultiPeerSelection#abandonsOwnForkAtEqualHeight}) —
   * never a pure follower / relayed producer. In MONITOR it logs a would-re-anchor line but does
   * NOT act; in ENFORCE it re-anchors. Any uncertain input (no delivery baseline / unknown clock) ⇒
   * KEEP.
   */
  private void maybeReanchorStaleOwnFork(SelectView ourTip, Map<String, SelectView> tips) {
    if (staleForkReanchorMode == MultiPeerSelection.StaleForkReanchorMode.OFF) {
      return; // default: never — byte-identical to today
    }
    if (!selection.abandonsOwnForkAtEqualHeight()) {
      return; // defense in depth: only the no-relay multi-peer producer path (#171/#175)
    }
    NetworkDeliveryStamp delivered = lastNetworkDelivery;
    if (delivered == null) {
      return; // no delivery baseline yet ⇒ drought uncertain ⇒ KEEP
    }
    long now = System.currentTimeMillis();
    long droughtMillis = now - delivered.atMillis();
    long wcSlot = wallClockSlot.getAsLong();
    // Peras P2 AUDIT (staleForkReanchor): legacy clause (a) requires our raw blockNo strictly
    // above the candidate's — under --peras a shorter-but-HEAVIER candidate is the correct
    // re-anchor target and a lighter one must never pull us off a heavier boosted fork. The
    // weighted form encodes both; empty snapshot ⇒ legacy decision exactly.
    Optional<MultiPeerSelection.StaleForkReanchorDecision> decision;
    PerasWeightSnapshot snap = currentPerasSnapshot();
    if (snap.isEmpty()) {
      decision =
          selection.staleForkReanchor(
              ourTip,
              tips,
              wcSlot,
              STALE_FORK_MAX_SLOTS_BEHIND_WALLCLOCK,
              droughtMillis,
              STALL_DELIVERY_DROUGHT_MILLIS);
    } else {
      decision = Optional.empty();
      try {
        Optional<AnchoredFragmentView> ours = ourFragmentView();
        if (ours.isPresent()) {
          decision =
              selection.staleForkReanchorWeighted(
                  ours.orElseThrow(),
                  splicedCandViews(ours.orElseThrow(), tips.keySet()),
                  wcSlot,
                  STALE_FORK_MAX_SLOTS_BEHIND_WALLCLOCK,
                  droughtMillis,
                  STALL_DELIVERY_DROUGHT_MILLIS,
                  chainDb.maxRollbackDepth());
        }
      } catch (RuntimeException viewFailure) {
        decision = Optional.empty();
      }
    }
    if (decision.isEmpty()) {
      return; // not a stale higher own-fork (or a condition unmet/uncertain) ⇒ KEEP
    }
    MultiPeerSelection.StaleForkReanchorDecision d = decision.get();
    // Throttle the greppable line + the enforce attempt to once per drought window: a MONITOR
    // firing
    // never resets the drought (so without this it would log every 200 ms tick), and a failing
    // ENFORCE fetch must not thrash. The first fire is never throttled (field default 0).
    if (now - lastStaleForkReanchorFireMillis < STALL_DELIVERY_DROUGHT_MILLIS) {
      return;
    }
    lastStaleForkReanchorFireMillis = now;
    boolean enforce = staleForkReanchorMode == MultiPeerSelection.StaleForkReanchorMode.ENFORCE;
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "🚨 [multipeer] stale-fork-reanchor %s %s bean tip block %d slot %d (private fork) →"
                + " peer %s candidate block %d slot %d — behind wall-clock %d slots, drought %ds",
            enforce ? "ENFORCE" : "MONITOR",
            enforce ? "re-anchoring" : "would re-anchor",
            ourTip.blockNo(),
            ourTip.slot(),
            d.peer(),
            d.candidate().blockNo(),
            d.candidate().slot(),
            d.wallClockGap(),
            d.droughtMillis() / 1000));
    if (enforce) {
      reanchorStaleOwnForkTo(d.peer());
    }
  }

  /**
   * Fix 1 (ENFORCE action): re-anchor bean off its stale higher own-fork onto {@code peer}'s
   * fresher network chain. A NORMAL reorg — the stale fork is far inside {@code k}, so the
   * candidate's common ancestor is a stored block and {@code allowDeepRollback} stays false. The
   * 2-arg {@link ChainDbReorgExecutor#executeReport(byte[], java.util.List)} uses a {@code () ->
   * true} commit guard ON PURPOSE: the candidate is strictly SHORTER by block-number, so the
   * FOLLOW-5 preferCandidate guard (correct for the normal longest-chain path) would refuse it —
   * but here the conjunctive far-behind + drought + fresher-slot decision has already established
   * bean's higher fork is a stale private fork to abandon. On SWITCHED it resets the
   * delivery-drought clock (so the escape does not re-fire) and bumps the delivery epoch (so the
   * forge veto's partition streak clears) and wakes the producer's late-spin. Called under {@code
   * selectionMonitor}.
   */
  private void reanchorStaleOwnForkTo(String peer) {
    CandidateFragment fragment = registry.fragment(peer).orElse(null);
    PeerSession session = sessions.get(peer);
    if (fragment == null || session == null) {
      return; // the peer vanished between the decision and here — keep, retry next tick
    }
    CandidateFragment.Snapshot fragSnap = fragment.snapshot();
    ChainDbReorgExecutor executor =
        gated(new ChainDbReorgExecutor(chainDb, coordinator, branchBuilderFor(peer, session)));
    ChainDbReorgExecutor.ExecReport report =
        executor.executeReport(fragSnap.anchorHash(), fragSnap.headers());
    // P0: settle the tentative publication against this re-anchor's verdict (see site above).
    reconcileTentative();
    if (report.rejected() != null) {
      traceCommitted(report);
      onBranchBlockRejected(peer, session, report.rejected());
    }
    if (report.outcome() != ChainSelection.Outcome.SWITCHED) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[multipeer] stale-fork-reanchor ENFORCE could not adopt %s this tick (outcome=%s) —"
                  + " retrying next window",
              peer, report.outcome()));
      return;
    }
    adopted++;
    lastAdoptStuckOutcome = null;
    staleShortFetch.remove(peer);
    // A-MED-14: this escape ABANDONS bean's own (higher) fork, so every adopt it observed on that
    // fork must be un-observed before the fresher branch's format is recorded.
    rollbackAdoptedHeaderFormat(report.rollbackDepth());
    // Round 11 item 2: emitted post-commit by the coordinator; see traceCommitted for the
    // rejected prefix.
    observeAdoptedHeaderFormat(committedHeaders(fragSnap.headers(), report));
    long adoptedRun = adopted;
    chainDb
        .tip()
        .ifPresent(
            t -> {
              // This re-anchor IS a network delivery — restart the delivery-drought clock so the
              // escape does not re-fire every tick, and bump the delivery epoch so the forge veto's
              // partition-confirmation streak clears at once.
              lastNetworkDelivery = stampAt(System.currentTimeMillis(), t.blockNo());
              networkDeliveryEpoch.incrementAndGet();
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "[multipeer] stale-fork-reanchor ENFORCE re-anchored via %s → tip block %d at"
                          + " slot %d (run #%d)",
                      peer, t.blockNo(), t.slotNo(), adoptedRun));
              if (tipEvents != null) {
                tipEvents.publish(
                    new TipEvent(t.slotNo(), t.blockNo(), t.hash(), System.currentTimeMillis()));
              }
            });
  }

  /**
   * Test seam (Fix 1): prime the network-delivery drought clock as if a peer-fetched adoption
   * landed at {@code atMillis} on {@code tipBlockNo}, so a unit test can drive {@link
   * #selectAndMaybeSwitch} with a deterministic drought age. Package-visible, test-only — the live
   * path stamps this only on a genuine SWITCHED network delivery.
   */
  void primeDeliveryDroughtForTest(long atMillis, long tipBlockNo) {
    lastNetworkDelivery = stampAt(atMillis, tipBlockNo);
  }

  /**
   * FOLLOW-5 (2026-07-13 review §A): re-read the LIVE chain tip and decide whether the switch to
   * {@code peer}'s {@code candidateTip} is still the one the selection would make — the commit
   * guard the reorg executor evaluates immediately before switching. Between the selection snapshot
   * and the commit, the forge (off {@code selectionMonitor}) can land a competing block on our tip;
   * if the candidate is no longer selected against that fresher tip, the switch aborts (KEPT)
   * rather than roll the fresh forge off.
   *
   * <p><b>A-HIGH-04 (2026-08-17 catalogue): re-run the SELECTION, not the raw strict order.</b>
   * This used to evaluate {@code selection.order().preferCandidate(currentTip, candidateTip)}
   * directly — but under the #171/#175 producer policy that predicate being FALSE is exactly what
   * routes a decision through {@link MultiPeerSelection#bestPeer}'s equal-height self-abandon
   * clause (our own forge wins the VRF tiebreak, which is why keeping it strands the producer on a
   * 100%-orphan private fork). So the guard vetoed every abandoned switch by construction, the
   * executor reported KEPT after fetching the bodies, and the deployed {@code
   * --abandon-equal-height-fork} was inert. Re-folding {@code bestPeer} over the single decided
   * candidate re-checks the SAME policy that selected it against the LIVE tip — which is
   * byte-identical to the old strict predicate whenever the abandon policy is off (every follower /
   * relayed producer), and on the abandon path re-validates that clause's own precondition (equal
   * height, a different block, inside the {@link com.zw3rk.bean.consensus.ChainOrder} VRF window).
   * The forge race FOLLOW-5 exists to catch is preserved on both paths: a forge that lands a
   * strictly-HIGHER block during the fetch leaves the candidate neither strictly preferred nor
   * equal-height, so the switch still aborts. Uses the selection itself, never a re-invented
   * comparator. Called under {@code selectionMonitor}.
   */
  private boolean stillPreferredAtCommit(String peer, SelectView candidateTip) {
    // Peras P2 AUDIT: the commit re-check must agree with weighted selection — a forge landing
    // during the fetch must not resurrect a tip the weighted order now rejects (and vice versa:
    // a cert arriving mid-fetch can make the candidate preferred; the re-check sees it). Empty
    // snapshot (or unbuildable views) ⇒ legacy re-check below, byte-identical.
    PerasWeightSnapshot snap = currentPerasSnapshot();
    if (!snap.isEmpty()) {
      // HIGH-3: fail closed on unavailable/throwing views; otherwise the SAME weighted
      // selection (incl. producer abandon/crossing) that chose the switch re-validates it.
      try {
        Optional<AnchoredFragmentView> ours = ourFragmentView();
        Optional<AnchoredFragmentView> cand =
            ours.isPresent() ? splicedCandidateView(ours.orElseThrow(), peer) : Optional.empty();
        if (ours.isEmpty() || cand.isEmpty()) {
          return false;
        }
        return selection
            .bestPeerWeighted(
                ours.orElseThrow(),
                Map.of(peer, cand.orElseThrow()),
                chainDb.maxRollbackDepth(),
                crossingRejoinMode,
                null)
            .isPresent();
      } catch (RuntimeException viewFailure) {
        return false;
      }
    }
    SelectView currentTip = chainDbTipView().orElse(GENESIS_FLOOR);
    // F2: the commit re-check honors the same staging — MONITOR must not adopt on 2c grounds a
    // selection it never made (a null sink evaluates silently there).
    return selection
        .bestPeer(currentTip, Map.of(peer, candidateTip), crossingRejoinMode, null)
        .isPresent();
  }

  /**
   * #184 (LF-3): given the strict-Praos selection winner, prefer an operator-trusted seed's block
   * at an equal-height <em>divergence</em>. If {@code winner} is an untrusted peer and some trusted
   * seed offers a candidate at the SAME block height but a DIFFERENT block (a genuine competing
   * fork), the trusted seed's peer id is returned instead — the seed is authoritative, so bean
   * converges on its canonical rather than stranding on the untrusted sibling. Otherwise {@code
   * winner} is returned unchanged: a strictly-longer chain (from either) already won by length in
   * {@link MultiPeerSelection}, so an untrusted peer on the seed's own chain keeps serving fast
   * catch-up. Called under {@code selectionMonitor}.
   */
  private String preferTrustedSeedAtEqualHeight(String winner, Map<String, SelectView> tips) {
    String chosen =
        TrustedPeerReanchorPolicy.preferTrustedSeedAtEqualHeight(
            winner,
            tips,
            seedPeers,
            // ZD168: view+hash from ONE header (tipWithHash), used only while it is the snapshot's.
            peer ->
                TrustedPeerReanchorPolicy.hashIfSnapshotCurrent(
                    tips.get(peer),
                    registry.fragment(peer).flatMap(CandidateFragment::tipWithHash)),
            TrustedPeerReanchorPolicy.hashTieEnforced());
    return chosen;
  }

  /**
   * #183 (LF-2): re-anchor onto an operator-trusted seed's authoritative chain after our reorg was
   * refused as a {@code >k} fork. The seed defines canonical, so a deep divergence means bean is on
   * the wrong fork (a minority fork after a fast resync, or a testnet respin) and must roll back
   * past {@code k} to converge — the alternative (banning the seed) removes the only peer holding
   * canonical and wedges the node. This retries the reorg with the depth bound bypassed ({@link
   * ChainDbReorgExecutor} {@code allowDeepRollback=true}), which is safe <em>only</em> because the
   * peer is trusted; every other check (the common ancestor must be a real stored block; the branch
   * must link) is unchanged, so it never fabricates history.
   *
   * <p><b>Bounded, non-thrashing.</b> The re-anchor runs at most once per {@link
   * #RE_ANCHOR_BACKOFF_MILLIS} per peer: when the deep reorg can complete (the common ancestor is
   * still a stored block, the usual case within the retained volatile fragment) it adopts and
   * returns {@link ChainSelection.Outcome#SWITCHED}; when it cannot yet (the ancestor settled off
   * the store — a full re-sync is needed) it holds without banning, letting the reconnect /
   * multi-point re-intersect (#67) re-anchor the fragment shallower over the following ticks.
   * Called under {@code selectionMonitor}.
   *
   * @return {@link ChainSelection.Outcome#SWITCHED} and the deep report if the re-anchor adopted
   *     the trusted chain, {@link ChainSelection.Outcome#HELD_UNJUDGED} when the enforcing ledger
   *     gate could not judge it (C5), else {@link ChainSelection.Outcome#REJECTED_TOO_DEEP} (held,
   *     never banned). The deep report is kept either way: a rejection's retained prefix is traced
   *     here; a switch's committed tip was already traced post-commit by the coordinator (round 11
   *     item 2). A backoff returns no report.
   */
  private ReanchorResult reAnchorToTrustedPeer(
      String peer,
      CandidateFragment fragment,
      PeerSession session,
      ChainDbReorgExecutor.ExecReport shallowReport) {
    long now = System.currentTimeMillis();
    Long last = lastReanchorAttemptMillis.get(peer);
    if (last != null && now - last < RE_ANCHOR_BACKOFF_MILLIS) {
      // Backing off: a very recent re-anchor attempt did not stick. Do NOT re-run the deep reorg
      // this tick (the seed stays followed + unbanned; the fragment re-anchors on reconnect).
      return new ReanchorResult(ChainSelection.Outcome.REJECTED_TOO_DEEP, null);
    }
    lastReanchorAttemptMillis.put(peer, now);
    long ourBlockNo = chainDbTipView().map(SelectView::blockNo).orElse(Long.MIN_VALUE);
    long trustedBlockNo = fragment.tip().map(SelectView::blockNo).orElse(Long.MIN_VALUE);
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "[multipeer] trusted seed %s offers a chain forked deeper than k below our tip (our"
                + " block %d, seed block %d, ancestor block %d depth %d vs k=%d) — RE-ANCHORING"
                + " onto the trusted canonical chain instead of banning (bean was on the wrong"
                + " fork; #183)",
            peer,
            ourBlockNo,
            trustedBlockNo,
            shallowReport.ancestorBlockNo(),
            shallowReport.rollbackDepth(),
            securityParamK));
    // Retry the reorg with the depth bound bypassed — trusted-only. #184b: the byte-bounded
    // chunking
    // (default, via the 4-arg ctor) also chunks THIS deep re-anchor's post-fork forward catch-up,
    // so
    // the reorg to the trusted seed actually completes in fetchable steps rather than dying on one
    // unfetchable all-or-nothing fetch. Reuses the exact same branch builder as the normal path.
    // The deepReanchorGuard (RCA option 3) is passed so a rollback below the settled UTxO overlay's
    // flushed frontier — the case the volatile truncate cannot value-undo — re-derives the live
    // UTxO
    // from local storage (the in-node equivalent of a genesis resync); null on a non-LSM follow.
    ChainDbReorgExecutor deepExecutor =
        gated(
            new ChainDbReorgExecutor(
                chainDb,
                coordinator,
                branchBuilderFor(peer, session),
                /* allowDeepRollback= */ true,
                deepReanchorGuard));
    // FOLLOW-3: atomic (anchorHash, headers) — never a torn pair (see selectAndMaybeSwitch).
    CandidateFragment.Snapshot fragSnap = fragment.snapshot();
    ChainDbReorgExecutor.ExecReport report =
        deepExecutor.executeReport(fragSnap.anchorHash(), fragSnap.headers());
    // P0: settle the tentative publication against the deep re-anchor's verdict (see site above).
    reconcileTentative();
    if (report.rejected() != null) {
      traceCommitted(report);
      onBranchBlockRejected(peer, session, report.rejected());
      return new ReanchorResult(
          ChainSelection.Outcome.REJECTED_TOO_DEEP, report); // held: never banned
    }
    ChainSelection.Outcome outcome = report.outcome();
    if (outcome == ChainSelection.Outcome.SWITCHED) {
      lastReanchorAttemptMillis.remove(peer); // converged (a chunk landed) — clear the backoff
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[multipeer] RE-ANCHORED onto trusted seed %s → adopted a chunk of its chain (deep"
                  + " rollback past k; +%d blk / %.1f MB, %d ahead remaining)",
              peer,
              report.chunkBlocks(),
              report.chunkBytes() / (1024.0 * 1024.0),
              Math.max(0, report.suffixBlocks() - report.chunkBlocks())));
    } else {
      // #184b: say the REAL reason precisely — the old blanket "common ancestor not yet a stored
      // block" lied (it printed for ANY non-switch, incl. a refused deep rollback or an unfetchable
      // chunk). Now the report disambiguates: ancestor absent from the store (settled off it →
      // needs
      // a shallower re-intersect / re-sync) vs a fetched-but-refused deep rollback (the fork point
      // is
      // settled BELOW the volatile window → a bounded rollback cannot reach it) vs an unfetchable
      // chunk (bodies did not arrive in budget → retry).
      String reason;
      if (!report.ancestorStored()) {
        reason =
            "common ancestor is not a stored block (settled off the store) — awaiting a shallower"
                + " re-intersect";
      } else if (outcome == ChainSelection.Outcome.CANNOT_FETCH || !report.bodiesFetched()) {
        reason =
            String.format(
                "chunk bodies did not arrive in budget (%d blk / %.1f MB) — retrying",
                report.chunkBlocks(), report.chunkBytes() / (1024.0 * 1024.0));
      } else if (outcome == ChainSelection.Outcome.HELD_UNJUDGED) {
        // C5: the enforcing ledger gate could not judge the trusted chain from its ancestor (the
        // ledger state there is not retained). Not a depth refusal: say so, and keep the outcome so
        // the adopt-stuck watchdog alarms on a hold that does not clear.
        reason =
            String.format(
                "the ledger gate cannot judge the trusted chain from its ancestor (block %d, depth"
                    + " %d): the ledger state there is not retained, so it is HELD unjudged (needs"
                    + " a re-sync, or -D%s=monitor to adopt it unjudged)",
                report.ancestorBlockNo(),
                report.rollbackDepth(),
                MultiPeerBranchLedgerGate.MODE_PROPERTY);
      } else {
        reason =
            String.format(
                "deep rollback REFUSED — the fork point (block %d, depth %d > k=%d) is settled"
                    + " BELOW the volatile window; a bounded rollback cannot reach it (needs a"
                    + " re-sync)",
                report.ancestorBlockNo(), report.rollbackDepth(), securityParamK);
      }
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[multipeer] trusted seed %s re-anchor pending (outcome=%s): %s; holding (NOT"
                  + " banned)",
              peer, outcome, reason));
      // Normalise a non-switch to REJECTED_TOO_DEEP so the caller neither adopts nor bans. C5: a
      // gate hold stays HELD_UNJUDGED (never banned either: the caller bans only on its own BAN
      // policy, never on this result), so the watchdog sees it.
      if (outcome != ChainSelection.Outcome.HELD_UNJUDGED) {
        outcome = ChainSelection.Outcome.REJECTED_TOO_DEEP;
      }
    }
    return new ReanchorResult(outcome, report);
  }

  /** The deep re-anchor's outcome plus the report the caller must not discard. */
  private record ReanchorResult(
      ChainSelection.Outcome outcome, ChainDbReorgExecutor.ExecReport report) {}

  /**
   * The first of {@code headers} this node refused at adoption less than {@link
   * #REFUSED_AT_ADOPT_TTL_MILLIS} ago, or {@code null}. An older entry is evicted: the block may be
   * fetched and applied once more. An entry whose block is on our chain is forgotten and does not
   * count: every sink applied that block, so it is not refused (the stale-own-fork re-anchor can
   * apply a remembered block with success, and it must not then drop every honest candidate that
   * carries it). Called under {@code selectionMonitor}.
   */
  private BlockHeader firstRefusedAtAdopt(List<BlockHeader> headers) {
    if (refusedAtAdopt.isEmpty()) {
      return null;
    }
    long now = refusedAtAdoptClock.getAsLong();
    // The map is in recording order: expired entries are all at the head.
    var oldest = refusedAtAdopt.values().iterator();
    while (oldest.hasNext()
        && now - oldest.next().recordedAtMillis() >= REFUSED_AT_ADOPT_TTL_MILLIS) {
      oldest.remove();
    }
    // R5-S2-15: the TTL sweep above may have emptied the map — skip the per-header hash work.
    if (refusedAtAdopt.isEmpty()) {
      return null;
    }
    for (BlockHeader h : headers) {
      HashKey key = new HashKey(h.headerHash());
      if (!refusedAtAdopt.containsKey(key)) {
        continue;
      }
      if (chainDb.get(h.headerHash()).isPresent()) {
        refusedAtAdopt.remove(key);
        continue;
      }
      return h;
    }
    return null;
  }

  /**
   * A block of {@code peer}'s branch failed when applied. The reorg has already put the store and
   * the sinks back. Remember the block, drop the candidate and end the connection that supplied it;
   * the caller goes on to the next candidate. Called under {@code selectionMonitor}.
   *
   * <p>The one exception is the Leios enforce park ({@link
   * com.zw3rk.bean.node.leios.LeiosCertRbParkedException}): its fallback guard needs the same block
   * presented again for a whole window, so it keeps its existing handling and is rethrown.
   *
   * <p>Upstream: an invalid block ends its candidate, goes into the invalid set, and chain
   * selection continues with the other candidates ({@code ChainSel.hs:1160-1183}, {@code
   * :1313-1344}); the ChainSync client disconnects every peer whose candidate carries it ({@code
   * MiniProtocol/ChainSync/Client.hs:2097-2156}), and the BlockFetch client disconnects the sender
   * ({@code MiniProtocol/BlockFetch/ClientInterface.hs:192-228}), all at {@code
   * release-ouroboros-consensus-4.2.0.0}.
   */
  private void onBranchBlockRejected(
      String peer, PeerSession session, ReorgCoordinator.RejectedBlock rejected) {
    if (rejected.cause() instanceof com.zw3rk.bean.node.leios.LeiosCertRbParkedException park) {
      throw park;
    }
    HashKey key = new HashKey(rejected.point().hash());
    refusedAtAdopt.remove(key); // a re-recorded block moves to the young end
    refusedAtAdopt.put(key, new Refusal(rejected.point().slot(), refusedAtAdoptClock.getAsLong()));
    dropRefusedCandidate(peer, session, rejected.cause());
  }

  /**
   * Drop {@code peer}'s candidate and end its connection, as a peer that sent an invalid body is
   * handled ({@link #checkOnFetchTask}): counted under {@link #BRANCH_ADOPT_ROLE}, logged with the
   * peer and the cause, not banned (its follow thread reconnects after the usual backoff). Called
   * under {@code selectionMonitor}. The forge gate's candidate-height caches are recomputed so they
   * stop advertising the dropped candidate.
   */
  private void dropRefusedCandidate(String peer, PeerSession session, Throwable cause) {
    PeerThreadFailures.connectionFailed(BRANCH_ADOPT_ROLE, peer, cause, session);
    registry.remove(peer);
    nonceByPeer.remove(peer);
    peerMetrics.recordFailure(ShadowGovernor.addressFor(peer));
    // The forge gate reads these: they must stop advertising the candidate just dropped.
    Map<String, SelectView> live = registry.candidateTips();
    bestCandidateBlockNoCache = maxBlockNo(live);
    forgeGateSnapshotCache = buildForgeGateSnapshot(currentPerasSnapshot(), live);
  }

  /** #184b (LF-4): throttle for {@link #logStuckAdopt} (once per this window). */
  private static final long STUCK_DIAG_THROTTLE_MILLIS = 15_000;

  /**
   * #184b (LF-4): the targeted, low-noise instrumentation the prior LF passes lacked — when a
   * candidate out-scores our tip but the tip did NOT advance this tick, print ONE precise line
   * (throttled) that pins the death point, so a live run <em>tells</em> us the cause instead of us
   * guessing A-vs-B:
   *
   * <ul>
   *   <li><b>forward-catch-up</b> ({@code rollbackDepth == 0}) with {@code outcome=CANNOT_FETCH}
   *       and {@code bodiesFetched=false} ⇒ the byte-bounded chunk still did not fetch in budget (a
   *       slow peer, or a single body larger than the byte cap) — the chunk size shown says how
   *       big.
   *   <li><b>deep-fork(&gt;k)</b> ({@code rollbackDepth > k}) with {@code
   *       outcome=REJECTED_TOO_DEEP} and {@code bodiesFetched=true} ⇒ the coordinator refused the
   *       deep rollback: the fork point is settled BELOW the volatile window (a bounded rollback
   *       can't reach it — needs a re-sync).
   *   <li>{@code ancestorStored=false} ⇒ the common ancestor has settled off the store entirely.
   * </ul>
   *
   * Called under {@code selectionMonitor}.
   */
  private void logStuckAdopt(
      String peer, ChainDbReorgExecutor.ExecReport r, ChainSelection.Outcome outcome) {
    long now = System.currentTimeMillis();
    if (now - lastStuckDiagMillis < STUCK_DIAG_THROTTLE_MILLIS) {
      return;
    }
    lastStuckDiagMillis = now;
    String shape =
        r.rollbackDepth() == 0
            ? "forward-catch-up"
            : (r.rollbackDepth() > securityParamK ? "deep-fork(>k)" : "reorg");
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "[multipeer] adopt STUCK via %s (trusted=%b): outcome=%s shape=%s ourTip=%d ancestor=%d"
                + " stored=%b rollbackDepth=%d vs k=%d ahead=%d blk chunk=%d blk / %.1f MB"
                + " bodiesFetched=%b",
            peer,
            registry.isTrusted(peer),
            outcome,
            shape,
            r.tipBlockNo(),
            r.ancestorBlockNo(),
            r.ancestorStored(),
            r.rollbackDepth(),
            securityParamK,
            r.suffixBlocks(),
            r.chunkBlocks(),
            r.chunkBytes() / (1024.0 * 1024.0),
            r.bodiesFetched()));
  }

  /**
   * #184b (LF-4, follow-up): one throttled line pinning WHY a chunk's body fetch failed — TIMEOUT
   * (the wedge signature: the chunk is too big to fetch in the {@code REORG_FETCH_BUDGET_MILLIS}
   * window), SHORT (the peer served fewer bodies than requested), or VERIFY-FAIL (a body did not
   * bind to its header). Distinguishes the fetch failure modes {@link
   * ChainSelection.Outcome#CANNOT_FETCH} conflates, so a chunk that STILL can't be adopted after
   * the byte/count bound says which. Called on the fetch path (inside the executor's build under
   * {@code selectionMonitor}).
   */
  private void logFetchFailure(List<BlockHeader> headers, String reason) {
    long now = System.currentTimeMillis();
    if (now - lastFetchFailDiagMillis < STUCK_DIAG_THROTTLE_MILLIS) {
      return;
    }
    lastFetchFailDiagMillis = now;
    long fromBlk = headers.get(0).blockNo();
    long toBlk = headers.get(headers.size() - 1).blockNo();
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "[multipeer] body-fetch FAILED for %d-block chunk (block %d..%d): %s",
            headers.size(), fromBlk, toBlk, reason));
  }

  /**
   * #168 (LX2): feed the detector the format of the just-adopted canonical tip — the last header of
   * the switched-to fragment. {@code twelveField} is {@code true} iff it is a 12-field Dijkstra
   * Leios header (a 10-field Dijkstra / Conway / other adopt is {@code false}, keeping a producer
   * conservatively on the 10-field forge). One observation per committed switch = the current
   * canonical format. No-op when no detector is wired (a non-producing follow) or the run is empty.
   */
  private void observeAdoptedHeaderFormat(java.util.List<BlockHeader> adoptedHeaders) {
    var detector = leiosHeaderDetector;
    if (detector == null || adoptedHeaders.isEmpty()) {
      return;
    }
    BlockHeader tip = adoptedHeaders.get(adoptedHeaders.size() - 1);
    detector.observe(tip.isDijkstra() && tip.hasLeiosHeaderExtension());
  }

  /**
   * Round 11 item 2: the post-hoc half of the adoption trace. The success case is emitted at the
   * post-commit ({@link ReorgCoordinator}, one committed switch is one event); this covers only a
   * rejected branch's kept prefix (the coordinator cannot emit there — the fold threw before the
   * commit point). Nothing when the attempt appended nothing (already on chain, restored our chain,
   * or the rejected block was first). A kept forward prefix is {@code AddedToCurrentChain}; a kept
   * prefix of a displacing branch is {@code SwitchedToAFork}.
   */
  static void traceCommitted(ChainDbReorgExecutor.ExecReport report) {
    // Round 11 item 2: only a rejected branch's kept prefix reaches this method. A success
    // report returns here — the coordinator already emitted post-commit.
    if (report == null
        || report.rejected() == null
        || report.appended() == ChainDbReorgExecutor.Appended.NOTHING
        || report.committed() == null) {
      return;
    }
    LocliTraceHookup.emit(
        () -> {
          BlockHeader tip = report.committed();
          String newtip = LocliTraceHookup.hex(tip.headerHash()) + "@" + tip.slot();
          return report.displacedChain()
              ? com.zw3rk.bean.observability.trace.TraceEvents.switchedToAFork(newtip)
              : com.zw3rk.bean.observability.trace.TraceEvents.addedToCurrentChain(newtip);
        });
  }

  /**
   * The part of {@code branch} the executor actually committed: a byte- or count-capped catch-up
   * adopts only a leading chunk of the new suffix, so the canonical tip is the chunk's last header,
   * not the fragment's. {@code suffixBlocks} is the branch length past the common ancestor and
   * {@code chunkBlocks} the committed prefix of it. A report with no chunk (the already-on-chain
   * no-op) leaves the whole branch, as before. Package-visible for tests.
   */
  static java.util.List<BlockHeader> committedHeaders(
      java.util.List<BlockHeader> branch, ChainDbReorgExecutor.ExecReport report) {
    if (report.suffixBlocks() <= 0 || report.chunkBlocks() <= 0) {
      return branch;
    }
    int end = branch.size() - report.suffixBlocks() + report.chunkBlocks();
    if (end <= 0 || end >= branch.size()) {
      return branch;
    }
    return branch.subList(0, end);
  }

  /**
   * A-MED-14: un-observe the adopts a reorg just dropped from the canonical chain, BEFORE observing
   * the branch it switched to. Each {@code observe} records one committed switch, so a rollback of
   * {@code droppedBlocks} canonical blocks invalidates at most that many observations — passing the
   * block count is therefore never an under-drop (the detector clamps it to its window, a full
   * reset). Without this, {@code K} adopted-then-reorged 12-field headers keep {@code
   * shouldForgeV2()} latched and the producer forges born-orphan v2 headers a still-10-field
   * canonical chain rejects. Called under {@code selectionMonitor}, on the same path as {@link
   * #observeAdoptedHeaderFormat}.
   */
  private void rollbackAdoptedHeaderFormat(long droppedBlocks) {
    var detector = leiosHeaderDetector;
    if (detector == null || droppedBlocks <= 0) {
      return;
    }
    detector.rollback((int) Math.min(droppedBlocks, detector.window()));
  }

  /**
   * Package-visible seam for {@link #fetchSlotRelease}. The hook receives the removal and, in
   * production, runs it immediately. A test may return without running it and invoke it later.
   */
  void setFetchSlotReleaseForTest(Consumer<Runnable> hook) {
    fetchSlotRelease = hook == null ? Runnable::run : hook;
  }

  /** The peer a live session belongs to, for a log line ({@code "?"} once it has been dropped). */
  private String peerLabelOf(PeerSession session) {
    for (Map.Entry<String, PeerSession> e : sessions.entrySet()) {
      if (e.getValue() == session) {
        return e.getKey();
      }
    }
    return "?";
  }

  /**
   * FOLLOW-1 (2026-07-13 review §A): run a session body fetch under the reorg budget, releasing the
   * session's single-flight slot ({@link #fetchInFlight}) only when THIS attempt's fetch TRULY
   * completes — success, failure, OR the eventual return of a reader a budget timeout abandoned (a
   * mux read parked in {@code awaitUninterruptibly} cannot be interrupted, so it stays live on the
   * channel). On budget expiry we return empty but KEEP the slot held, so the next tick
   * single-flights instead of issuing a second concurrent {@code fetchRange} on the same still-live
   * channel. The caller must already hold the slot ({@code fetchInFlight.putIfAbsent(session,
   * token)} returned {@code null}) and passes that same {@code token} in. Unlike {@link
   * #withinBudget} this tracks true completion via a {@link java.util.concurrent.CompletableFuture}
   * — a plain {@code Future.cancel(true)} cannot, which is exactly why the abandoned reader
   * lingers.
   *
   * <p>{@code CompletableFuture.get} is not ordered after a registered {@code whenComplete}
   * dependent — the result is published first, so {@code get} can return before that dependent
   * runs. Waiting for {@code whenComplete} to release the slot therefore lets a completed-but-not-
   * yet-drained fetch make the very next sequential fetch on this session single-flight itself out
   * ({@code CANNOT_FETCH}) even though nothing is actually in flight any more. So the success (and
   * definite-completion) path releases the slot synchronously, right here, before returning — a
   * compare-and-remove on {@code token} so it can only ever free THIS attempt's slot, never a fetch
   * that has since started on the same session. {@code whenComplete} remains registered for the
   * timeout path (and as a harmless, no-op-if-already-gone backstop otherwise).
   */
  private <T> Optional<T> budgetedSessionFetch(
      PeerSession session, Object token, java.util.concurrent.Callable<Optional<T>> fetch) {
    java.util.concurrent.CompletableFuture<Optional<T>> cf =
        java.util.concurrent.CompletableFuture.supplyAsync(
            () -> {
              try {
                return fetch.call();
              } catch (Exception e) {
                return Optional.<T>empty(); // a throwing fetch is a failed fetch
              }
            },
            REORG_FETCH_POOL);
    // Release the single-flight slot exactly when the underlying read finishes — NOT on timeout:
    // the
    // abandoned reader is what still holds the channel, so the slot must outlive the budget wait.
    // The hook is the removal itself. Production runs it now; a test may defer it (see the
    // success-path synchronous release below, which does not depend on this having run).
    Runnable removeThisSlot = () -> fetchInFlight.remove(session, token);
    cf.whenComplete((r, e) -> fetchSlotRelease.accept(removeThisSlot));
    try {
      Optional<T> result =
          cf.get(REORG_FETCH_BUDGET_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS);
      // Completed within budget: this attempt is DONE. Release now rather than trust whenComplete's
      // ordering relative to the get() we just returned from.
      removeThisSlot.run();
      return result;
    } catch (java.util.concurrent.TimeoutException te) {
      return Optional.empty(); // abandoned to its vthread; the slot stays held until whenComplete
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      return Optional.empty(); // OUR wait was interrupted, not the fetch — it may still be running
    } catch (java.util.concurrent.ExecutionException ee) {
      // The fetch threw — but it definitely finished, unlike a timeout's still-live reader.
      removeThisSlot.run();
      if (ee.getCause() instanceof Error fetchError) {
        // WS78: the body fetch reads from one peer's session — per-connection work. An Error in
        // it ends that peer's connection (counted, logged) instead of reading as a quiet timeout.
        PeerThreadFailures.connectionFailed(
            "reorg-body-fetch", peerLabelOf(session), fetchError, session);
      }
      return Optional.empty();
    }
  }

  /**
   * Fetch the whole run's bodies from this peer in ONE batched BlockFetch (fetch-on-select), then
   * bundle them with their validated headers. Empty (→ retry on reconnect) if the fetch came up
   * short — e.g. the relay dropped mid-batch — or a body does not match the header that names it.
   * WS81: the bodies are checked on the per-connection fetch task ({@link #checkOnFetchTask}), and
   * a body that fails the check ends this peer's connection.
   */
  /**
   * P0 tentative-header diffusion pipelining: settle the outstanding single-block tentative
   * publication against the reorg attempt that just ran (the publish happens inside the attempt's
   * branch builder, so this runs after every {@code executeReport} that may have adopted it).
   * Adopted (the hash is on our chain now) ⇒ drop silently — downstream peers already at it stay
   * parked, so there is no duplicate {@code RollForward}; otherwise record a rollback hint to the
   * canonical parent and poke the tip waiters so a served peer rolls back promptly (CIP-118).
   */
  private void reconcileTentative() {
    if (tentativePipelining != null) {
      tentativePipelining.reconcile(chainDb);
    }
  }

  ChainDbReorgExecutor.BranchBuilder branchBuilderFor(String peer, PeerSession session) {
    return headers -> {
      if (headers.isEmpty()) {
        return Optional.of(List.of());
      }
      BlockHeader first = headers.get(0);
      BlockHeader last = headers.get(headers.size() - 1);
      // FOLLOW-1 (2026-07-13 review §A): single-flight the fetch per SESSION. On budget expiry the
      // read below is abandoned to its vthread — but MuxChannel.receive parks in
      // awaitUninterruptibly, so f.cancel(true) cannot interrupt it and the reader stays LIVE on
      // the
      // channel. A second fetchRange on the SAME session (the next tick re-picking the same winner,
      // or the eager path which also routes through here) then runs two concurrent BlockFetch
      // readers that steal each other's messages — a poisoned channel until forceReconnectAll. So
      // while a fetch is in flight, skip this one and retry next tick; the slot is released only
      // when THIS attempt's read TRULY completes — synchronously on success (budgetedSessionFetch),
      // or via whenComplete on the mere timeout's eventual abandoned-reader return. A fresh, never-
      // reused token makes the release a compare-and-remove, so it can only ever free THIS attempt.
      Object token = new Object();
      if (fetchInFlight.putIfAbsent(session, token) != null) {
        logFetchFailure(
            headers, "single-flight — a prior body fetch is still in flight on the session");
        markFetchFailure(peer, session, headers, FetchFailureKind.SINGLE_FLIGHT);
        return Optional.empty();
      }
      // #125: bound the fetch so a hung/slow peer cannot hold selectionMonitor for the full 60 s
      // mux
      // timeout (which froze the adopted tip → forge-on-fork orphans + deep reorgs). On budget
      // expiry the read is abandoned to its own vthread and we fall through to CANNOT_FETCH below.
      // BlockProp.hs: a request or a completion for a forged hash replaces the forger record.
      boolean[] alreadyStored = new boolean[headers.size()];
      for (int i = 0; i < headers.size(); i++) {
        byte[] hash = headers.get(i).headerHash();
        alreadyStored[i] = chainDb.get(hash).isPresent() || LocliForgedHashes.contains(hash);
      }
      String remote = peer;
      session.armLocliFetch(headers, alreadyStored[headers.size() - 1], remote);
      Optional<CheckedFetch> fetched =
          budgetedSessionFetch(
              session,
              token,
              () -> {
                try {
                  SyncTimers.Span fetchSpan = syncTimers.start();
                  List<FetchedBlock> detailed =
                      session.fetchRangeDetailed(
                          Point.at(first.slot(), first.headerHash()),
                          Point.at(last.slot(), last.headerHash()),
                          headers.size());
                  syncTimers.stop(SyncTimers.Phase.FOLLOW_BODY_FETCH, fetchSpan, headers.size());
                  List<byte[]> bodies = null;
                  Instant[] arrived = null;
                  if (detailed != null) {
                    bodies = new ArrayList<>(detailed.size());
                    arrived = new Instant[detailed.size()];
                    for (int i = 0; i < detailed.size(); i++) {
                      FetchedBlock block = detailed.get(i);
                      bodies.add(block.bytes());
                      arrived[i] = block.arrivedAt();
                    }
                  }
                  return checkOnFetchTask(session, headers, bodies, arrived, alreadyStored, remote);
                } finally {
                  session.disarmLocliFetch();
                }
              });
      if (fetched.isEmpty()) {
        // #184b: no bodies at all in the budget window — a TIMEOUT/abandoned or a null fetch. This
        // is
        // the wedge signature; say so (throttled) so a chunk that STILL can't be fetched is pinned.
        logFetchFailure(
            headers, String.format("TIMEOUT/abandoned (>%dms)", REORG_FETCH_BUDGET_MILLIS));
        markFetchFailure(peer, session, headers, FetchFailureKind.TIMEOUT);
        return Optional.empty();
      }
      List<FetchedBlockVerifier.VerifiedBlock> checked;
      switch (fetched.get()) {
        case CheckedFetch.Short shortFetch -> {
          logFetchFailure(
              headers,
              String.format("SHORT fetch — got %d/%d bodies", shortFetch.got(), headers.size()));
          markFetchFailure(peer, session, headers, FetchFailureKind.SHORT);
          return Optional
              .empty(); // short/failed/timed-out fetch — leave the chain, retry next tick
        }
        case CheckedFetch.Rejected rejected -> {
          // The fetch task already ended this peer's connection (counted, logged).
          BlockHeader h = rejected.at();
          logFetchFailure(
              headers,
              String.format(
                  "VERIFY-FAIL at block %d slot %d: %s — the peer's connection ended",
                  h.blockNo(), h.slot(), rejected.cause()));
          markFetchFailure(peer, session, headers, FetchFailureKind.VERIFY_FAIL);
          return Optional.empty();
        }
        case CheckedFetch.Verified verified -> {
          checked = verified.blocks();
          recordHandoff(syncTimers, verified.fetchTaskDoneNanos(), verified.blocks().size());
        }
      }
      // Plan item 3: the body is hash-verified and not yet adopted. Fire-and-forget.
      if (!headers.isEmpty() && !checked.isEmpty()) {
        PendingParentOffers.offerFetched(chainDb, headers.get(0), checked.get(0).view());
      }
      // P0 tentative-header diffusion pipelining: every header here already passed Praos
      // validation (the fragment's validator evolved on each extend) and its body just passed
      // the header-binding hash check above — so a single-block forward extension of our
      // canonical tip is announced to downstream ChainSync peers NOW, before ledger validation
      // + persistence + mempool revalidation. maybePublish re-checks the fail-closed shape
      // (kill-switch, parent-linked); anything else falls back to post-commit serving.
      if (headers.size() == 1 && tentativePipelining != null) {
        tentativePipelining.maybePublish(headers.get(0), checked.get(0).bareBlock(), chainDb);
      }
      com.zw3rk.bean.node.leios.LeiosIngestProbe.fetched(headers); // off by default
      List<ReorgCoordinator.ForkBlock> out = new ArrayList<>(headers.size());
      for (int i = 0; i < headers.size(); i++) {
        BlockHeader h = headers.get(i);
        FetchedBlockVerifier.VerifiedBlock verified = checked.get(i);
        // Store the BARE cardanoBlock arm — the verifier accepts BlockFetch's #6.24(...) wrapper
        // and returns the storage form, after binding the body to the validated header.
        byte[] body = verified.bareBlock();
        // The ChainDb stores the ns8 era-tagged header (re-served to downstream clients and
        // re-decoded for our tip's SelectView); the block identity hash stays over the bare Praos
        // header (h.headerHash()), so re-wrapping does not change linkage. Re-wrap with the
        // header's
        // OWN era (Conway 6 / Dijkstra 7) — a hardcoded Conway tag would mis-label a stored
        // Dijkstra
        // header, so chainDbTipView()/recentCheckpoints re-decode it as the wrong era (#110).
        ChainDb.Block stored =
            new ChainDb.Block(
                h.blockNo(),
                h.slot(),
                h.headerHash(),
                h.prevHash(),
                com.zw3rk.bean.node.relay.TentativeHeaderPipelining.ns8HeaderOf(h),
                body);
        out.add(
            new ReorgCoordinator.ForkBlock(
                stored, new LedgerPoint(h.slot(), h.headerHash()), body));
      }
      return Optional.of(out);
    };
  }

  /**
   * Record how this fetch attempt failed, for the selection pass that ran it (see {@link
   * FetchFailureKind}). Called on every empty return of {@link #branchBuilderFor}'s builder, under
   * {@code selectionMonitor}; the selection pass consumes it immediately after its {@code
   * executeReport} returns, so a stale mark from an earlier tick can never be mistaken for this
   * attempt's (the consumer checks the pre-attempt mark identity first).
   */
  private void markFetchFailure(
      String peer, PeerSession session, List<BlockHeader> headers, FetchFailureKind kind) {
    if (headers == null || headers.isEmpty()) {
      return;
    }
    String tipHex = HexFormat.of().formatHex(headers.get(headers.size() - 1).headerHash());
    lastFetchFailure = new FetchFailureMark(peer, session, tipHex, kind);
  }

  /**
   * Fold this attempt's fetch-failure mark into the per-peer stale-SHORT streak, and re-handshake a
   * peer whose IDENTICAL (session, fragment, candidate tip) SHORT-failed {@link
   * #STALE_SHORT_REHANDSHAKE_AFTER} times running.
   *
   * <p><b>Why this exists.</b> A 1-block competing fork at equal height is invisible to every
   * height-gated recovery: {@code peerAheadByHeight} is strict-{@code >} (so #69 treats it as a
   * quiet stall and preserves diffusion, #177 never fires), and {@link AdoptStuckWatchdog} needs a
   * lead of {@link #ADOPT_STUCK_LEAD_THRESHOLD} blocks (the lead here is 0). Without this, the
   * selection retried the identical stale fetch every tick forever — {@code SHORT fetch — got 0/1
   * bodies} → {@code CANNOT_FETCH} — while the orphaned tip froze and the network moved on.
   *
   * <p>A SHORT means the peer answered {@code MsgNoBlocks} for headers its own ChainSync
   * advertised: a stale/tip-flap advertisement (or a header-before-body race that never resolved).
   * Re-handshaking re-intersects onto the peer's CURRENT chain, which the peer holds by
   * construction, so the next fetch is servable. Only one peer is touched (never a blunt {@code
   * forceReconnectAll}), and nothing is ever banned on this path — a persistently unfetchable
   * advertisement only costs bounded reconnects with backoff, never the peer.
   *
   * <p>Only an exact-kind match extends the streak: a TIMEOUT, a single-flight skip, a VERIFY-FAIL,
   * a changed candidate tip, or a replaced session/fragment all reset it (a changed advertisement
   * deserves its own streak; a VERIFY-FAIL already ended that connection via {@link
   * #checkOnFetchTask}). The mark's chunk endpoint is deliberately NOT compared to the candidate
   * tip: {@link ChainDbReorgExecutor} truncates the fetched batch for count, byte, or
   * ledger-boundary limits, so a truncated leading chunk's endpoint differs from the candidate tip
   * every tick — comparing them would reset the streak on every truncated SHORT chunk. The streak
   * keys on the candidate tip (plus session/fragment identity) so a truncated chunk that keeps
   * SHORT-failing on the same candidate still triggers the re-handshake. Called under {@code
   * selectionMonitor}.
   *
   * @param before the {@link #lastFetchFailure} mark before this attempt's {@code executeReport} —
   *     identity-unchanged means the builder never ran (e.g. the torn-anchor early return), so
   *     there is no SHORT to count.
   */
  void trackStaleShortFetch(
      String peer,
      PeerSession session,
      CandidateFragment fragment,
      List<BlockHeader> snapHeaders,
      FetchFailureMark before) {
    FetchFailureMark mark = lastFetchFailure;
    if (mark == before) {
      staleShortFetch.remove(peer);
      return;
    }
    String candidateTipHex =
        snapHeaders.isEmpty()
            ? ""
            : HexFormat.of().formatHex(snapHeaders.get(snapHeaders.size() - 1).headerHash());
    if (mark.kind() != FetchFailureKind.SHORT
        || !mark.peer().equals(peer)
        || mark.session() != session) {
      staleShortFetch.remove(peer);
      return;
    }
    StaleShortStreak prev = staleShortFetch.get(peer);
    int consecutive =
        (prev != null
                && prev.session() == session
                && prev.fragment() == fragment
                && prev.tipHashHex().equals(candidateTipHex))
            ? prev.consecutive() + 1
            : 1;
    if (consecutive >= STALE_SHORT_REHANDSHAKE_AFTER) {
      staleShortFetch.remove(peer);
      rehandshakeStalePeer(peer, session, fragment, candidateTipHex, consecutive);
      return;
    }
    staleShortFetch.put(
        peer, new StaleShortStreak(session, fragment, candidateTipHex, consecutive));
  }

  /**
   * Targeted re-handshake of a peer stuck serving a stale SHORT-fetch advertisement (see {@link
   * #trackStaleShortFetch}). Drops its fragment and closes exactly the session that served it, so
   * {@code runPeer} reconnects with backoff and re-intersects onto the peer's current chain. Both
   * removals are conditional on the exact stale instance: the fragment is dropped only if the
   * registry still holds that fragment object, and the session mapping is removed only if it still
   * maps to that session object — a concurrent reconnect that already registered a fresh
   * fragment/session keeps both (the fresh session is never closed; it gets its own streak). Never
   * bans: an unfetchable advertisement is not a validation verdict. Called under {@code
   * selectionMonitor}; closing unblocks the peer thread exactly like the health-evict path.
   * Package-visible so the race regression drives it directly.
   */
  void rehandshakeStalePeer(
      String peer,
      PeerSession session,
      CandidateFragment expectedFragment,
      String tipHex,
      int consecutive) {
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "[multipeer] stale SHORT-fetch ×%d on identical candidate tip %s via %s"
                + " (trusted=%b): advertised bodies the peer does not serve — re-handshaking"
                + " (drop fragment + reconnect to re-intersect; NOT banned)",
            consecutive, tipHex, peer, registry.isTrusted(peer)));
    registry.removeIfFragment(peer, expectedFragment);
    if (sessions.remove(peer, session)) {
      try {
        session.close();
      } catch (RuntimeException ignore) {
        // Racing the peer thread's own teardown — runPeer's finally still drops the fragment and
        // the loop reconnects with backoff.
      }
    }
  }

  /** WS81: the per-connection role a fetched body that fails its check is counted under. */
  static final String FETCHED_BODY_CHECK_ROLE = "fetched-body-check";

  /**
   * WS81: what one budgeted fetch brought back, checked on the per-connection fetch task.
   * Package-visible so a regression test reads the fetch-task check outcome (CON12-2).
   */
  sealed interface CheckedFetch {
    /** The peer returned {@code got} bodies for a different number of headers. */
    record Short(int got) implements CheckedFetch {}

    /** The body for {@code at} failed its check; the peer's connection has been ended. */
    record Rejected(BlockHeader at, Throwable cause) implements CheckedFetch {}

    /**
     * Every body matched the header that named it, in order. {@code fetchTaskDoneNanos} stamps when
     * the fetch task finished the check (round 11 item 3: the follow.handoff span); 0 when the
     * timers are off, so the resume side pays no clock read.
     */
    record Verified(List<FetchedBlockVerifier.VerifiedBlock> blocks, long fetchTaskDoneNanos)
        implements CheckedFetch {}
  }

  /**
   * Round 11 item 3: attribute the fetch task → follow thread handoff to {@link
   * SyncTimers.Phase#FOLLOW_HANDOFF} for {@code blocks} blocks. A zero stamp (timers off) returns
   * without reading the clock, so the resume side is free when off; {@code recordWait} itself is a
   * no-op when off. Package-visible for tests.
   */
  public static void recordHandoff(SyncTimers timers, long fetchTaskDoneNanos, int blocks) {
    if (fetchTaskDoneNanos == 0L) {
      return;
    }
    timers.recordWait(
        SyncTimers.Phase.FOLLOW_HANDOFF,
        Math.max(0L, System.nanoTime() - fetchTaskDoneNanos),
        blocks);
  }

  /**
   * WS81 item 1 (owner decision 2026-10-01): check each fetched body against the header that named
   * it ({@link #verifyFetchedForkBlock}) on the per-connection fetch task, right after the read.
   *
   * <p><b>Upstream.</b> The BlockFetch client checks a block against its header on the per-peer
   * client thread and throws on a mismatch ({@code ouroboros-network-1.2.0.0} {@code
   * ouroboros-network/lib/Ouroboros/Network/BlockFetch/Client.hs:257-258}: {@code unless
   * (blockMatchesHeader header block) $ throwIO BlockFetchProtocolFailureInvalidBody}). A
   * mini-protocol exception closes the bearer, and the rethrow policy ends only that peer ({@code
   * framework/lib/Ouroboros/Network/RethrowPolicy.hs:14-18}; no policy names this exception, so it
   * is {@code ShutdownPeer}, {@code :69-70}).
   *
   * <p><b>Before.</b> The check ran on the caller, inside fork selection — the {@code chain-select}
   * ticker or a peer's flush — which WS78 made node-wide. An {@link Error} from one peer's body
   * then halted the node, and an invalid body only skipped the candidate and kept the connection.
   *
   * <p><b>Now.</b> Any failure of the check — an exception (an invalid body) or an {@link Error} —
   * ends THIS peer's connection, counted under {@link #FETCHED_BODY_CHECK_ROLE} and logged with the
   * peer and the cause. It never reaches fork selection, so it never halts the node, and the tick
   * goes on to the next candidate (DEF-01). Nothing shared is changed before the check passes: the
   * bodies reach the chain store only through the {@link ReorgCoordinator} afterwards.
   *
   * @param bodies what {@link PeerSession#fetchRange} returned ({@code null} ⇒ a failed fetch)
   *     <p>Package-visible so a regression test drives the fetch-task check (CON12-2).
   *     <p>The overload that takes arrival instants emits one {@code CompletedBlockFetch} per body
   *     that passes. This form passes null arrivals and emits nothing, so existing callers stay
   *     silent.
   */
  Optional<CheckedFetch> checkOnFetchTask(
      PeerSession session, List<BlockHeader> headers, List<byte[]> bodies) {
    return checkOnFetchTask(session, headers, bodies, null, null, null);
  }

  /**
   * As {@link #checkOnFetchTask(PeerSession, List, List)}, and one completion per passing body when
   * {@code arrived} is non-null, emitted before the next index. A null {@code arrived} emits
   * nothing. A null body list and a short body list return before the loop and emit nothing. On
   * {@link CheckedFetch.Rejected}, earlier indexes have already emitted; the failed index does not.
   */
  Optional<CheckedFetch> checkOnFetchTask(
      PeerSession session,
      List<BlockHeader> headers,
      List<byte[]> bodies,
      Instant[] arrived,
      boolean[] alreadyStored,
      String remote) {
    if (bodies == null) {
      return Optional.empty();
    }
    if (bodies.size() != headers.size()) {
      return Optional.of(new CheckedFetch.Short(bodies.size()));
    }
    List<FetchedBlockVerifier.VerifiedBlock> verified = new ArrayList<>(headers.size());
    for (int i = 0; i < headers.size(); i++) {
      BlockHeader h = headers.get(i);
      SyncTimers timers = syncTimers;
      SyncTimers.Span bodyCheck = timers.start();
      try {
        verified.add(
            verifyFetchedForkBlock(
                bodies.get(i),
                h,
                // CON12-2: the bound in force at the candidate block's slot, not the live tip's.
                maxBlockBodySizeForSlot.applyAsLong(h.slot()),
                blockBodySizeJudge,
                StrictWireValidation.enforcementConfigured()));
        // Locli keeps the first completion's envelope time. Emit before the next index.
        if (arrived != null) {
          LocliBlockFetchTrace.completed(
              h, arrived[i], remote, alreadyStored != null && alreadyStored[i]);
        }
      } catch (Throwable failed) {
        PeerThreadFailures.connectionFailed(
            FETCHED_BODY_CHECK_ROLE, peerLabelOf(session), failed, session);
        return Optional.of(new CheckedFetch.Rejected(h, failed));
      } finally {
        timers.stop(SyncTimers.Phase.FOLLOW_BODY_CHECK, bodyCheck, 1);
      }
    }
    // Round 11 item 3: stamp the fetch-task completion for the follow.handoff span. One boolean
    // test when the timers are off (stamp 0, no clock read anywhere on this path).
    long fetchTaskDoneNanos = syncTimers.enabled() ? System.nanoTime() : 0L;
    return Optional.of(new CheckedFetch.Verified(verified, fetchTaskDoneNanos));
  }

  /**
   * The multi-peer fetch boundary for one fork block: the CONS-3 binding of body to header with the
   * AR4-02 ceiling, the D-BSIZE judge (count-only unless enforced), then the H-06 strict-wire gate.
   * Package-visible so a test drives the sequence the fork fetch runs. Runs on the per-connection
   * fetch task ({@link #checkOnFetchTask}).
   */
  static FetchedBlockVerifier.VerifiedBlock verifyFetchedForkBlock(
      byte[] fetchedBody,
      BlockHeader h,
      long maxBlockBodySize,
      BiConsumer<BlockView, Point> bodySizeJudge,
      boolean strictWireEnforce) {
    Point point = Point.at(h.slot(), h.headerHash());
    FetchedBlockVerifier.VerifiedBlock verified =
        FetchedBlockVerifier.verify(fetchedBody, h, point, maxBlockBodySize);
    bodySizeJudge.accept(verified.view(), point);
    // H-06: the multi-peer network fetch is the other live follow boundary. Inspect Conway bytes
    // before they enter ChainDb; do not apply Conway reject rules to staged Dijkstra codecs.
    // Generic local replay remains unaffected.
    enforceStrictWireForFetchedBlock(verified.view(), strictWireEnforce);
    return verified;
  }

  /** Package-visible construction-site seam for the multi-peer H-06 fetched-body boundary. */
  static void enforceStrictWireForFetchedBlock(BlockView view, boolean enforce) {
    StrictWireValidation.enforceBlock(view.bodySegments(), enforce && view.isConway());
  }

  /** Re-wrap a bare Praos header as the ns8 era-tagged form {@code [eraIndex, #6.24(header)]}. */
  private static byte[] ns8Wrap(byte[] praosHeader, int eraIndex) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(2)
        .writeUInt(eraIndex)
        .writeCborInCbor(praosHeader)
        .toByteArray();
  }

  /**
   * PERF-ALLOC-R3-02: cached tip view. {@link ChainDb#tip()} returns the identical {@link
   * StoredBlock} instance while the tip is unchanged, so the decoded {@link SelectView} (plus the
   * header rules it was decoded under) is reused instead of re-decoding the header on every call.
   */
  private record CachedTipView(
      StoredBlock block, PraosHeaderCodec.Rules rules, Optional<SelectView> view) {}

  private volatile CachedTipView cachedTipView;

  private Optional<SelectView> chainDbTipView() {
    Optional<StoredBlock> tip = chainDb.tip();
    PraosHeaderCodec.Rules rules = PraosHeaderCodec.rules();
    CachedTipView cached = cachedTipView;
    if (cached != null && tip.orElse(null) == cached.block() && rules == cached.rules()) {
      return cached.view();
    }
    Optional<SelectView> view = tip.map(t -> SelectView.from(BlockHeader.decode(t.header())));
    cachedTipView = new CachedTipView(tip.orElse(null), rules, view);
    return view;
  }

  /**
   * #110: would rolling back to {@code target} drop more than {@code k} blocks below our adopted
   * chain — i.e. exceed the Ouroboros common-prefix bound? Measured only when the target is a block
   * we hold (a foreign / not-yet-seen point is not a truncation of our settled history and is
   * handled by the fragment re-intersect path). A {@code true} verdict means the peer is offering a
   * k+-deep fork honest Praos never produces — reject it fail-closed rather than truncate.
   *
   * <p>HC62: depth is measured from the store's high-water mark ({@link ChainDb#highWaterBlockNo}),
   * as the authoritative CON-22 gate in {@code ChainDb} does — upstream likewise refuses a rollback
   * past the immutable tip, which never moves back. Measured from the momentary tip, this
   * pre-screen was weaker exactly after a rollback had lowered the tip: a chained walk of {@code <=
   * k} rollbacks passed here while the store refused it.
   */
  private boolean rollbackDeeperThanK(Point target) {
    long highWater = chainDb.highWaterBlockNo();
    Optional<StoredBlock> to = chainDb.get(target.hash());
    return highWater != Long.MIN_VALUE
        && to.isPresent()
        && highWater - to.get().blockNo() > securityParamK;
  }

  /**
   * The highest block number among the <em>validated</em> per-peer candidate chains, or {@link
   * Long#MIN_VALUE} if no peer candidate is known yet. The producer's fork-choice gate ({@link
   * ForgeSyncGate#onBestValidatedChain}) compares this against our adopted tip: leading while a
   * validated peer chain is strictly higher would build a born-orphan on the losing fork. Reads the
   * validated fragment tips a liar's unvalidatable headers can never inflate.
   */
  public long bestCandidateBlockNo() {
    // #133: O(1) volatile read — the value is maintained on the follow path (selectAndMaybeSwitch),
    // never re-scanned here on the announce-critical forge path.
    return bestCandidateBlockNoCache;
  }

  /**
   * P1.1 (#143): the best validated cross-peer candidate as a torn-free (view, hash) snapshot, or
   * {@code null} if no candidate is known yet. The producer's VRF-aware forge gate ({@link
   * ForgeSyncGate#onBestValidatedChain(com.zw3rk.bean.consensus.SelectView,
   * ForgeSyncGate.BestCandidateTip, boolean, com.zw3rk.bean.consensus.ChainOrder)}) compares bean's
   * own tip against this to resolve an equal-height fork by the Praos tiebreak — so it never forges
   * a sibling the selector would reject on the VRF. O(1) volatile read; the value is maintained on
   * the follow path (selectAndMaybeSwitch), never recomputed on the forge thread.
   */
  public ForgeSyncGate.BestCandidateTip bestCandidateView() {
    ForgeSyncGate.ForgeGateSnapshot snap = forgeGateSnapshotCache;
    return snap == null ? null : snap.best();
  }

  /**
   * P1.1 (#143): the best validated candidate as a consistent (view, hash) snapshot — the
   * strict-best peer's tip per the Praos {@link MultiPeerSelection#strictBestCandidate} fold, read
   * with its identity hash under the fragment's own monitor so the pair is never torn. {@code null}
   * when there is no candidate (⇒ the forge gate fails open). Called only from {@code
   * selectAndMaybeSwitch} under {@code selectionMonitor}.
   */
  // ============================================================ Peras Wave P2: fragment views

  private static final PerasChainOrder UNRESTRICTED_PERAS_ORDER =
      new PerasChainOrder(
          new com.zw3rk.bean.consensus.ChainOrder(
              new com.zw3rk.bean.consensus.VrfTiebreakerFlavor.Unrestricted()));

  private static FragmentPoint pointOf(StoredBlock block) {
    return new FragmentPoint(block.slotNo(), block.hash(), block.blockNo());
  }

  /**
   * Our chain as an anchored fragment view (CRITICAL-4). The tip {@link StoredBlock} is sampled
   * ONCE; the walk starts at the settled tip when it is within {@code k + 1} of that tip, else at
   * {@code chainDb.atNumber(tip.blockNo() - k - 1)} so the points ALWAYS reach the sampled tip, and
   * the tip {@link SelectView} is decoded from the LAST WALKED block (never a second tip read — no
   * async-settle truncation, no concurrent self-forge TOCTOU). On a young from-genesis chain (no
   * settled tip + holds genesis) the view is Origin-anchored with points {@code [block0 .. tip]}.
   */
  private Optional<AnchoredFragmentView> ourFragmentView() {
    Optional<StoredBlock> tipBlockOpt = chainDb.tip();
    if (tipBlockOpt.isEmpty()) {
      return Optional.of(AnchoredFragmentView.emptyAt(Optional.empty()));
    }
    StoredBlock tipBlock = tipBlockOpt.orElseThrow();
    long tipNo = tipBlock.blockNo();
    int k = chainDb.maxRollbackDepth();
    boolean genesisYoung = chainDb.settledTip().isEmpty() && chainDb.holdsGenesis();
    Optional<FragmentPoint> anchor;
    List<FragmentPoint> points = new ArrayList<>();
    StoredBlock lastWalked;
    if (genesisYoung) {
      anchor = Optional.empty();
      Optional<StoredBlock> first = chainDb.atNumber(0L);
      if (first.isEmpty()) {
        return Optional.empty();
      }
      points.add(pointOf(first.orElseThrow()));
      lastWalked = first.orElseThrow();
      byte[] cursor = lastWalked.hash();
      while (lastWalked.blockNo() < tipNo) {
        Optional<StoredBlock> next = chainDb.next(cursor);
        if (next.isEmpty()) {
          break;
        }
        points.add(pointOf(next.orElseThrow()));
        lastWalked = next.orElseThrow();
        cursor = lastWalked.hash();
      }
    } else {
      Optional<StoredBlock> settled = chainDb.settledTip();
      StoredBlock startBlock;
      if (settled.isPresent() && tipNo - settled.orElseThrow().blockNo() <= (long) k + 1L) {
        startBlock = settled.orElseThrow();
      } else {
        long startNo = Math.max(0L, tipNo - (long) k - 1L);
        Optional<StoredBlock> at = chainDb.atNumber(startNo);
        if (at.isEmpty()) {
          at = chainDb.firstBlock();
        }
        if (at.isEmpty()) {
          return Optional.empty();
        }
        startBlock = at.orElseThrow();
      }
      anchor = Optional.of(pointOf(startBlock));
      lastWalked = startBlock;
      byte[] cursor = startBlock.hash();
      while (lastWalked.blockNo() < tipNo) {
        Optional<StoredBlock> next = chainDb.next(cursor);
        if (next.isEmpty()) {
          break;
        }
        points.add(pointOf(next.orElseThrow()));
        lastWalked = next.orElseThrow();
        cursor = lastWalked.hash();
      }
    }
    if (points.isEmpty()) {
      return Optional.of(AnchoredFragmentView.emptyAt(anchor));
    }
    if (lastWalked.blockNo() != tipNo
        || !java.util.Arrays.equals(lastWalked.hash(), tipBlock.hash())) {
      return Optional.empty(); // chain moved mid-walk: fail closed, never a torn view
    }
    Optional<SelectView> tipView;
    try {
      tipView = Optional.of(SelectView.from(BlockHeader.decode(lastWalked.header())));
    } catch (RuntimeException undecodable) {
      return Optional.empty();
    }
    return Optional.of(new AnchoredFragmentView(anchor, points, tipView));
  }

  /**
   * A peer's {@code CandidateFragment} as an anchored view; empty when its anchor is unpositioned.
   */
  private Optional<AnchoredFragmentView> candidateFragmentView(String peer) {
    CandidateFragment fragment = registry.fragment(peer).orElse(null);
    if (fragment == null) {
      return Optional.empty();
    }
    CandidateFragment.Snapshot snap = fragment.snapshot();
    Optional<FragmentPoint> anchor;
    if (snap.anchorHash() != null
        && isOriginAnchor(snap.anchorHash())
        && chainDb.settledTip().isEmpty()) {
      anchor = Optional.empty(); // CRITICAL-4: valid genesis anchor on a young chain
    } else {
      anchor = anchorPointOf(snap.anchorHash());
      if (anchor.isEmpty()) {
        // BLOCKER-1: a non-origin (or settled-store) anchor hash we cannot position is NOT a
        // genesis anchor — AnchoredFragmentView would read anchor==empty as Origin and falsely
        // match a young chain (or another unstored-anchor peer) at genesis. Reject the view.
        return Optional.empty();
      }
    }
    List<FragmentPoint> points = new ArrayList<>(snap.headers().size());
    for (com.zw3rk.bean.network.protocols.chainsync.BlockHeader h : snap.headers()) {
      points.add(new FragmentPoint(h.slot(), h.headerHash(), h.blockNo()));
    }
    if (points.isEmpty()) {
      return Optional.of(AnchoredFragmentView.emptyAt(anchor));
    }
    var last = snap.headers().get(snap.headers().size() - 1);
    if (!last.isParsed()) {
      return Optional.empty();
    }
    return Optional.of(
        new AnchoredFragmentView(anchor, points, Optional.of(SelectView.from(last))));
  }

  /**
   * CRITICAL-3: prefix-splice {@code peer}'s candidate onto {@code ourView} when its anchor lies on
   * {@code ourView}, so every spliced candidate shares {@code ourView.anchor()} before entering
   * weighted selection / reanchor / redirect gating. Unanchorable candidates keep their raw view
   * (normalization refuses disjoint pairs).
   */
  private Optional<AnchoredFragmentView> splicedCandidateView(
      AnchoredFragmentView ourView, String peer) {
    Optional<AnchoredFragmentView> cand = candidateFragmentView(peer);
    if (cand.isEmpty()) {
      return cand;
    }
    return PerasChainOrder.splicePrefix(ourView, cand.orElseThrow()).or(() -> cand);
  }

  /** {@link #splicedCandidateView} for many peers (mutable map, absent peers omitted). */
  private Map<String, AnchoredFragmentView> splicedCandViews(
      AnchoredFragmentView ourView, java.util.Collection<String> peers) {
    Map<String, AnchoredFragmentView> views = new java.util.HashMap<>();
    for (String peer : peers) {
      splicedCandidateView(ourView, peer).ifPresent(v -> views.put(peer, v));
    }
    return views;
  }

  /**
   * HIGH-4: refuse a trusted-seed redirect to a strictly lighter candidate over a heavier winner.
   * Fail closed under Peras: redirect ONLY if both views exist, normalize cleanly, and the seed is
   * at least as heavy as the winner; otherwise keep {@code winner}.
   */
  private static String gateTrustedRedirect(
      String chosen,
      String winner,
      PerasWeightSnapshot snapshot,
      Map<String, AnchoredFragmentView> candViews) {
    if (chosen == null || chosen.equals(winner) || snapshot.isEmpty()) {
      return chosen;
    }
    AnchoredFragmentView winnerView = candViews.get(winner);
    AnchoredFragmentView seedView = candViews.get(chosen);
    if (winnerView == null || seedView == null) {
      return winner;
    }
    Optional<long[]> pairTotals;
    try {
      pairTotals = PerasChainOrder.normalizedTotalWeights(snapshot, winnerView, seedView);
    } catch (RuntimeException viewFailure) {
      return winner;
    }
    if (pairTotals.isEmpty()) {
      return winner;
    }
    return Long.compareUnsigned(pairTotals.orElseThrow()[1], pairTotals.orElseThrow()[0]) >= 0
        ? chosen
        : winner;
  }

  /** The positioned point for a stored/settled hash, if we know its slot + block number. */
  private Optional<FragmentPoint> anchorPointOf(byte[] anchorHash) {
    Optional<StoredBlock> stored = chainDb.get(anchorHash);
    if (stored.isPresent()) {
      return Optional.of(pointOf(stored.orElseThrow()));
    }
    Optional<com.zw3rk.bean.storage.ChainExtension.Parent> parent =
        chainDb.extensionParent(anchorHash);
    if (parent.isPresent() && parent.orElseThrow().positioned()) {
      var p = parent.orElseThrow();
      return Optional.of(new FragmentPoint(p.slotNo(), p.hash(), p.blockNo()));
    }
    return Optional.empty();
  }

  /** The current chain tip hash (null when no tip) — binds published forge boosts to a tip. */
  private byte[] currentTipHash() {
    return chainDb.tip().map(StoredBlock::hash).orElse(null);
  }

  /** The tip hash a fragment view describes (last point, else anchor, else current tip). */
  private byte[] tipHashOf(AnchoredFragmentView view) {
    if (view == null) {
      return currentTipHash();
    }
    if (!view.points().isEmpty()) {
      return view.points().get(view.points().size() - 1).hash();
    }
    return view.anchor().map(FragmentPoint::hash).orElseGet(this::currentTipHash);
  }

  /**
   * CRITICAL-5: the best validated candidate by WEIGHT — the unrestricted Peras order over the
   * prefix-spliced candidate views (deterministic sorted fold), NOT raw blockNo.
   */
  private Optional<String> bestWeightedCandidatePeer(
      PerasWeightSnapshot snapshot, Map<String, AnchoredFragmentView> candViews) {
    List<Map.Entry<String, AnchoredFragmentView>> sorted = new ArrayList<>(candViews.entrySet());
    sorted.sort(Map.Entry.comparingByKey());
    String bestPeer = null;
    AnchoredFragmentView bestFragment = null;
    for (Map.Entry<String, AnchoredFragmentView> e : sorted) {
      AnchoredFragmentView cand = e.getValue();
      if (cand == null || cand.isEmpty()) {
        continue;
      }
      if (bestFragment == null
          || UNRESTRICTED_PERAS_ORDER.preferCandidateOver(snapshot, bestFragment, cand)) {
        bestPeer = e.getKey();
        bestFragment = cand;
      }
    }
    return Optional.ofNullable(bestPeer);
  }

  /** Normalized suffix boosts for {@code candView} vs {@code ourView} (INACTIVE when disjoint). */
  private ForgeSyncGate.WeightedBoosts computeWeightedBoostsFor(
      PerasWeightSnapshot snapshot, AnchoredFragmentView ourView, AnchoredFragmentView candView) {
    Optional<PerasChainOrder.NormalizedPair> pair =
        PerasChainOrder.normalizeToCommonAnchor(ourView, candView);
    if (pair.isEmpty()) {
      return ForgeSyncGate.WeightedBoosts.INACTIVE;
    }
    long ourBoost =
        WeightedSelectView.of(snapshot, pair.orElseThrow().oursSuffix())
            .map(WeightedSelectView::weightBoost)
            .orElse(0L);
    long candBoost =
        WeightedSelectView.of(snapshot, pair.orElseThrow().candidateSuffix())
            .map(WeightedSelectView::weightBoost)
            .orElse(0L);
    return new ForgeSyncGate.WeightedBoosts(ourBoost, candBoost, true, tipHashOf(ourView));
  }

  /**
   * CRITICAL-5: build the atomic forge-gate snapshot from already-built weighted views — the
   * weighted-best candidate (view+hash read under its fragment monitor) together with ITS
   * normalized boosts and our tip hash, as one immutable value.
   */
  private ForgeSyncGate.ForgeGateSnapshot forgeSnapshotFromViews(
      PerasWeightSnapshot snapshot,
      AnchoredFragmentView ourView,
      Map<String, AnchoredFragmentView> candViews,
      Map<String, SelectView> tips) {
    if (snapshot.isEmpty() || ourView == null || candViews.isEmpty()) {
      return new ForgeSyncGate.ForgeGateSnapshot(
          bestCandidateSnapshot(tips), ForgeSyncGate.WeightedBoosts.INACTIVE, currentTipHash());
    }
    Optional<String> bestPeer = bestWeightedCandidatePeer(snapshot, candViews);
    if (bestPeer.isEmpty()) {
      return new ForgeSyncGate.ForgeGateSnapshot(
          bestCandidateSnapshot(tips), ForgeSyncGate.WeightedBoosts.INACTIVE, currentTipHash());
    }
    AnchoredFragmentView candView = candViews.get(bestPeer.orElseThrow());
    if (candView == null || candView.tipView().isEmpty()) {
      return new ForgeSyncGate.ForgeGateSnapshot(
          bestCandidateSnapshot(tips), ForgeSyncGate.WeightedBoosts.INACTIVE, currentTipHash());
    }
    // BLOCKER-3: derive bestTip from the ALREADY-SNAPSHOTTED candView — never re-read the live
    // fragment (tip()/tipHash() two non-atomic reads can disagree with candView and boosts).
    ForgeSyncGate.BestCandidateTip bestTip =
        new ForgeSyncGate.BestCandidateTip(candView.tipView().orElseThrow(), tipHashOf(candView));
    ForgeSyncGate.WeightedBoosts boosts = computeWeightedBoostsFor(snapshot, ourView, candView);
    return new ForgeSyncGate.ForgeGateSnapshot(bestTip, boosts, tipHashOf(ourView));
  }

  /**
   * Build (and the caller publishes) the atomic forge-gate snapshot for {@code tips}: raw best +
   * INACTIVE with an empty snapshot; weighted-best + its boosts under Peras (views built here);
   * INACTIVE + raw best when views are unavailable (forge gate fails open to legacy).
   */
  private ForgeSyncGate.ForgeGateSnapshot buildForgeGateSnapshot(
      PerasWeightSnapshot snapshot, Map<String, SelectView> tips) {
    if (snapshot.isEmpty()) {
      return new ForgeSyncGate.ForgeGateSnapshot(
          bestCandidateSnapshot(tips), ForgeSyncGate.WeightedBoosts.INACTIVE, currentTipHash());
    }
    try {
      Optional<AnchoredFragmentView> ourView = ourFragmentView();
      if (ourView.isEmpty()) {
        return new ForgeSyncGate.ForgeGateSnapshot(
            bestCandidateSnapshot(tips), ForgeSyncGate.WeightedBoosts.INACTIVE, currentTipHash());
      }
      Map<String, AnchoredFragmentView> views =
          splicedCandViews(ourView.orElseThrow(), tips.keySet());
      if (views.isEmpty()) {
        return new ForgeSyncGate.ForgeGateSnapshot(
            bestCandidateSnapshot(tips), ForgeSyncGate.WeightedBoosts.INACTIVE, currentTipHash());
      }
      return forgeSnapshotFromViews(snapshot, ourView.orElseThrow(), views, tips);
    } catch (RuntimeException viewFailure) {
      return new ForgeSyncGate.ForgeGateSnapshot(
          bestCandidateSnapshot(tips), ForgeSyncGate.WeightedBoosts.INACTIVE, currentTipHash());
    }
  }

  private ForgeSyncGate.BestCandidateTip bestCandidateSnapshotForPeer(String peer) {
    CandidateFragment fragment = registry.fragment(peer).orElse(null);
    if (fragment == null) {
      return null;
    }
    // BLOCKER-3: ONE atomic tipWithHash() read — tip() + tipHash() separately can straddle a
    // concurrent extend and pair a view with the next header's hash.
    Optional<CandidateFragment.TipAndHash> tip = fragment.tipWithHash();
    if (tip.isEmpty()) {
      return null;
    }
    return new ForgeSyncGate.BestCandidateTip(tip.orElseThrow().view(), tip.orElseThrow().hash());
  }

  private ForgeSyncGate.BestCandidateTip bestCandidateSnapshot(Map<String, SelectView> tips) {
    Optional<String> best = selection.strictBestCandidate(tips);
    if (best.isEmpty()) {
      return null; // no candidate ⇒ the gate fails open (single-peer / sole-producer)
    }
    return bestCandidateSnapshotForPeer(best.orElseThrow());
  }

  /**
   * The highest block number among a candidate-tip snapshot, or {@link Long#MIN_VALUE} if empty (no
   * peer candidate known). Pure over the snapshot so it is unit-testable in isolation; the follow
   * path feeds it {@code registry.candidateTips()} under {@code selectionMonitor}.
   */
  static long maxBlockNo(Map<String, SelectView> tips) {
    long best = Long.MIN_VALUE;
    for (SelectView view : tips.values()) {
      best = Math.max(best, view.blockNo());
    }
    return best;
  }

  /**
   * #175 fix 1 (leios follow fork-convergence): the peer's ADVERTISED ChainSync tip slot for a
   * message that carries one — {@code RollForward} and {@code RollBackward} both report the peer's
   * best-known tip — or empty for a control message ({@code AwaitReply}/{@code Done}/{@code
   * Intersect*}) or a tip pinned at origin. Pure over the message (not over any adoption outcome),
   * so {@link #handle} can feed the caught-up gate EVERY followed peer's frontier — including a
   * peer whose current header bean cannot yet parse/extend, whose ahead tip the old post-extend
   * observation dropped. Visible for the regression suite.
   */
  public static OptionalLong advertisedTipSlot(ChainSyncMessage message) {
    Tip tip =
        switch (message) {
          case ChainSyncMessage.RollForward rf -> rf.tip();
          case ChainSyncMessage.RollBackward rb -> rb.tip();
          default -> null;
        };
    if (tip == null || tip.point().isOrigin()) {
      return OptionalLong.empty(); // a control message, or a tip at origin ⇒ no frontier to observe
    }
    return OptionalLong.of(tip.point().slotNo());
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
