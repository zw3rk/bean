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

import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.consensus.LeiosHeaderFormatDetector;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.node.MultiPeerFollower.RttView;
import com.zw3rk.bean.node.relay.TentativeHeaderPipelining;
import com.zw3rk.bean.node.NodeConfig.PeerGovernorMode;
import com.zw3rk.bean.node.NodeConfig.PeerRankMode;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The immutable wiring for a {@link MultiPeerFollower}, supplied once <b>at construction</b>
 * (REUSE-4, 2026-07-13 review §REUSE-4). This record replaces the nine post-construction {@code
 * setXxx} setters that used to mutate the follower's fields between {@code new
 * MultiPeerFollower(...)} and {@code follow(...)} — a mutable wiring surface directly against the
 * codebase's immutability style, whose partial-initialization window the follow logic had to guard
 * with null checks. Every value was "set once at wiring, before {@code follow()}", so folding them
 * into an immutable value passed at construction is <b>behaviour-preserving</b>: the follower's
 * fields become {@code final}, safely published, and can never be observed half-wired.
 *
 * <p>The compact constructor normalises each field exactly as the retired setter did (clamp,
 * null-default, defensive copy), so a config built from the same inputs is byte-identical to the
 * old setter sequence. Optional producer feeds ({@link #liveEpochNonce}, {@link #tipEvents}, {@link
 * #leiosHeaderDetector}) are {@link Optional} at this boundary — a non-producing follow simply
 * omits them (the follower keeps them internally as its nullable no-op feeds).
 *
 * <p>Use {@link #builder()} for readable call-site wiring (each fluent method mirrors one retired
 * setter one-to-one) and {@link #defaults()} for a follow that wires nothing beyond the constructor
 * arguments (every value at its documented default — byte-identical to constructing the follower
 * and calling no setters).
 *
 * @param liveEpochNonce the producer's live epoch-nonce holder — after each adoption the selected
 *     chain's η is published here so the block producer forges with the network η. Empty ⇒ a
 *     non-producing follow (no feed). (retired {@code setLiveEpochNonce})
 * @param tipEvents the tip-event bus (#137) — each adopted tip is published so the producer's
 *     event-driven late-spin is woken the instant a fresh tip lands. Empty ⇒ no consumer. (retired
 *     {@code setTipEvents})
 * @param leiosHeaderDetector the shared Dijkstra Leios header-format detector (#168/LX2) — each
 *     committed switch's canonical-tip format is fed to it so a producer in {@code
 *     --leios-header-mode auto} auto-switches its forge. Empty ⇒ off. (retired {@code
 *     setLeiosHeaderDetector})
 * @param pipelineDepth the pipelined-ChainSync window depth per peer (adoption-latency.md). {@code
 *     ≤ 1} keeps the legacy synchronous consume loop (one request per RTT — byte-identical); {@code
 *     > 1} keeps that many {@code MsgRequestNext} in flight per peer. Clamped to {@code ≥ 1}.
 *     (retired {@code setPipelineDepth})
 * @param securityParamK the Ouroboros common-prefix bound k used to reject destructive deep
 *     rollbacks (#110) and to bound each candidate fragment's window. Clamped to {@code ≥ 1}.
 *     (retired {@code setSecurityParam})
 * @param peerGovernorMode the SHADOW-stage peer-selection governor rollout mode (default {@link
 *     PeerGovernorMode#OFF}, a complete no-op). (retired {@code setPeerGovernor})
 * @param rttView the SHADOW-stage per-peer RTT signal source (default {@link RttView#NONE}).
 *     (retired {@code setPeerGovernor})
 * @param shadowLocalRoots the configured root/seed peers the SHADOW-stage governor treats as local
 *     roots (never demoted). An immutable copy. (retired {@code setPeerGovernor})
 * @param seedPeers the configured {@code --peers} seed/bootstrap trust anchors — a follow-path
 *     header reject served by a seed (or a quorum) fails OPEN rather than banning everyone and
 *     wedging (#77), and a {@code >k} deep-fork from a seed re-anchors rather than bans (#183).
 *     Also pushed into the follower's registry at construction. An immutable copy. (retired {@code
 *     setSeedPeers})
 * @param warmPool whether the warm/hot follow-loop split (#64, {@code --warm-pool}) is enabled.
 *     (retired {@code setWarmPool})
 * @param hotTarget the hot ceiling when {@code warmPool} (≈ {@code --ledger-peers}); clamped to
 *     {@code ≥ 1}. Default {@link #DEFAULT_HOT_TARGET} (unbounded — every connected peer is hot).
 *     (retired {@code setWarmPool})
 * @param bigLedgerView the live big-ledger backbone view (#59/#64) the FLAG/ENFORCE trim must never
 *     shed; read fresh each governor cycle. Default {@code Set::of} (no extra protection). (retired
 *     {@code setBigLedgerView})
 * @param peerRank which per-peer signal drives retention/eviction (default {@link
 *     PeerRankMode#ADOPTION}, byte-identical to before). (retired {@code setPeerRank})
 * @param activeSlotsPerSecond the network's expected block density — the active-slot coefficient
 *     divided by the slot length in seconds (0.05 on preview/preprod/leios/mainnet) — which the
 *     stall-response policy uses to judge whether a zero-block stall window is statistically
 *     plausible quiet (#197). Default {@code 0.0} = unknown ⇒ the pre-#197 preserve-first response
 *     is kept bit-for-bit; negative inputs normalise to 0.0.
 * @param adoptStuckReconnect the adopt-stuck watch opt-in one-shot reconnect (default OFF).
 * @param mempoolDepth #23: a read-only mempool-depth (tx count) source for the liveness watchdog's
 *     "is the node busy?" signal — read via the mempool's existing {@code size()} getter. Empty ⇒
 *     {@code () -> 0} (never busy ⇒ the liveness watchdog is inert), the conservative default for a
 *     follow that wires no mempool.
 * @param livenessShed #23: the shared, reversible tx-diffusion shed switch the liveness watchdog
 *     engages/releases (and the diffusion factory reads). Empty ⇒ the watchdog alarms + gauges but
 *     takes no shed action. The same instance must be wired into the diffusion factory.
 * @param deepReanchorGuard the deep-re-anchor UTxO self-heal hook (RCA
 *     lode/research/storage/utxo-reorg-view-corruption.md, option 3). When a trusted deep re-anchor
 *     rolls the chain back below the settled UTxO overlay's flushed frontier — the case the
 *     volatile truncate cannot value-undo — the guard re-derives the live UTxO from the local chain
 *     store. Empty ⇒ no self-heal (a persist-only / non-LSM follow, where the corruption class
 *     cannot arise). See {@link DeepReanchorRederive}.
 * @param wallClockSlot Fix 1 (adopt-side stale-own-fork re-anchor): the current wall-clock slot
 *     source, so the fork-lock escape can prove bean's tip is far behind wall-clock (a stale
 *     private fork). Default {@code () -> Long.MIN_VALUE} = unknown ⇒ the escape never arms (the
 *     safe default for a follow with no slot clock wired). See {@link
 *     MultiPeerSelection#staleForkReanchor}.
 * @param staleForkReanchorMode Fix 1 rollout mode from {@code
 *     -Dcardano.bean.follow.staleForkReanchor} — OFF (default) / MONITOR / ENFORCE. OFF is
 *     byte-identical to today (no adopt-side re-anchor).
 * @param ownRelays E53: the peer addresses ({@code host:port}) of this node's own relays — the
 *     configured {@code --relay} / {@code --relay-health} targets and our pools' registered relays.
 *     A relay of ours echoes our own chain, so its tip is never evidence that the network holds our
 *     blocks ({@link ForgeSyncGate#classifyDrought}). Read only when a drought is classified.
 *     Default: none.
 * @param tentativePipelining the P0 tentative-header diffusion pipelining shared with the relay
 *     serve path — the follower publishes each Praos-validated, body-hash-verified single-block
 *     forward extension into it before ledger validation, and settles it after every reorg attempt.
 *     Empty ⇒ the tentative announce stays inert (the pre-P0 post-commit serve path).
 */
public record MultiPeerConfig(
    Optional<LiveEpochNonce> liveEpochNonce,
    Optional<TipEvents> tipEvents,
    Optional<LeiosHeaderFormatDetector> leiosHeaderDetector,
    int pipelineDepth,
    int securityParamK,
    PeerGovernorMode peerGovernorMode,
    RttView rttView,
    Set<String> shadowLocalRoots,
    Set<String> seedPeers,
    boolean warmPool,
    int hotTarget,
    Supplier<Set<String>> bigLedgerView,
    PeerRankMode peerRank,
    double activeSlotsPerSecond,
    boolean adoptStuckReconnect,
    Optional<IntSupplier> mempoolDepth,
    Optional<LivenessShedController> livenessShed,
    Optional<ChainDbReorgExecutor.DeepReanchorGuard> deepReanchorGuard,
    LongSupplier wallClockSlot,
    MultiPeerSelection.StaleForkReanchorMode staleForkReanchorMode,
    Supplier<Set<String>> ownRelays,
    Optional<TentativeHeaderPipelining> tentativePipelining) {

  /**
   * The Ouroboros common-prefix bound k default — mainnet's 2160. The follower's deep-rollback
   * guard and each candidate fragment's window default to this; the node wiring overrides it with
   * {@code chainDb.maxRollbackDepth()}, so the follower's BAN-vs-re-anchor verdict is always the
   * committed store's own bound — 108 on magic-164, 432 on Preview (K-KPARAM).
   */
  public static final int DEFAULT_SECURITY_PARAM_K = ConsensusConstants.MAINNET_SECURITY_PARAM_K;

  /** The default hot ceiling: unbounded ⇒ every connected peer is hot (the warm/hot split off). */
  public static final int DEFAULT_HOT_TARGET = Integer.MAX_VALUE;

  /**
   * Normalise every field exactly as the retired setter did — so a config carrying the same inputs
   * is behaviour-identical to the old {@code new MultiPeerFollower(...)} + setter sequence. Nulls
   * fall back to the documented default, the two integer knobs clamp to {@code ≥ 1}, and the peer
   * sets are defensively copied to an immutable snapshot.
   */
  public MultiPeerConfig {
    liveEpochNonce = liveEpochNonce == null ? Optional.empty() : liveEpochNonce;
    tipEvents = tipEvents == null ? Optional.empty() : tipEvents;
    leiosHeaderDetector = leiosHeaderDetector == null ? Optional.empty() : leiosHeaderDetector;
    pipelineDepth = Math.max(1, pipelineDepth); // matches setPipelineDepth
    securityParamK = Math.max(1, securityParamK); // matches setSecurityParam
    peerGovernorMode = peerGovernorMode == null ? PeerGovernorMode.OFF : peerGovernorMode;
    rttView = rttView == null ? RttView.NONE : rttView;
    shadowLocalRoots = shadowLocalRoots == null ? Set.of() : Set.copyOf(shadowLocalRoots);
    seedPeers = seedPeers == null ? Set.of() : Set.copyOf(seedPeers);
    hotTarget = Math.max(1, hotTarget); // matches setWarmPool's clamp
    bigLedgerView = bigLedgerView == null ? Set::of : bigLedgerView;
    peerRank = peerRank == null ? PeerRankMode.ADOPTION : peerRank;
    // #197: a NaN/negative density is nonsense — normalise to "unknown" (0.0), which keeps the
    // pre-#197 preserve-first stall response.
    activeSlotsPerSecond =
        Double.isFinite(activeSlotsPerSecond) && activeSlotsPerSecond > 0
            ? activeSlotsPerSecond
            : 0.0;
    // #23: the optional liveness feeds normalise to empty (the follower keeps its own
    // nullable/no-op
    // defaults — () -> 0 depth and no shed controller).
    mempoolDepth = mempoolDepth == null ? Optional.empty() : mempoolDepth;
    livenessShed = livenessShed == null ? Optional.empty() : livenessShed;
    // Option-3 deep-re-anchor UTxO self-heal: empty ⇒ no self-heal (persist-only / non-LSM follow).
    deepReanchorGuard = deepReanchorGuard == null ? Optional.empty() : deepReanchorGuard;
    // Fix 1 (adopt-side stale-own-fork re-anchor): a null clock ⇒ "unknown" (Long.MIN_VALUE ⇒ the
    // escape never arms), a null mode ⇒ OFF (byte-identical to today).
    wallClockSlot = wallClockSlot == null ? () -> Long.MIN_VALUE : wallClockSlot;
    staleForkReanchorMode =
        staleForkReanchorMode == null
            ? MultiPeerSelection.StaleForkReanchorMode.OFF
            : staleForkReanchorMode;
    ownRelays = ownRelays == null ? Set::of : ownRelays;
    tentativePipelining = tentativePipelining == null ? Optional.empty() : tentativePipelining;
  }

  /**
   * The all-default config: every value at its documented default, byte-identical to constructing a
   * follower and calling none of the (retired) setters.
   */
  public static MultiPeerConfig defaults() {
    return builder().build();
  }

  /** A fresh builder; each fluent method mirrors one retired {@code MultiPeerFollower.setXxx}. */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * A mutable builder for {@link MultiPeerConfig}. Each method mirrors exactly one retired setter
   * (including the two multi-argument ones, {@link #peerGovernor} ← {@code setPeerGovernor} and
   * {@link #warmPool} ← {@code setWarmPool}), so a caller migrates a {@code follower.setX(...)}
   * sequence to a builder chain one-to-one. Raw inputs are stored verbatim; the record's compact
   * constructor performs the single normalisation pass.
   */
  public static final class Builder {
    private Optional<LiveEpochNonce> liveEpochNonce = Optional.empty();
    private Optional<TipEvents> tipEvents = Optional.empty();
    private Optional<LeiosHeaderFormatDetector> leiosHeaderDetector = Optional.empty();
    private int pipelineDepth = 1;
    private int securityParamK = DEFAULT_SECURITY_PARAM_K;
    private PeerGovernorMode peerGovernorMode = PeerGovernorMode.OFF;
    private RttView rttView = RttView.NONE;
    private Set<String> shadowLocalRoots = Set.of();
    private Set<String> seedPeers = Set.of();
    private boolean warmPool = false;
    private int hotTarget = DEFAULT_HOT_TARGET;
    private Supplier<Set<String>> bigLedgerView = Set::of;
    private PeerRankMode peerRank = PeerRankMode.ADOPTION;
    private double activeSlotsPerSecond = 0.0;
    private boolean adoptStuckReconnect = false;
    private Optional<IntSupplier> mempoolDepth = Optional.empty();
    private Optional<LivenessShedController> livenessShed = Optional.empty();
    private Optional<ChainDbReorgExecutor.DeepReanchorGuard> deepReanchorGuard = Optional.empty();
    private LongSupplier wallClockSlot = () -> Long.MIN_VALUE;
    private MultiPeerSelection.StaleForkReanchorMode staleForkReanchorMode =
        MultiPeerSelection.StaleForkReanchorMode.OFF;
    private Supplier<Set<String>> ownRelays = Set::of;
    private Optional<TentativeHeaderPipelining> tentativePipelining = Optional.empty();

    private Builder() {}

    /** ← {@code setLiveEpochNonce}. A {@code null} holder means "no producer feed". */
    public Builder liveEpochNonce(LiveEpochNonce holder) {
      this.liveEpochNonce = Optional.ofNullable(holder);
      return this;
    }

    /** ← {@code setTipEvents}. A {@code null} bus means "no consumer". */
    public Builder tipEvents(TipEvents bus) {
      this.tipEvents = Optional.ofNullable(bus);
      return this;
    }

    /** ← {@code setLeiosHeaderDetector}. A {@code null} detector means "off". */
    public Builder leiosHeaderDetector(LeiosHeaderFormatDetector detector) {
      this.leiosHeaderDetector = Optional.ofNullable(detector);
      return this;
    }

    /** ← {@code setPipelineDepth}. Clamped to {@code ≥ 1} by the record. */
    public Builder pipelineDepth(int depth) {
      this.pipelineDepth = depth;
      return this;
    }

    /** ← {@code setSecurityParam}. Clamped to {@code ≥ 1} by the record. */
    public Builder securityParamK(int k) {
      this.securityParamK = k;
      return this;
    }

    /** ← {@code setPeerGovernor} (mode + RTT view + local roots, wired together). */
    public Builder peerGovernor(PeerGovernorMode mode, RttView rttView, Set<String> localRoots) {
      this.peerGovernorMode = mode;
      this.rttView = rttView;
      this.shadowLocalRoots = localRoots;
      return this;
    }

    /** ← {@code setSeedPeers}. */
    public Builder seedPeers(Set<String> seedPeers) {
      this.seedPeers = seedPeers;
      return this;
    }

    /** ← {@code setWarmPool} (enabled + hot ceiling, wired together). */
    public Builder warmPool(boolean enabled, int hotTarget) {
      this.warmPool = enabled;
      this.hotTarget = hotTarget;
      return this;
    }

    /** ← {@code setBigLedgerView}. */
    public Builder bigLedgerView(Supplier<Set<String>> view) {
      this.bigLedgerView = view;
      return this;
    }

    /** ← {@code setPeerRank}. */
    public Builder peerRank(PeerRankMode mode) {
      this.peerRank = mode;
      return this;
    }

    /**
     * #197: the network's expected block density (active-slot coefficient / slot seconds) for the
     * stall-response plausibility judgement. 0.0 (default) = unknown ⇒ pre-#197 behaviour.
     */
    public Builder activeSlotsPerSecond(double activeSlotsPerSecond) {
      this.activeSlotsPerSecond = activeSlotsPerSecond;
      return this;
    }

    /**
     * Adopt-stuck watch: opt-in one-shot {@code forceReconnectAll} when the adopt-stuck alarm fires
     * (default OFF). Leave OFF unless the deployment has evidence the stuck class is a single
     * bad-serving peer rather than a deterministic validation/codec reject — an auto-reconnect on a
     * reject cannot help and only churns sessions. The alarm + published gauge fire regardless.
     */
    public Builder adoptStuckReconnect(boolean enabled) {
      this.adoptStuckReconnect = enabled;
      return this;
    }

    /**
     * #23: the read-only mempool-depth source for the liveness watchdog's "busy" signal (typically
     * {@code mempool::size}). A {@code null} source means "no mempool wired" ⇒ never busy ⇒ the
     * liveness watchdog is inert (the conservative default).
     */
    public Builder mempoolDepth(IntSupplier depth) {
      this.mempoolDepth = Optional.ofNullable(depth);
      return this;
    }

    /**
     * #23: the shared tx-diffusion shed switch the liveness watchdog engages/releases. A {@code
     * null} controller means the watchdog alarms + gauges but sheds nothing. Wire the SAME instance
     * into the diffusion factory ({@code MultiPeerFollower.tcpFactory(..., shed::shedding)}).
     */
    public Builder livenessShed(LivenessShedController shed) {
      this.livenessShed = Optional.ofNullable(shed);
      return this;
    }

    /**
     * The deep-re-anchor UTxO self-heal hook (RCA option 3). A {@code null} guard means "no
     * self-heal" — the conservative default for a persist-only / non-LSM follow where the settled
     * overlay (and thus the corruption class) does not exist.
     */
    public Builder deepReanchorGuard(ChainDbReorgExecutor.DeepReanchorGuard guard) {
      this.deepReanchorGuard = Optional.ofNullable(guard);
      return this;
    }

    /**
     * Fix 1 (adopt-side stale-own-fork re-anchor): the wall-clock slot source. A {@code null}
     * source (or the default) means "unknown" ⇒ the fork-lock escape never arms (safe default for a
     * follow with no slot clock).
     */
    public Builder wallClockSlot(LongSupplier wallClockSlot) {
      this.wallClockSlot = wallClockSlot == null ? () -> Long.MIN_VALUE : wallClockSlot;
      return this;
    }

    /**
     * Fix 1 rollout mode ({@code -Dcardano.bean.follow.staleForkReanchor}). A {@code null} mode ⇒
     * OFF (byte-identical to today).
     */
    public Builder staleForkReanchor(MultiPeerSelection.StaleForkReanchorMode mode) {
      this.staleForkReanchorMode =
          mode == null ? MultiPeerSelection.StaleForkReanchorMode.OFF : mode;
      return this;
    }

    /**
     * E53: this node's own relay addresses ({@code host:port}), excluded from the "peers hold our
     * blocks" drought evidence. A {@code null} supplier ⇒ none.
     */
    public Builder ownRelays(Supplier<Set<String>> ownRelays) {
      this.ownRelays = ownRelays == null ? Set::of : ownRelays;
      return this;
    }

    /**
     * P0: the tentative-header diffusion pipelining the follower publishes into (shared with the
     * relay serve-path reader). A {@code null} pipelining means the tentative announce stays inert
     * (the pre-P0 post-commit serve path).
     */
    public Builder tentativePipelining(TentativeHeaderPipelining tentativePipelining) {
      this.tentativePipelining = Optional.ofNullable(tentativePipelining);
      return this;
    }

    /** Build the immutable, normalised {@link MultiPeerConfig}. */
    public MultiPeerConfig build() {
      return new MultiPeerConfig(
          liveEpochNonce,
          tipEvents,
          leiosHeaderDetector,
          pipelineDepth,
          securityParamK,
          peerGovernorMode,
          rttView,
          shadowLocalRoots,
          seedPeers,
          warmPool,
          hotTarget,
          bigLedgerView,
          peerRank,
          activeSlotsPerSecond,
          adoptStuckReconnect,
          mempoolDepth,
          livenessShed,
          deepReanchorGuard,
          wallClockSlot,
          staleForkReanchorMode,
          ownRelays,
          tentativePipelining);
    }
  }
}
