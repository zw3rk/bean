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

import com.zw3rk.bean.consensus.HeaderSlotBound;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.consensus.VrfKeyBinding;
import com.zw3rk.bean.consensus.ledger.HeaderState;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongFunction;

/**
 * Praos block-header validation wired into the follow loop in <b>monitor mode</b> (CONS-1). For
 * each followed header it runs {@link HeaderValidator#verify} — the chain of trust (operational
 * cert, KES signature, VRF certificate, and, where the issuer's stake is known, the leader-VRF
 * threshold) — against the maintained Praos state, and <em>logs</em> any divergence. It never
 * rejects: like the {@link BlockValidator} CONS-2 monitor, this lets a soak confirm bean's header
 * validation agrees with the network on real headers before enforce mode is ever enabled (enforcing
 * before that risks halting on a valid header — a self-inflicted chain split).
 *
 * <p><b>Nonce evolution (increment 2).</b> The monitor maintains the {@link PraosNonces} loaded
 * from the snapshot's {@code PraosState} and evolves them as it follows: each header folds its VRF
 * output into the evolving/candidate nonce ({@link PraosNonces#applyBlock}, freezing the candidate
 * a randomness-stabilisation window before the epoch end), and each epoch boundary rolls the epoch
 * nonce ({@link PraosNonces#tickEpoch}). So the epoch nonce used to verify a header is correct
 * across epoch boundaries, not just within the snapshot's epoch.
 *
 * <p><b>Leadership vs. crypto-only (the remaining soak-gated piece).</b> The leader-stake threshold
 * needs the issuer's relative stake {@code σ} for <em>that</em> epoch. We have the snapshot's pool
 * distribution, which is exact for the snapshot's epoch; for issuers known there, the monitor
 * checks the full chain including leadership. For headers past the snapshot epoch the per-epoch
 * stake distribution comes from the live source ({@link #setLiveDistribution}); where no
 * distribution can be had for a header's epoch the monitor verifies the σ-independent chain (ocert
 * + KES + VRF certificate, which need only the evolved nonce and the header's own keys) and defers
 * the leadership threshold. That still catches a forged operational cert, KES signature or VRF
 * proof on any followed header; only the "did this pool deserve this slot" fairness check waits on
 * the σ refresh. All of this is validated against the live cardano-node oracle soak before enforce
 * mode (lode/runbooks/ m6-soak-crosscheck.md).
 *
 * <p><b>An issuer that is not in the distribution (C6, C26).</b> Deferral is for a missing
 * <em>distribution</em>, never for a missing <em>issuer</em>. When a distribution is in force for
 * the header's epoch (it has pools, and the source reports the epoch settled) and the issuer is not
 * in it, the header is refused whatever its proofs say: upstream's {@code VRFKeyUnknown}. The
 * proofs show which keys made the header, not that the cold key was elected. The refusal is the
 * lookup's own and is never left to the leader threshold: a stake of zero is what a pool in the
 * distribution can have, and the leader value does not refuse it at {@code f = 1}.
 *
 * <p><b>Operational-cert counter (CONS-5) and protocol version (CONS-10).</b> The monitor also
 * maintains the per-issuer operational-cert counters (loaded from the snapshot's {@code PraosState}
 * and advanced per block): a header's counter must satisfy {@code m ≤ n ≤ m+1} against the issuer's
 * last counter, else it is a replayed/rotated-out or skipped KES key the network rejects. These
 * checks are σ-independent, so they run across all epochs. It also tracks the chain's protocol
 * major version and logs when it advances (an intra-era hard fork whose new rules bean's frozen
 * validation may predate).
 *
 * <p>Not thread-safe: {@code check} is called only from the single follow-loop thread (the same
 * thread that drives block application), in chain order.
 */
public final class HeaderMonitor {

  @FunctionalInterface
  interface HeaderCheck {
    /**
     * @param registeredVrfKeyHash the issuer's on-chain VRF key hash when the issuer was found in
     *     the distribution in force, else {@code null} — see {@code HeaderValidator.verify}'s #202
     *     binding.
     */
    boolean verify(
        byte[] raw,
        byte[] epochNonce,
        Ratio sigma,
        Ratio activeSlotCoeff,
        long slotsPerKesPeriod,
        int maxKesEvolutions,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash);

    /**
     * As {@link #verify(byte[], byte[], Ratio, Ratio, long, int, boolean, byte[])}, told what the
     * monitor's lookup found: {@code issuerAbsent} is true when a stake distribution is in force
     * and settled for the header's epoch and the issuer has no entry in it. Such a header is
     * refused whatever the other arguments are: upstream's {@code VRFKeyUnknown} (defect C26;
     * cardano-ledger {@code a8202cd7f3}, {@code
     * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:203-206}). It is
     * never answered from the leader value, which succeeds at {@code f = 1} without reading the
     * stake ({@code libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:381-388}).
     *
     * <p>The default refuses without asking the check, so a check that does not know the flag
     * cannot admit an absent issuer. The production check hands the flag to {@code
     * HeaderValidator.verify}, which refuses where upstream does: after the KES signature, before
     * the registered VRF key, the VRF proof and the leader value.
     */
    default boolean verify(
        byte[] raw,
        byte[] epochNonce,
        Ratio sigma,
        Ratio activeSlotCoeff,
        long slotsPerKesPeriod,
        int maxKesEvolutions,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash,
        boolean issuerAbsent) {
      return !issuerAbsent
          && verify(
              raw,
              epochNonce,
              sigma,
              activeSlotCoeff,
              slotsPerKesPeriod,
              maxKesEvolutions,
              checkLeadership,
              registeredVrfKeyHash);
    }
  }

  /** Immutable consensus state needed to validate the next header on one chain. */
  private record ValidationState(
      PraosNonces nonces,
      long currentEpoch,
      long lastFoldedSlot,
      Map<String, Long> ocertCounters,
      long maxProtocolMajor,
      HeaderValidator.LeiosPredecessor leiosPredecessor) {}

  private record Checkpoint(LedgerPoint point, ValidationState state) {}

  /** A fully validated speculative header branch, still invisible to live readers. */
  record Candidate(LedgerPoint anchor, ValidationState state, List<Checkpoint> checkpoints) {
    public Candidate {
      checkpoints = List.copyOf(checkpoints);
    }
  }

  /** Exact live state saved while a coordinated candidate switch is still fallible. */
  record LiveSnapshot(ValidationState state, List<Checkpoint> checkpoints) {
    LiveSnapshot {
      checkpoints = List.copyOf(checkpoints);
    }
  }

  private static final System.Logger LOG = System.getLogger(HeaderMonitor.class.getName());

  private final long snapshotEpoch;
  private final EpochSchedule epochs;
  private final Map<String, PoolDistribution.PoolStake> stakeByPoolId;
  private final Ratio activeSlotCoeff;
  private final long randomnessStabilisationWindow;
  private final long slotsPerKesPeriod;
  private final int maxKesEvolutions;
  private final int maxHistory;
  private volatile HeaderCheck headerCheck;
  private final Deque<Checkpoint> history = new ArrayDeque<>();

  /**
   * The live per-epoch stake-pool distribution maintained by the ledger-state tracker — supersedes
   * the static snapshot distribution past the snapshot epoch (G1b). Empty until wired (then the
   * monitor defers leadership outside the snapshot epoch, the original behaviour).
   */
  private Optional<PoolDistributionSource> liveDistribution = Optional.empty();

  // The evolving Praos chain nonces + the current epoch. {@code volatile}: the follow thread writes
  // them in check(); a block PRODUCER thread reads the live epoch nonce (liveEpochNonce) to forge
  // with the SAME η the network uses (G7 — the producer must not maintain its own η, which would
  // fold only its own ~1.5 blocks/epoch and diverge from the chain past a boundary). PraosNonces is
  // immutable, so a volatile read of the reference yields a consistent snapshot.
  private volatile PraosNonces nonces;

  /** The epoch the follower is currently in (advanced as boundaries are crossed). */
  private volatile long currentEpoch;

  /**
   * ZD56: the (epoch, nonces, last folded slot) triple as ONE immutable value, republished by the
   * follow thread after each group of writes. {@link #check} writes the nonces before the epoch, so
   * a lock-free reader of the three separate volatiles (the producer, the schedule emitter) can
   * pair the new η with the old epoch; {@link #epochSnapshot()} reads this reference once.
   */
  private record Published(long epoch, PraosNonces nonces, long lastFoldedSlot) {}

  private volatile Published published;

  private void publish() {
    published = new Published(currentEpoch, nonces, lastFoldedSlot);
  }

  /**
   * The slot of the last header this monitor folded into the nonces (idempotency guard). The follow
   * loop can deliver the same block more than once (catch-up→live overlap, batch re-fetch, a
   * roll-forward over already-seen blocks); folding a duplicate would <b>double-count</b> its VRF
   * contribution into the evolving/candidate nonce and corrupt the next self-evolved epoch nonce η
   * (a crypto-only header-divergence cascade past the first boundary — the {@code
   * LedgerStateTracker} has the same guard, which is why the <em>ledger</em> state did not drift).
   * Forward-only: a header at or before this slot is skipped. Follow-thread-confined (only {@link
   * #check} touches it).
   */
  // volatile: read lock-free by the producer / schedule emitter via nextEpochNonceFrozen (ZD56).
  private volatile long lastFoldedSlot = Long.MIN_VALUE;

  /**
   * Whether any header has been folded yet — by the boot-time replay ({@link #foldReplayedHeader})
   * or the live follow ({@code check}). The boot replay's (P, C] gap guard ({@code
   * SnapshotBoot#refuseMonitorNonceGap}) reads it: a monitor seeded at the snapshot that never
   * folded, replaying from a resumed overlay ahead of the snapshot, provably missed those headers.
   */
  boolean hasFolded() {
    return lastFoldedSlot >= 0;
  }

  /**
   * Per-issuer operational-cert counters (issuerHex → last counter), advanced per block (CONS-5).
   */
  private final Map<String, Long> ocertCounters;

  /**
   * PERF-DS-R2-01: cached immutable snapshot of {@link #ocertCounters}, rebuilt only when a
   * key/value mapping actually changes. {@link #validationState()} hands this same instance to
   * every checkpoint until the next real advance, instead of {@code Map.copyOf} per checkpoint.
   * Null means stale — the next capture rebuilds it.
   */
  private Map<String, Long> cachedOcertSnapshot = Map.of();

  /**
   * Highest protocol major version seen on the followed chain; -1 before the first header
   * (CONS-10).
   */
  private long maxProtocolMajor = -1;

  // Gated G1 nonce-evolution oracle check (diagnostic; off unless both -D set). At the target slot,
  // compare the live evolved Praos nonces to a REFERENCE node-derived snapshot's stored nonces
  // (SnapshotLoader.loadNonces of its 'state' file) — proving bean's per-block η evolution matches
  // the network when bootstrapped from an earlier snapshot and followed to the reference one. No
  // behaviour change when unset. -Dcardano.bean.nonce.verify.statefile=<snapshot 'state' file>
  // -Dcardano.bean.nonce.verify.slot=<the reference snapshot's slot>.
  private final long nonceVerifySlot;
  private final String nonceVerifyStateFile;
  private boolean nonceVerified;

  private boolean loggedDeferredLeadership;
  private boolean loggedUnknownOcertIssuer;
  private long checked; // headers verified (with or without leadership)
  // Of those, how many got a leadership verdict: the leader-stake threshold against the issuer's
  // own σ, or the refusal of an issuer absent from the distribution in force (C6, C26).
  private long leadershipChecked;
  private long divergences;
  private long implausibleSlots; // headers refused unexamined for a far-future slot (see check)
  private boolean loggedImplausibleSlot;
  private long sameSlotConflicts; // conflicting headers at an already-folded slot, no rollback
  private long obsoleteNodeHeaders; // headers that extended a ledger with an enacted major too high
  private boolean loggedObsoleteNode;

  // K-OBSOLETE: the ENACTED protocol major of the ledger the followed headers extend, or null when
  // this network serves no enacted pparams (then there is no accept-side ObsoleteNode check).
  private java.util.function.LongSupplier enactedProtocolMajor;

  // LF4 (rc-2026w41, step 6): the Leios parameters in force per epoch for the Leios header checks
  // (HeaderValidator.leiosHeaderChecks); see setLeiosParams. Read only for a Dijkstra header under
  // the rc-2026w41 rules. A missing schedule is this node's configuration (W42-DEV-2): logged once,
  // not counted as a header divergence.
  private LongFunction<LeiosParams> leiosParams;
  private boolean loggedMissingLeiosParams;

  // The state the last folded header leaves for the Leios header checks of the next one
  // (upstream's praosStateLastSlot + praosStateLeiosAnnouncement); part of every checkpoint, so a
  // rollback or a candidate branch starts from the state at its anchor. UNKNOWN until the first
  // fold.
  private HeaderValidator.LeiosPredecessor leiosPredecessor =
      HeaderValidator.LeiosPredecessor.UNKNOWN;

  private long leiosHeaderViolations; // headers that failed a Leios header check (LF4)

  // W42-4b D2: cross-epoch certificates counted while LEIOS_CERT_CROSS_EPOCH is not enforced.
  private long leiosCertCrossEpochCount;

  /**
   * Cap on tracked divergent header hashes — a healthy chain records none; bounds a pathological
   * run.
   */
  private static final int MAX_TRACKED_DIVERGENT_HEADERS = 4096;

  // G3 enforce-prep: header hashes (hex) of blocks that FAILED this monitor's Praos validation, so
  // the block producer can avoid forging on a tip bean considers illegitimately produced.
  // Thread-safe
  // (the follow thread records, the producer thread reads) + bounded (a healthy chain records
  // none).
  private final java.util.Set<String> divergentHeaderHashes =
      java.util.concurrent.ConcurrentHashMap.newKeySet();
  private long ocertChecked; // headers whose opcert counter was validated against a known baseline
  private long ocertViolations; // opcert-counter rule violations (CONS-5)
  private long
      futureProtocolVersions; // headers whose protocol major exceeds what bean supports (CONS-10)

  /**
   * The {@code slotsPerKESPeriod} the public Cardano networks publish. The node validates and
   * forges with the genesis value ({@link PraosParams}, C-KESGEN); this survives for offline tools
   * and tests pinned to a public network.
   */
  public static final long SLOTS_PER_KES_PERIOD = 129_600;

  public static final int MAX_KES_EVOLUTIONS = 62;

  /**
   * The highest protocol major this BUILD can follow and forge: the top of the last era bean forges
   * (Dijkstra, 12), from the {@link Era} registry — the ceiling of a node run with {@code --leios}.
   * It was a compiled 11 while bean forged 12 on magic-164 (K-OBSOLETE). The ceiling in force is
   * {@link #supportedProtocolMajor()}, which is 11 without the flag (LF1).
   */
  public static final long MAX_SUPPORTED_PROTOCOL_MAJOR = Era.highestImplementedProtocolMajor();

  /**
   * The highest protocol major THIS PROCESS follows and forges — upstream's {@code
   * MaxMajorProtVer}: one value that ouroboros-consensus takes from {@code cardanoProtocolVersion}
   * for both the forged header and the {@code ObsoleteNode} envelope check. LF1: 12 with {@code
   * --leios}, else 11, as the stock node's is 12 only under {@code ExperimentalHardForksEnabled}
   * (cardano-node 11.0.1 {@code cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}). An
   * ENACTED major above it halts the follow ({@link #setEnactedProtocolMajor}); a header that only
   * SIGNALS a higher major is normal (CONS-10). The flag must be defaulted on, or retired, in the
   * release that carries a real Dijkstra hard fork (see {@link Era#enableDijkstra}).
   */
  static long supportedProtocolMajor() {
    return Era.highestForgeableProtocolMajor();
  }

  /**
   * Upstream's {@code ObsoleteNode} condition ({@code envelopeCheck} in ouroboros-consensus {@code
   * Shelley/Protocol/EnvelopeChecks.hs}): the ledger this header extends has ENACTED a protocol
   * major above what this node supports ({@link #supportedProtocolMajor()}), so the node cannot
   * validate the chain any more. It is decided by the enacted version, never by the header's own
   * (signalled) major.
   */
  static boolean obsoleteNode(long enactedMajor) {
    return enactedMajor > supportedProtocolMajor();
  }

  /**
   * The enacted protocol major from {@code source}, or -1 when there is no source or it cannot be
   * read. An unreadable enacted major must not halt the node: the forge side has its own guard, and
   * a read failure is not evidence of a hard fork.
   */
  static long enactedMajorOrUnknown(java.util.function.LongSupplier source) {
    if (source == null) {
      return -1L;
    }
    try {
      return source.getAsLong();
    } catch (RuntimeException e) {
      return -1L;
    }
  }

  /**
   * The active-slot coefficient f the public networks publish (0.05 = 1/20). The node validates and
   * forges with the genesis f ({@link PraosParams}, K-FPARAM); this survives for offline tools and
   * tests pinned to a public network.
   */
  public static final Ratio MAINNET_ACTIVE_SLOT_COEFF = Ratio.of(1, 20);

  /**
   * The Praos randomness-stabilisation window {@code ⌈4k/f⌉} (cardano-ledger {@code
   * computeRandomnessStabilisationWindow}) — the slots before an epoch end at which the candidate
   * nonce freezes. With f = 1/20 this is {@code 80·k}: Preview (k=432) → 34560, Preprod/Mainnet
   * (k=2160) → 172800. <b>Only valid at f = 1/20</b>: the node uses {@link
   * PraosParams#randomnessStabilisationWindow()}, which takes f from the genesis (K-FPARAM).
   */
  public static long randomnessStabilisationWindow(long securityParam) {
    return 80 * securityParam; // ceil(4k / (1/20)) = 4k·20 = 80k
  }

  /** The genesis security parameter k per network magic (Preview 432; Preprod/Mainnet 2160). */
  public static long securityParam(long networkMagic) {
    return networkMagic == 2 ? 432 : 2160; // Preview=2 → 432; Preprod=1 / Mainnet → 2160
  }

  public HeaderMonitor(
      PraosNonces initialNonces,
      long snapshotEpoch,
      EpochSchedule epochs,
      PoolDistribution poolDistribution,
      Map<String, Long> initialOcertCounters,
      Ratio activeSlotCoeff,
      long randomnessStabilisationWindow,
      long slotsPerKesPeriod,
      int maxKesEvolutions) {
    this(
        initialNonces,
        snapshotEpoch,
        epochs,
        poolDistribution,
        initialOcertCounters,
        activeSlotCoeff,
        randomnessStabilisationWindow,
        slotsPerKesPeriod,
        maxKesEvolutions,
        new ProductionCheck(null));
  }

  /**
   * The production {@link HeaderCheck}: {@link HeaderValidator#verify} with the operator's VRF-key
   * binding posture ({@code null} is enforce) and the outcome of the monitor's lookup of the issuer
   * (C26).
   */
  private record ProductionCheck(VrfKeyBinding binding) implements HeaderCheck {
    @Override
    public boolean verify(
        byte[] raw,
        byte[] epochNonce,
        Ratio sigma,
        Ratio activeSlotCoeff,
        long slotsPerKesPeriod,
        int maxKesEvolutions,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      return verify(
          raw,
          epochNonce,
          sigma,
          activeSlotCoeff,
          slotsPerKesPeriod,
          maxKesEvolutions,
          checkLeadership,
          registeredVrfKeyHash,
          false);
    }

    @Override
    public boolean verify(
        byte[] raw,
        byte[] epochNonce,
        Ratio sigma,
        Ratio activeSlotCoeff,
        long slotsPerKesPeriod,
        int maxKesEvolutions,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash,
        boolean issuerAbsent) {
      return HeaderValidator.verify(
          raw,
          epochNonce,
          sigma,
          activeSlotCoeff,
          slotsPerKesPeriod,
          maxKesEvolutions,
          checkLeadership,
          registeredVrfKeyHash,
          binding,
          issuerAbsent);
    }
  }

  /**
   * Set the header VRF-key binding posture of the production check (resolved once at boot, before
   * the first header). A monitor built with an injected {@link HeaderCheck} is left unchanged.
   */
  public void setVrfKeyBinding(VrfKeyBinding binding) {
    if (headerCheck instanceof ProductionCheck) {
      this.headerCheck = new ProductionCheck(binding);
    }
  }

  HeaderMonitor(
      PraosNonces initialNonces,
      long snapshotEpoch,
      EpochSchedule epochs,
      PoolDistribution poolDistribution,
      Map<String, Long> initialOcertCounters,
      Ratio activeSlotCoeff,
      long randomnessStabilisationWindow,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      HeaderCheck headerCheck) {
    this.nonces = initialNonces;
    this.currentEpoch = snapshotEpoch;
    this.published = new Published(snapshotEpoch, initialNonces, Long.MIN_VALUE);
    this.snapshotEpoch = snapshotEpoch;
    this.epochs = epochs;
    this.activeSlotCoeff = activeSlotCoeff;
    this.randomnessStabilisationWindow = randomnessStabilisationWindow;
    this.slotsPerKesPeriod = slotsPerKesPeriod;
    this.maxKesEvolutions = maxKesEvolutions;
    // k recovered from the window ⌈4k/f⌉ as ⌊window·f/4⌋ (exact: the ceiling adds < 1 slot, i.e.
    // < f/4 < 1 after scaling). It was window/80, which is k only when f = 1/20 (K-FPARAM).
    this.maxHistory =
        Math.max(
            1,
            java.math.BigInteger.valueOf(randomnessStabilisationWindow)
                .multiply(activeSlotCoeff.numerator())
                .divide(activeSlotCoeff.denominator().multiply(java.math.BigInteger.valueOf(4)))
                .intValueExact());
    this.headerCheck = headerCheck;
    this.stakeByPoolId = new HashMap<>();
    for (PoolDistribution.PoolStake p : poolDistribution.pools()) {
      stakeByPoolId.put(HexFormat.of().formatHex(p.poolId()), p);
    }
    this.ocertCounters = new HashMap<>(initialOcertCounters);
    this.cachedOcertSnapshot = null; // lazily built by the first validationState()
    this.nonceVerifyStateFile = System.getProperty("cardano.bean.nonce.verify.statefile");
    this.nonceVerifySlot = Long.getLong("cardano.bean.nonce.verify.slot", -1L);
  }

  /** The active-slot coefficient f this monitor checks the leader threshold with. */
  Ratio activeSlotCoeff() {
    return activeSlotCoeff;
  }

  /** The randomness-stabilisation window (slots) at which this monitor freezes the candidate η. */
  long randomnessStabilisationWindow() {
    return randomnessStabilisationWindow;
  }

  /** The {@code slotsPerKESPeriod} this monitor checks op-cert windows with. */
  long slotsPerKesPeriod() {
    return slotsPerKesPeriod;
  }

  /** The {@code maxKESEvolutions} this monitor checks op-cert windows with. */
  int maxKesEvolutions() {
    return maxKesEvolutions;
  }

  /** Private isolated copy used only while validating a candidate branch. */
  private HeaderMonitor(HeaderMonitor source, ValidationState state) {
    this.snapshotEpoch = source.snapshotEpoch;
    this.epochs = source.epochs;
    this.stakeByPoolId = source.stakeByPoolId;
    this.activeSlotCoeff = source.activeSlotCoeff;
    this.randomnessStabilisationWindow = source.randomnessStabilisationWindow;
    this.slotsPerKesPeriod = source.slotsPerKesPeriod;
    this.maxKesEvolutions = source.maxKesEvolutions;
    this.maxHistory = source.maxHistory;
    this.headerCheck = source.headerCheck;
    this.liveDistribution = source.liveDistribution;
    this.enforce = source.enforce;
    this.ocertBaselineComplete = source.ocertBaselineComplete;
    this.enactedProtocolMajor = source.enactedProtocolMajor;
    this.wallClockSlot = source.wallClockSlot;
    this.maxBlockHeaderSize = source.maxBlockHeaderSize;
    this.maxBlockHeaderSizeAt = source.maxBlockHeaderSizeAt;
    this.leiosParams = source.leiosParams;
    this.nonces = state.nonces();
    this.currentEpoch = state.currentEpoch();
    this.lastFoldedSlot = state.lastFoldedSlot();
    this.published = new Published(state.currentEpoch(), state.nonces(), state.lastFoldedSlot());
    this.ocertCounters = new HashMap<>(state.ocertCounters());
    // The fork starts from the anchor's exact snapshot; the state's map is immutable (built by
    // validationState), so it doubles as this fork's cache until its first real advance.
    this.cachedOcertSnapshot = state.ocertCounters();
    this.maxProtocolMajor = state.maxProtocolMajor();
    this.leiosPredecessor = state.leiosPredecessor();
    this.nonceVerifyStateFile = null;
    this.nonceVerifySlot = -1L;
  }

  /**
   * Wire the live per-epoch stake-pool distribution (the ledger-state tracker). Once set,
   * leadership (σ) is checked past the snapshot epoch using the maintained distribution instead of
   * being deferred — the G1b removal of the monitor's epoch-boundary pause. Call once, after the
   * tracker is built. Package-visible for the FullNodeMain wiring + tests.
   */
  void setLiveDistribution(PoolDistributionSource source) {
    this.liveDistribution = Optional.ofNullable(source);
  }

  // CONS-1 / G3 enforce: when true, a genuine header-validation failure (a failed Praos verify, or
  // an opcert-counter violation) THROWS HeaderValidationException instead of only logging, so the
  // single-peer follow halts-and-alerts rather than adopting a header bean rejects. Crypto + the
  // opcert-counter rule are always safe to enforce (the G1 cross-boundary nonce is confirmed live);
  // leadership-σ enforcement additionally needs the live distribution (setLiveDistribution /
  // HE-A2).
  // The crypto-only path (no distribution to judge against, checkLeadership=false) returns true on
  // sound crypto, so it never false-rejects here. An issuer absent from a distribution that IS in
  // force is not on that path: the lookup refuses it (C6, C26). Default off (monitor mode).
  //
  // N-MED-05: under enforce, an UNWIRED liveDistribution past the snapshot epoch is refused loudly
  // in check() (IllegalStateException) instead of silently downgrading every header to crypto-only
  // — "enforce" that never rejects a non-leader. A deliberately σ-less enforce run (the synthetic
  // soaks) wires an explicitly-empty source: setLiveDistribution(epoch -> Optional.empty()).
  private boolean enforce = false;

  /**
   * Enable enforce mode (see the {@code enforce} field). Package-visible for the FullNodeMain
   * wiring and tests; mirrors {@link #setLiveDistribution}.
   */
  void setEnforce(boolean enforce) {
    this.enforce = enforce;
  }

  /**
   * Whether this monitor rejects a diverging header (see {@link #setEnforce}). Package-visible so
   * the enforcement-posture banner reports the wired fact, never the flag alone (A-HIGH-14).
   */
  boolean enforcing() {
    return enforce;
  }

  /**
   * HC11: whether this monitor's op-cert counters are upstream's complete map — the snapshot's own
   * {@code PraosState} map, advanced by EVERY header since the snapshot point. Only then is a
   * first-seen issuer bounded to upstream's baseline 0 ({@code n ∈ {0, 1}}). A warm restart
   * re-seeds the monitor from the snapshot without replaying the stored chain, so an issuer that
   * registered after the snapshot and reached counter 2 before the restart has no entry here while
   * upstream holds its counter; refusing it would halt an enforcing follow on an honest header. Off
   * (the first counter is recorded at any value, as before HC11) unless the boot declares that the
   * store holds nothing past the snapshot point ({@code StorageStage#holdsNothingPast}), as the
   * per-peer validators' {@code PeerHeaderValidator#setOcertBaselineComplete} is declared.
   */
  private boolean ocertBaselineComplete = false;

  /** HC11: declare the counter map complete (see {@link #ocertBaselineComplete}). */
  void setOcertBaselineComplete(boolean complete) {
    this.ocertBaselineComplete = complete;
  }

  boolean ocertBaselineComplete() {
    return ocertBaselineComplete;
  }

  /**
   * Wire the ENACTED protocol major (the served pparams) for the accept-side {@code ObsoleteNode}
   * check (K-OBSOLETE). While it exceeds {@link #MAX_SUPPORTED_PROTOCOL_MAJOR}, enforce mode
   * refuses every header, so the follow halts at the last block bean can validate, as upstream's
   * envelope check does; monitor mode logs and counts. Unwired (null) disables the check.
   */
  void setEnactedProtocolMajor(java.util.function.LongSupplier source) {
    this.enactedProtocolMajor = source;
  }

  // HDR27-1: the max block-header size in force at a header's slot, for upstream's
  // HeaderSizeTooLarge envelope check (ehvHeaderSize <= ccMaxBHSize,
  // EnvelopeChecks.hs:74-91). Unwired (both null) means unknown — the check fails open, exactly as
  // before this fix. Package-visible setters mirror setLiveDistribution; the candidate copy
  // constructor below carries both across, so a branch is judged under the same bound.
  private java.util.function.LongSupplier maxBlockHeaderSize;
  private java.util.function.LongUnaryOperator maxBlockHeaderSizeAt;

  /**
   * HDR27-1: wire the flat max block-header size (the snapshot's served pparams). Package-visible
   * for the FullNodeMain wiring and tests.
   */
  void setMaxBlockHeaderSize(java.util.function.LongSupplier source) {
    this.maxBlockHeaderSize = source;
  }

  /**
   * HDR27-1: wire the per-slot max block-header size (the block validator's view, which follows
   * enactments per epoch). Takes precedence over {@link #setMaxBlockHeaderSize}.
   */
  void setMaxBlockHeaderSizeAt(java.util.function.LongUnaryOperator source) {
    this.maxBlockHeaderSizeAt = source;
  }

  /** HDR27-1: the header-size bound in force at {@code slot}, or 0 when unknown/unreadable. */
  private long maxBlockHeaderSizeAt(long slot) {
    return HeaderValidationSources.maxBlockHeaderSizeAt(
        slot, maxBlockHeaderSizeAt, maxBlockHeaderSize);
  }

  // CON-2: the current wall-clock slot, for the future-header ceiling. Unwired (null) means
  // unknown — the ceiling fails open and only the per-hop `HeaderSlotBound.plausible` bound
  // applies, exactly as before this fix.
  private java.util.function.LongSupplier wallClockSlot;
  private boolean loggedFutureSlot;
  private long futureSlots; // headers refused unexamined beyond the wall-clock ceiling (see check)

  /**
   * CON-2: wire the current wall-clock slot source. Package-visible for the FullNodeMain wiring and
   * tests; mirrors {@link #setLiveDistribution}.
   */
  void setWallClockSlot(java.util.function.LongSupplier wallClockSlot) {
    this.wallClockSlot = wallClockSlot;
  }

  /** Headers refused by the CON-2 future-slot ceiling — the count the test asserts. */
  long futureSlotCount() {
    return futureSlots;
  }

  /** The wall-clock slot, or {@code < 0} when unknown (CON-2 fails open). */
  private long wallClockSlot() {
    return HeaderValidationSources.wallClockSlot(wallClockSlot);
  }

  /** The enacted protocol major the ObsoleteNode check reads, or -1 when unwired or unreadable. */
  long enactedProtocolMajor() {
    return enactedMajorOrUnknown(enactedProtocolMajor);
  }

  /**
   * Wire the Leios parameters in force per epoch for the rc-2026w41 Leios header checks (LF4, w41
   * step 6): {@code paramsForEpoch} answers for the epoch of a header's slot, as upstream's ledger
   * view is forecast for the header's own slot. Production passes the governed schedule ({@code
   * LeiosParamsSchedule::paramsFor}). Unwired, every Dijkstra header read under the rc-2026w41
   * rules fails the checks ({@code PARAMETERS_UNKNOWN}); W35/W36 never read it.
   */
  void setLeiosParams(LongFunction<LeiosParams> paramsForEpoch) {
    this.leiosParams = paramsForEpoch;
  }

  /**
   * The schedule {@link #setLeiosParams} installed, or null when this monitor cannot judge a W41
   * Dijkstra header. {@link NodeFollower#follow} refuses to dial in that case.
   */
  LongFunction<LeiosParams> leiosParamsOrNull() {
    return leiosParams;
  }

  /** The Leios parameters in force at {@code slot}, or {@code null} when none can be had. */
  private LeiosParams leiosParamsAt(long slot) {
    return HeaderValidationSources.leiosParamsAt(slot, leiosParams, epochs::epochOf);
  }

  /**
   * Advance the maintained nonce to {@code epoch}, if newer (normally one boundary): the new epoch
   * nonce is the previous epoch's frozen candidate ⭒ its last-block nonce. CON-13: exactly ONE
   * transition per header, however many epoch numbers are crossed — upstream {@code
   * tickChainDepState} ticks on the boolean {@code isNewEpoch} transition, not once per skipped
   * epoch number (see the same fix in {@code PeerHeaderValidator} and {@code GenesisVrfReplay}).
   * Shared by the live {@link #check} path and the boot-time replay fold ({@link
   * #foldReplayedHeader}), so both evolve η identically.
   */
  private void tickToEpoch(long epoch) {
    // LEADOFF-1 pinned oracle (Regression_z_leadoff T+2): same virgin synthetic-seed arm as
    // `PeerHeaderValidator.tickTo` — real from-genesis seeds are all-NEUTRAL, so live paths
    // take the single transition in the `else if` below.
    if (lastFoldedSlot < 0
        && nonces.lab().equals(Nonce.NEUTRAL)
        && !nonces.lastEpochBlock().equals(Nonce.NEUTRAL)) {
      while (currentEpoch < epoch) {
        nonces = nonces.tickEpoch();
        currentEpoch++;
      }
    } else if (currentEpoch < epoch) {
      nonces = nonces.tickEpoch();
      currentEpoch = epoch;
    }
    publish(); // after every tick write: nonces and epoch move together for lock-free readers
  }

  /**
   * Fold one settled header from the boot-time fast-restart replay into the Praos nonces — the same
   * tick ({@link #tickToEpoch}) and {@link PraosNonces#applyBlock} contribution the live {@link
   * #check} path folds, minus validation: disk-settled headers were validated when first followed
   * (the ledger replay trusts them the same way), and the replay thread must not emit divergences,
   * advance opcert counters, or touch Leios predecessor state.
   *
   * <p>Without this the monitor only ever sees post-boot live headers: a boot from a pre-freeze
   * snapshot after the randomness freeze leaves the candidate at its snapshot value forever, so the
   * next epoch nonce η is wrong — the follow then VRF-rejects the canonical first block of the next
   * epoch (enforce wedge) and every schedule derived from it is wrong. Folding the replayed range
   * closes exactly that hole: the freeze is witnessed from local disk, no network re-follow needed.
   *
   * <p>Boot-thread-confined like the replay sink (never concurrent with the follow thread), in
   * chain order. The idempotency guard mirrors {@link #check}: a header at or before the last
   * folded slot is skipped (same-slot hash comparison included), so a re-run over an overlapping
   * range cannot double-count a contribution.
   *
   * <p>S3 (fold-l0 M3): synchronized, so the tracker's concurrent point-keyed {@link
   * #headerStateAt} read never races the fold. The boot replay and the tests fold from a single
   * thread, so this changes no existing behaviour; the live {@code check} path keeps its own
   * discipline (S4 hardens it when it moves single-peer readers onto the adapter).
   */
  synchronized void foldReplayedHeader(BlockHeader header) {
    long slot = header.slot();
    if (slot <= lastFoldedSlot) {
      byte[] foldedHash = foldedHeaderHashAt(slot);
      if (foldedHash != null && !Arrays.equals(foldedHash, header.headerHash())) {
        throw new IllegalStateException(
            "replay folded a conflicting header at already-folded slot "
                + slot
                + " without a rollback — refusing to corrupt η");
      }
      return;
    }
    tickToEpoch(epochs.epochOf(slot));
    byte[] prevHash = header.prevHash().length == 0 ? null : header.prevHash();
    Nonce labNonce = prevHash == null ? Nonce.NEUTRAL : new Nonce(prevHash);
    nonces =
        nonces.applyBlock(
            header.vrfOutput(),
            labNonce,
            slot,
            epochs.firstSlotOf(currentEpoch + 1),
            randomnessStabilisationWindow);
    lastFoldedSlot = slot;
    recordCheckpoint(header);
    publish();
  }

  /**
   * R7/B1: seed this virgin monitor at a validated resume point from the persisted {@link
   * PraosNonceCheckpoint} there — the checkpoint's <em>actual</em> η/epoch/op-cert state at that
   * point, so a TRUST resume whose overlay is ahead of the snapshot (C &gt; P) does not replay from
   * a snapshot seed that never saw (P, C]. Marks the monitor folded to the checkpoint's slot (with
   * its post-header checkpoint retained, so a rollback to exactly C restores this state) — the
   * boot-time replay then folds only (C, tip], and {@link SnapshotBoot}'s gap guard sees a
   * non-virgin monitor and stands down.
   *
   * <p>Call only with a checkpoint the boot already validated for <em>this</em> resume (its point
   * is the resume point, its state pairs with that point, it is on our chain): this method trusts
   * its argument the way the constructor trusts the snapshot seed. Boot-thread-confined like {@link
   * #foldReplayedHeader} (never concurrent with the follow thread).
   */
  void seedFromCheckpoint(PraosNonceCheckpoint checkpoint) {
    nonces = checkpoint.nonces();
    currentEpoch = checkpoint.epoch();
    ocertCounters.clear();
    ocertCounters.putAll(checkpoint.opcertCounters());
    cachedOcertSnapshot = null; // rebuilt lazily by the next validationState()
    lastFoldedSlot = checkpoint.slot();
    history.clear();
    publish();
    history.addLast(
        new Checkpoint(new LedgerPoint(checkpoint.slot(), checkpoint.hash()), validationState()));
    trimHistory();
  }

  /**
   * Convenience for tests / byte[] callers: decode the Conway header, then validate it. The monitor
   * must never disrupt the follow loop, so a malformed/non-Conway header is logged and treated as
   * "not validated" ({@code false}) rather than throwing.
   */
  public boolean check(byte[] conwayHeader) {
    BlockHeader decoded;
    try {
      decoded = BlockHeader.decodeConway(conwayHeader);
    } catch (RuntimeException malformed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "[hdrmon] could not decode header for monitoring: " + malformed);
      return false;
    }
    return check(decoded);
  }

  /**
   * Validate one followed header (already decoded by the follower), evolving the Praos nonces and
   * logging a divergence if it fails. In <b>monitor</b> mode it never throws (logs the divergence
   * and returns {@code false}); in <b>enforce</b> mode (see {@link #setEnforce}) a genuine failure
   * throws {@link HeaderValidationException} so the follow loop halts before adopting the header.
   * Returns the validation verdict ({@code true} = passed / {@code false} = failed); callers ignore
   * it in monitor mode (it is returned for tests).
   *
   * <p>Reads the header fields off the {@link BlockHeader} record the follower already decoded,
   * rather than re-walking the 10-field {@code header_body} CBOR a second time (the network layer
   * already parsed it). The raw bytes ({@link BlockHeader#rawHeader()}) are still needed for the
   * Praos header validator and the divergence hash.
   */
  public boolean check(BlockHeader header) {
    byte[] raw = header.rawHeader();
    long slot = header.slot();
    // The parent header's hash, or null at the genesis successor (BlockHeader uses an empty array).
    byte[] prevHash = header.prevHash().length == 0 ? null : header.prevHash();
    byte[] vrfOutput = header.vrfOutput();
    long opcertCounter = header.opcertCounter();
    long protocolMajor = header.protocolMajor();

    // Idempotency guard: the follow loop can re-deliver a block already folded (catch-up→live
    // overlap, batch re-fetch). Re-folding would double-count this header's VRF contribution into
    // the
    // evolving/candidate nonce and corrupt the next epoch nonce η — so skip a header at or before
    // the
    // last folded slot. (The block was already validated on its first delivery; no re-log.)
    //
    // DEF-3: the skip must not be hash-blind. Tolerating "same slot" alone would silently bless —
    // return true, "validated" — a DIFFERENT header at a slot we already folded. That is never a
    // re-delivery: a legitimate replacement branch arrives behind a RollBackward, which rewinds
    // lastFoldedSlot below it ({@link #rollbackTo}) before its headers reach this guard. A
    // conflicting header here with no rollback is same-slot equivocation or a follow-loop
    // invariant breach, so where the retained history still holds the folded point we compare
    // hashes: identical → the load-bearing idempotent skip (the G1 nonce-double-fold fix) stays;
    // different → a logged/flagged divergence (never folded, the producer must not build on it),
    // and under enforce a refusal like any other bad header — nothing is adopted unvalidated.
    // Slots older than the retained history window stay tolerated (nothing left to compare).
    if (slot <= lastFoldedSlot) {
      byte[] foldedHash = foldedHeaderHashAt(slot);
      if (foldedHash != null && !Arrays.equals(foldedHash, header.headerHash())) {
        sameSlotConflicts++;
        flagDivergentHeader(header);
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdrmon] DIVERGENCE (same-slot conflict): slot %d re-delivered with header %s but"
                    + " %s was already folded there and no rollback intervened — same-slot"
                    + " equivocation or a follow-loop invariant breach; not folded (DEF-3)",
                slot,
                HexFormat.of().formatHex(header.headerHash()),
                HexFormat.of().formatHex(foldedHash)));
        if (enforce) {
          // No epoch tick has run yet on this path — nothing to unwind before refusing.
          throw new HeaderValidationException(
              slot,
              raw,
              "conflicting header at already-folded slot " + slot + " without a rollback (DEF-3)");
        }
        return false;
      }
      return true;
    }

    // CON-2: a header from beyond the wall-clock ceiling (a pre-mined future chain) is counted
    // and logged here, before the epoch evolution below. In enforce mode it is refused (never
    // evolved, never folded — the network has not produced it yet, so there is nothing to
    // disagree with, and evolving to it would corrupt η). In monitor mode the follow adopts the
    // block anyway and the state must follow the adopted chain, so processing continues and the
    // header folds below; only the count records it.
    if (!HeaderSlotBound.timely(slot, wallClockSlot())) {
      futureSlots++;
      if (!loggedFutureSlot) {
        loggedFutureSlot = true;
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdrmon] header at slot %d is beyond the wall-clock ceiling"
                    + " (wall-clock slot %d + %d skew) — no conforming peer can produce it yet"
                    + " (CON-2); %s; logged once, counted thereafter",
                slot,
                wallClockSlot(),
                HeaderSlotBound.MAX_FUTURE_SLOT_SKEW,
                enforce ? "refusing without examining it" : "monitor mode, still processing it"));
      }
      if (enforce) {
        // Throw, like every other enforce refusal: the follow discards this method's boolean, so a
        // bare `false` still adopted the block while its VRF output was never folded, leaving η
        // behind bean's own chain (ZD12). Nothing has been mutated yet, so nothing to unwind.
        // Upstream disconnects a peer for a header past the clock skew (ouroboros-consensus
        // MiniProtocol/ChainSync/Client/InFutureCheck.hs:115-168, FarFutureHeaderException;
        // defaultClockSkew = 2 s, :206-207); this bound is 300 slots, strictly looser.
        throw new HeaderValidationException(
            slot,
            raw,
            "header slot "
                + slot
                + " is beyond the wall-clock ceiling (wall-clock slot "
                + wallClockSlot()
                + " + "
                + HeaderSlotBound.MAX_FUTURE_SLOT_SKEW
                + ") (CON-2)");
      }
    }
    // BEAN-AR-20260818-01: refuse an implausibly-far-future slot BEFORE the epoch evolution below.
    // That loop runs one Blake2b tickEpoch per epoch crossed and it runs ahead of every crypto
    // check, so the slot a peer writes into its header decides how much work it buys us: a 9-byte
    // uint of 2^62 is ~10^13 iterations. Worse than the CPU, this loop MUTATES the maintained nonce
    // with no undo log on this path (unlike PeerHeaderValidator.verify, which snapshots for its
    // undo log), so one such header would leave η thousands of epochs ahead and every subsequent
    // legitimate header scored against the wrong epoch nonce — permanently. Refusing before the
    // tick is what prevents that; bounding the loop would not.
    //
    // Refused the way this method's contract already handles a malformed header — logged, reported
    // as "not validated", never thrown — and deliberately NOT as a divergence: (1) throwing here,
    // even in enforce mode, would let a single crafted header halt the follow loop, trading a CPU
    // cost for a liveness failure that is strictly worse for the attacker's benefit; (2) a
    // divergence means "bean rejected what the network ACCEPTED, investigate before enforce", and
    // the network rejects these too, so counting them would both mislead the report and let a flood
    // fill the bounded divergent-hash set and crowd out real findings.
    if (!HeaderSlotBound.plausible(slot, lastFoldedSlot, lastFoldedSlot >= 0)) {
      implausibleSlots++;
      if (!loggedImplausibleSlot) {
        loggedImplausibleSlot = true;
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdrmon] refusing header at implausible slot %d (last folded %d) without examining"
                    + " it — no conforming peer can produce it, and evolving the nonce to its epoch"
                    + " would corrupt η (BEAN-AR-20260818-01); logged once, counted thereafter",
                slot, lastFoldedSlot));
      }
      return false;
    }

    // K-OBSOLETE: upstream's ObsoleteNode envelope check. The ledger has ENACTED a major bean does
    // not support, so bean cannot validate this header's chain. Enforce refuses it here, before the
    // tick, so there is nothing to unwind; monitor logs and continues (the block is adopted anyway,
    // and the nonce must follow the adopted chain).
    long enactedMajor = enactedMajorOrUnknown(enactedProtocolMajor);
    if (obsoleteNode(enactedMajor)) {
      obsoleteNodeHeaders++;
      if (!loggedObsoleteNode) {
        loggedObsoleteNode = true;
        LOG.log(
            System.Logger.Level.ERROR,
            String.format(
                "[hdrmon] OBSOLETE NODE: the chain has enacted protocol major %d but bean supports"
                    + " at most %d (slot %d) — upgrade bean, or run --leios on a Leios network;"
                    + " %s (K-OBSOLETE)",
                enactedMajor,
                supportedProtocolMajor(),
                slot,
                enforce ? "refusing every header until then" : "monitor mode, not refusing"));
      }
      if (enforce) {
        throw new HeaderValidationException(
            slot,
            raw,
            "ObsoleteNode: enacted protocol major "
                + enactedMajor
                + " exceeds bean's supported "
                + supportedProtocolMajor());
      }
    }

    // HDR27-1: upstream's HeaderSizeTooLarge envelope check (ehvHeaderSize <= ccMaxBHSize,
    // EnvelopeChecks.hs:74-91): the header's verbatim bytes against the bound in force at its slot.
    // Before the epoch tick, so an enforce refusal has nothing to unwind; monitor mode logs, flags
    // and folds a real refusal (the block is adopted anyway), and the verdict is false either way,
    // so a candidate branch carrying such a header is refused (validateCandidate). Unset (0) or
    // unreadable fails open, exactly as before this fix.
    long maxBhSize = maxBlockHeaderSizeAt(slot);
    boolean headerSizeValid = !(maxBhSize > 0 && raw != null && raw.length > maxBhSize);
    if (!headerSizeValid) {
      divergences++;
      flagDivergentHeader(header);
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[hdrmon] DIVERGENCE (HeaderSizeTooLarge): header at slot %d size %d exceeds"
                  + " maxBlockHeaderSize %d",
              slot, raw.length, maxBhSize));
      if (enforce) {
        throw new HeaderValidationException(
            slot,
            raw,
            "HeaderSizeTooLarge: header size "
                + raw.length
                + " exceeds maxBlockHeaderSize "
                + maxBhSize);
      }
    }

    // LF4 (rc-2026w41, step 6): Praos2's Leios header checks — LeiosEbTooBig, then
    // LeiosCertWithoutAnnouncement / LeiosCertTooYoung against the predecessor this monitor folded
    // — before the KES and VRF checks, as upstream runs them (ouroboros-consensus 5cc95f4c
    // PolyPraos.hs:608-615). Dijkstra headers under the rc-2026w41 rules only; every other header
    // passes unjudged. Armed W42 observes a certificate whose announcement is in an earlier epoch
    // (the epoch tick clears it). D2 counts and logs that case, then keeps the W41 verdict, unless
    // -Dcardano.bean.leiosCertCrossEpoch.blockEnforce=true, which refuses it. Before the tick, so
    // an enforce refusal has nothing to unwind. Monitor mode logs, flags and folds a real refusal
    // (the block is adopted anyway); the verdict is false either way, so a candidate branch
    // carrying such a header is refused (validateCandidate).
    String issuerHex =
        HexFormat.of().formatHex(header.issuerVkeyHash()); // poolId = hash(cold vkey)
    HeaderValidator.LeiosHeaderVerdict leios =
        HeaderValidator.leiosBlockPathChecks(
            header,
            leiosPredecessor,
            this::leiosParamsAt,
            epochs::epochOf,
            detail -> {
              leiosCertCrossEpochCount++;
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format(
                      "[hdrmon] LEIOS_CERT_CROSS_EPOCH: header at slot %d issuer %s — %s"
                          + " (D2, count only; -Dcardano.bean.leiosCertCrossEpoch.blockEnforce=true"
                          + " refuses)",
                      slot, issuerHex, detail));
            });
    if (leios.refused()) {
      if (leios.failure() == HeaderValidator.LeiosHeaderFailure.PARAMETERS_UNKNOWN) {
        // W42-DEV-2: our schedule is missing. Do not flag a divergence and do not count a Leios
        // violation. Enforce still refuses the header so it is not adopted; monitor mode keeps
        // following the adopted chain (the nonce fold below) and reports the header unjudged.
        if (!loggedMissingLeiosParams) {
          loggedMissingLeiosParams = true;
          LOG.log(
              System.Logger.Level.ERROR,
              String.format(
                  "[hdrmon] no Leios parameters for slot %d — the header is not judged. This is"
                      + " bean's schedule, not a peer divergence (%s)",
                  slot, leios.detail()));
        }
        if (enforce) {
          throw new HeaderValidationException(
              slot,
              raw,
              "no Leios parameters for slot "
                  + slot
                  + " ("
                  + leios.detail()
                  + "); bean's schedule is missing");
        }
      } else {
        leiosHeaderViolations++;
        flagDivergentHeader(header);
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdrmon] DIVERGENCE (Leios header check %s): header at slot %d — %s (LF4)",
                leios.failure().upstreamName(), slot, leios.detail()));
        if (enforce) {
          throw new HeaderValidationException(
              slot,
              raw,
              "Leios header check " + leios.failure().upstreamName() + ": " + leios.detail());
        }
      }
    }

    // BEAN-AR-20260818-09 (single-peer arm) — capture the pre-tick nonce state for the ENFORCE undo
    // below. The tick that follows mutates η ahead of every crypto check, and `currentEpoch` is
    // monotone: without this, a header the monitor REFUSES (enforce ⇒ throw, block never adopted,
    // this header never folded) leaves the nonce state permanently one or more epochs ahead of the
    // chain, and every subsequent legitimate header is then scored against the wrong epoch nonce.
    // Reachable since the consensus-side fix turned a malformed operational cert from an exception
    // out of the header crypto into an ordinary `false` verdict here.
    //
    // Deliberately NOT restored on the MONITOR path: there the follow loop adopts the block anyway
    // (NodeFollower discards this method's boolean — only the enforce throw stops adoption), and
    // the code below folds the header's VRF output into the nonce regardless of the verdict.
    // Undoing the tick while the block joins the chain would make η MISS an adopted block — the
    // same η-corruption in the opposite direction. Monitor mode's "the state follows the adopted
    // chain" is pinned by
    // Regression_ar20260818_01_header_monitor_far_future_slot#aGapOfExactlyTheAdvanceBoundIsStill-
    // Processed, whose fixture header also fails crypto.
    PraosNonces preTickNonces = nonces;
    long preTickEpoch = currentEpoch;
    // CON19-2: alongside the nonce/epoch snapshots, capture the pre-check protocol-major and the
    // issuer's pre-check opcert counter — both mutate below (CONS-10 observe, CONS-5 advance) ahead
    // of every post-tick enforce refusal, so a refused header must restore them too.
    long preCheckMaxProtocolMajor = maxProtocolMajor;

    tickToEpoch(epochs.epochOf(slot));
    byte[] epochNonce = nonces.epoch().value();
    // CON19-2: the issuer's pre-check opcert counter (null when the issuer is newly seen) — the
    // CONS-5 advance below runs ahead of every post-tick enforce refusal.
    Long preCheckOcertCounter = ocertCounters.get(issuerHex);

    // CONS-10: flag when the followed chain's protocol major version increases — an (intra-era)
    // hard fork whose new rules bean's frozen validation may predate. Logged once per new major.
    if (protocolMajor > maxProtocolMajor) {
      if (maxProtocolMajor >= 0) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "[hdrmon] protocol version advanced %d → %d at slot %d — re-check bean's"
                    + " header/ledger rule coverage for the new protocol version (CONS-10)",
                maxProtocolMajor, protocolMajor, slot));
      }
      maxProtocolMajor = protocolMajor;
    }
    // CONS-10: a header MAY carry a protocol major above bean's supported max — this is normal
    // hard-fork SIGNALLING (block producers stamp the next version to vote it in) and the network
    // accepts such headers under the still-lower ENACTED version. So we only OBSERVE it (count +
    // log once); we must NOT treat it as a divergence, because the block is valid under the enacted
    // rules and flagging it would (in enforce mode) wrongly make the producer skip every signalled
    // tip. The genuine "bean too old" condition is ENACTED > supported — a separate check that
    // needs
    // the enacted version from the ledger, deferred here. (An earlier version flagged this as a
    // divergence; on Preview, which signals PV12 over enacted PV11, that was a false positive.)
    long supportedMajor = supportedProtocolMajor();
    if (protocolMajor > supportedMajor && futureProtocolVersions == 0) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "[hdrmon] note: headers signal protocol version %d (> bean's supported %d) at slot %d"
                  + " — hard-fork signalling; not a divergence while the ENACTED version stays"
                  + " supported (CONS-10)",
              protocolMajor, supportedMajor, slot));
    }
    if (protocolMajor > supportedMajor) {
      futureProtocolVersions++;
    }

    // CONS-5: the operational-cert counter rule. The issuer's counter n must satisfy m ≤ n ≤ m+1
    // against the last counter m recorded for it — a smaller n is a replayed/rotated-out KES key, a
    // larger one skips ahead; the node rejects both (NoCounterForKeyHashOCERT / counter rule), and
    // skipping the check weakens key revocation. Monitor mode: log a violation and do NOT advance
    // the counter on it; advance to n on a valid header. σ-independent, so this runs across all
    // epochs. HC11: with a complete counter map (ocertBaselineComplete), an issuer absent from it
    // (e.g. registered after the snapshot) is judged against upstream's default baseline m = 0 —
    // upstream reads a missing entry as `Just 0` for a staked issuer and refuses an unstaked one,
    // so either way a first counter above 1 is refused (ouroboros-consensus 0ce94ef21
    // Protocol/Praos.hs:648-671). Without one, the first counter is recorded as it comes.
    boolean opcertValid = true;
    Long recorded = ocertCounters.get(issuerHex);
    if (recorded == null && !loggedUnknownOcertIssuer) {
      loggedUnknownOcertIssuer = true;
      LOG.log(
          System.Logger.Level.INFO,
          ocertBaselineComplete
              ? "[hdrmon] some issuers are absent from the snapshot opcert-counter map (registered"
                  + " after the snapshot); judging their first counter against baseline 0 (HC11)"
              : "[hdrmon] some issuers are absent from the opcert-counter map, which may not hold"
                  + " every counter since the snapshot (a warm restart); recording their first"
                  + " counter and validating subsequent headers");
    }
    if (recorded == null && !ocertBaselineComplete) {
      putOcertCounter(issuerHex, opcertCounter); // first-seen: no baseline to judge against
    } else {
      long m = recorded == null ? 0L : recorded;
      ocertChecked++;
      // CON-12: the counter is a word64 on the wire — membership in `{m, m + 1 mod 2^64}`,
      // since signed `m + 1` overflows at `Long.MAX_VALUE` (see `PeerHeaderValidator`).
      if (opcertCounter != m && opcertCounter != m + 1) {
        opcertValid = false;
        ocertViolations++;
        // A bad opcert counter is also a header the producer must not build on (G3 enforce-prep) —
        // record its hash, the same as a crypto/leadership failure.
        flagDivergentHeader(header);
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdrmon] DIVERGENCE (opcert counter): issuer %s at slot %d has counter %s,"
                    + " expected %s..%s — a replayed/stale or skipped KES key the network rejects"
                    + " (CONS-5)",
                issuerHex,
                slot,
                Long.toUnsignedString(opcertCounter),
                Long.toUnsignedString(m),
                Long.toUnsignedString(m + 1)));
        if (enforce) {
          // BEAN-AR-20260818-09: this header is refused and never folded — unwind the epoch tick.
          unwindEnforceRefusal(
              preTickNonces,
              preTickEpoch,
              preCheckMaxProtocolMajor,
              issuerHex,
              preCheckOcertCounter);
          throw new HeaderValidationException(
              slot,
              raw,
              "opcert counter "
                  + opcertCounter
                  + " for issuer "
                  + issuerHex
                  + " outside expected "
                  + m
                  + ".."
                  + (m + 1)
                  + " (CONS-5)");
        }
      } else {
        putOcertCounter(issuerHex, opcertCounter); // advance only on a valid counter
      }
    }

    // Leadership (σ): prefer the live per-epoch stake distribution (maintained past the snapshot
    // epoch by the ledger-state tracker, G1b); fall back to the static snapshot distribution
    // (snapshot epoch only) when the live source is unwired or has no answer for this epoch.
    //
    // C6: availability and membership are tracked separately, as PeerHeaderValidator does (A2).
    // `stake == null` means two different things: "there is no distribution to judge against"
    // (leadership is deferred, the proofs alone decide) and "there is one, and this issuer is not
    // in it". The second is a definite refusal, and it is the lookup's: upstream refuses before it
    // looks at the registered VRF key, the VRF proof or the leader value, VRFKeyUnknown
    // (ouroboros-consensus Protocol/Praos.hs doValidateVRFSignature; cardano-ledger a8202cd7f3
    // TPraos/Rules/Overlay.hs:203-206 praosVrfChecks). A distribution with no pools is what an
    // unseeded source serves, so it does not count as one in force.
    PoolDistribution.PoolStake stake = null;
    boolean distributionInForce = false;
    Optional<PoolDistribution> livePd =
        liveDistribution.flatMap(src -> src.poolDistributionForEpoch(currentEpoch));
    if (livePd.isPresent()) {
      distributionInForce = !livePd.get().pools().isEmpty();
      stake = livePd.get().poolForId(issuerHex);
    } else if (currentEpoch == snapshotEpoch) {
      stake = stakeByPoolId.get(issuerHex);
      distributionInForce = !stakeByPoolId.isEmpty();
    }
    // #149, the same frontier PeerHeaderValidator reads: absence is a verdict only where the
    // source reports this epoch's distribution settled. Beyond that frontier a reorg can still
    // re-freeze the distribution the source serves, and validateCandidate judges a branch against
    // the source's position on the live tip, not the branch's own. A static or snapshot source
    // reports every epoch settled. Read only for an absent issuer: the usual header pays nothing.
    // CON-8: the leadership-σ threshold is judged only against a SETTLED distribution — the
    // same frontier `PeerHeaderValidator` reads. `poolDistributionForEpoch` answers epoch e+1
    // from the `mark` snapshot as soon as the fold enters epoch e, but a boundary-crossing reorg
    // can still re-freeze `mark` until the fold passes the 3k/f settlement frontier; a threshold
    // computed from the unsettled `mark` false-rejects canonical headers. Beyond the frontier
    // this monitor verifies the σ-independent ocert/KES/VRF chain only, exactly like the
    // multi-peer validator — leadership is re-asserted once the frontier covers the epoch.
    long settledFrontier =
        liveDistribution.map(PoolDistributionSource::leadershipSettledEpoch).orElse(Long.MAX_VALUE);
    boolean leadershipApplicable = distributionInForce && currentEpoch <= settledFrontier;
    boolean issuerAbsent = stake == null && leadershipApplicable;

    boolean ok;
    if (stake != null) {
      // The pool's exact relative stake, cached per pool id on the live distribution when the
      // stake came from it (the snapshot fallback computes directly, as before).
      Ratio sigma = livePd.isPresent() ? livePd.get().relativeStakeForId(issuerHex) : null;
      if (sigma == null) {
        sigma = Ratio.of(stake.stakeNumerator(), stake.stakeDenominator());
      }
      ok =
          headerCheck.verify(
              raw,
              epochNonce,
              sigma,
              activeSlotCoeff,
              slotsPerKesPeriod,
              maxKesEvolutions,
              leadershipApplicable,
              // #202: the issuer IS in the distribution in force here, so its registered VRF key
              // hash is known and the header's VRF key must hash to it (VRFKeyWrongVRFKey).
              stake.vrfKeyHashReadOnly());
      if (leadershipApplicable) {
        leadershipChecked++;
      }
    } else {
      // N-MED-05, the A-HIGH-14 requireWiredUnderEnforce discipline: past the snapshot epoch the
      // leadership-σ threshold can only come from the live per-epoch distribution
      // (setLiveDistribution — the FullNodeMain G1b wiring). Under enforce an UNWIRED source would
      // silently downgrade every header to crypto-only: "enforce" would still verify ocert/KES/VRF
      // but never reject a non-leader. Refuse loudly instead of enforcing less than the posture
      // claims; monitor mode keeps the graceful logged-once deferral below.
      if (enforce && liveDistribution.isEmpty() && currentEpoch != snapshotEpoch) {
        // The epoch tick above already ran — unwind it, as for every refused header
        // (BEAN-AR-20260818-09), so the wiring failure cannot also leave η ahead of the chain.
        long headerEpoch = currentEpoch;
        unwindEnforceRefusal(
            preTickNonces, preTickEpoch, preCheckMaxProtocolMajor, issuerHex, preCheckOcertCounter);
        String message =
            "[hdrmon] enforce posture requires the live per-epoch stake distribution"
                + " (HeaderMonitor.setLiveDistribution) to check the leadership-σ threshold past"
                + " the snapshot epoch "
                + snapshotEpoch
                + " (header at slot "
                + slot
                + ", epoch "
                + headerEpoch
                + "), but none is wired — refusing to continue rather than silently verifying"
                + " ocert/KES/VRF only and never rejecting a non-leader (N-MED-05, A-HIGH-14)";
        LOG.log(System.Logger.Level.ERROR, message);
        throw new IllegalStateException(message);
      }
      // Genuinely deferred only when no live distribution is wired; with the tracker live, an
      // issuer absent from a settled distribution is refused below (C6, C26).
      if (currentEpoch != snapshotEpoch
          && liveDistribution.isEmpty()
          && !loggedDeferredLeadership) {
        loggedDeferredLeadership = true;
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "[hdrmon] past the snapshot epoch %d (now %d): verifying ocert/KES/VRF with the"
                    + " evolved nonce; leadership threshold deferred until the per-epoch stake"
                    + " distribution is maintained",
                snapshotEpoch, currentEpoch));
      }
      ok =
          headerCheck.verify(
              raw,
              epochNonce,
              // No stake is known on this path, and none is judged: the leader value is not asked.
              Ratio.ZERO,
              activeSlotCoeff,
              slotsPerKesPeriod,
              maxKesEvolutions,
              // With no distribution to judge against the leader threshold stays deferred, and an
              // absent issuer is not a leader-value question (below).
              false,
              // #202, Z-LEADOFF: when leadership is deferred (e.g. past the snapshot epoch or
              // beyond the live distribution's horizon), do NOT fall back to the boot-epoch
              // stakeByPoolId map — that map holds the boot epoch's VRF hash and false-rejects any
              // pool that rotated its VRF key since.
              null,
              // C6, C26: an issuer absent from a distribution in force is refused by the lookup
              // (VRFKeyUnknown, TPraos/Rules/Overlay.hs:203-206 at a8202cd7f3), so sound proofs do
              // not admit it. It is not judged as a stake of zero: the leader value refuses that
              // only below f = 1 and succeeds at f = 1 without reading the stake
              // (checkLeaderNatValue, TPraos/BlockHeader.hs:381-388).
              issuerAbsent);
      if (issuerAbsent) {
        leadershipChecked++;
      }
    }
    checked++;
    // Names how leadership was judged, so a refused absent issuer is not read as a failed proof.
    String judged =
        stake != null && leadershipApplicable
            ? "leadership checked"
            : issuerAbsent
                ? "issuer absent from the stake distribution in force, VRFKeyUnknown"
                : "crypto-only";
    if (!ok) {
      divergences++;
      flagDivergentHeader(header);
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[hdrmon] DIVERGENCE: header at slot %d (epoch %d, %s) failed Praos header validation"
                  + " that the network accepted — investigate before enforce mode",
              slot, currentEpoch, judged));
      if (enforce) {
        // BEAN-AR-20260818-09: this header is refused and never folded — unwind the epoch tick
        // before leaving, so a rejected header cannot leave η permanently ahead of the chain. The
        // message keeps the epoch the verdict was COMPUTED at, which is the one worth reporting.
        long verdictEpoch = currentEpoch;
        unwindEnforceRefusal(
            preTickNonces, preTickEpoch, preCheckMaxProtocolMajor, issuerHex, preCheckOcertCounter);
        throw new HeaderValidationException(
            slot,
            raw,
            "Praos header validation failed (epoch " + verdictEpoch + ", " + judged + ")");
      }
    }

    // Evolve: fold this header's VRF output into the evolving/candidate nonce and record the
    // last-applied-block nonce. The lab nonce is the header's PREV-HASH (the parent's hash) cast
    // directly to a nonce — ouroboros-consensus `reupdateChainDepState`:
    // `praosStateLabNonce = prevHashToNonce(hvPrevHash b)`, where `hashHeaderToNonce` is
    // `castHash` of the existing hash (NOT a re-hash, and NOT this header's own hash); the genesis
    // successor's null prev_hash → the neutral nonce. (Using this header's own hash here was a
    // one-block-off bug that corrupted `lastEpochBlock` and so every epoch nonce computed from it —
    // it surfaced as crypto-only header divergences from the first epoch after the snapshot whose
    // nonce bean computes itself.) The candidate freezes a randomness-stabilisation window before
    // the next epoch's first slot (PraosNonces.applyBlock).
    Nonce labNonce = prevHash == null ? Nonce.NEUTRAL : new Nonce(prevHash);
    nonces =
        nonces.applyBlock(
            vrfOutput,
            labNonce,
            slot,
            epochs.firstSlotOf(currentEpoch + 1),
            randomnessStabilisationWindow);
    lastFoldedSlot = slot;
    publish();
    leiosPredecessor = leios.next(); // LF4: this header is the next one's predecessor
    recordCheckpoint(header);
    maybeVerifyNonces(slot);
    // Monitor posture controls whether a live follow throws; it must never change the verdict a
    // speculative branch receives. In particular, a valid crypto proof cannot mask a skipped or
    // replayed opcert counter while SinglePeerValidationWindow is deciding whether to adopt.
    // HDR27-1: an oversize header fails the verdict even when every other check passes.
    return ok && opcertValid && headerSizeValid && !leios.refused();
  }

  /**
   * CON19-2: restore the pre-check validation state when a header is refused in enforce mode. The
   * refused header is never folded, so besides the epoch tick (BEAN-AR-20260818-09) the CONS-10
   * protocol-major observation and the CONS-5 opcert-counter advance — both of which run ahead of
   * the post-tick enforce refusals — must also be undone: otherwise a refused header permanently
   * advances the issuer's counter (a later honest header at the old counter reads as a replay) and
   * the chain's seen major. A newly-seen issuer leaves no entry behind (remove when previously
   * null).
   */
  private void unwindEnforceRefusal(
      PraosNonces preTickNonces,
      long preTickEpoch,
      long preCheckMaxProtocolMajor,
      String issuerHex,
      Long preCheckOcertCounter) {
    nonces = preTickNonces;
    currentEpoch = preTickEpoch;
    publish();
    maxProtocolMajor = preCheckMaxProtocolMajor;
    if (preCheckOcertCounter == null) {
      ocertCounters.remove(issuerHex);
    } else {
      ocertCounters.put(issuerHex, preCheckOcertCounter);
    }
    cachedOcertSnapshot = null; // the unwind rewrote the mapping — recapture on next capture
  }

  /**
   * PERF-DS-R2-01: record an issuer's counter, invalidating the cached snapshot only when the
   * mapping actually changes (a same-value re-put keeps the previously captured instance, so
   * repeated headers from one issuer cost no copy).
   */
  private void putOcertCounter(String issuerHex, long counter) {
    Long prev = ocertCounters.put(issuerHex, counter);
    if (!Objects.equals(prev, counter)) {
      cachedOcertSnapshot = null;
    }
  }

  /**
   * Validate {@code headers} from the exact canonical state at {@code anchor}, without changing the
   * live nonce/op-cert state. Empty means the anchor has fallen outside the bounded history or one
   * candidate header failed validation.
   */
  synchronized Optional<Candidate> validateCandidate(
      LedgerPoint anchor, List<BlockHeader> headers) {
    Checkpoint base = null;
    for (Checkpoint checkpoint : history) {
      if (checkpoint.point().equals(anchor)) {
        base = checkpoint;
        break;
      }
    }
    if (base == null) {
      return Optional.empty();
    }
    HeaderMonitor fork = new HeaderMonitor(this, base.state());
    for (BlockHeader header : headers) {
      if (!fork.check(header)) {
        return Optional.empty();
      }
    }
    return Optional.of(
        new Candidate(anchor, fork.validationState(), new ArrayList<>(fork.history)));
  }

  synchronized boolean hasCheckpoint(LedgerPoint point) {
    return history.stream().anyMatch(checkpoint -> checkpoint.point().equals(point));
  }

  /**
   * S3 (fold-l0 M3): the header state folded at exactly {@code point}, for the tracker's
   * point-keyed {@code LedgerView.header()} lookup. Read-only: it builds the public value from the
   * retained checkpoint and never touches the live state (unlike {@link #rollbackTo}, which rewinds
   * it). Empty when the point is not retained: evicted history, or a monitor that was never fed —
   * as on {@code --peers} in L0, where the live monitor sees no headers.
   *
   * <p>Thread-safety: this takes the monitor, as do the replay fold and the rewind. The live {@code
   * check} path folds without it (its own, single-threaded discipline), so S4 must synchronize
   * production folds before moving single-peer readers onto the adapter — otherwise a follow-thread
   * fold can race this iteration.
   */
  synchronized Optional<HeaderState> headerStateAt(LedgerPoint point) {
    if (point == null) {
      return Optional.empty();
    }
    for (Checkpoint checkpoint : history) {
      if (checkpoint.point().equals(point)) {
        ValidationState s = checkpoint.state();
        return Optional.of(
            new HeaderState(
                s.nonces(),
                s.currentEpoch(),
                s.lastFoldedSlot(),
                point.hash(),
                Map.copyOf(s.ocertCounters()),
                s.maxProtocolMajor(),
                s.leiosPredecessor()));
      }
    }
    return Optional.empty();
  }

  /**
   * Whether the live header state can be rewound to {@code point} — either nothing was folded above
   * it (an at-or-ahead target is a no-op rewind) or its exact post-header checkpoint is still
   * retained. The {@code RollBackward} guard's pre-mutation check: it must agree with {@link
   * #rollbackTo} without mutating, so a point the monitor cannot rewind fails closed before the
   * chain store or the ledger is touched.
   */
  synchronized boolean canRollbackTo(LedgerPoint point) {
    return lastFoldedSlot <= point.slot() || hasCheckpoint(point);
  }

  /** Publish a previously validated candidate only after the chain/sinks successfully switch. */
  synchronized void commitCandidate(Candidate candidate) {
    while (!history.isEmpty() && history.peekLast().point().slot() > candidate.anchor().slot()) {
      history.removeLast();
    }
    restoreValidationState(candidate.state());
    for (Checkpoint checkpoint : candidate.checkpoints()) {
      history.addLast(checkpoint);
    }
    trimHistory();
  }

  /**
   * A-HIGH-05: rewind the LIVE header state to {@code point} — the header-path counterpart of the
   * ChainDb/ledger rollback a {@code RollBackward} performs. Without it the forward-only {@code
   * lastFoldedSlot} guard in {@link #check} (there to absorb a re-delivered block) silently skipped
   * every replacement-branch header at or below the rolled-off tip, while the rolled-off blocks'
   * VRF contributions stayed in {@code nonces} — so the evolving/candidate nonce tracked a chain
   * bean no longer had and {@link #liveEpochNonce()} fed the producer a wrong η (the #198 class,
   * previously closed only for {@link PeerHeaderValidator}).
   *
   * <p>Rewinds to the state the monitor held immediately after folding {@code point} itself (the
   * rollback point stays on the chain), using the same bounded per-header {@code history} that
   * {@link #validateCandidate} anchors on and {@link #commitCandidate} truncates — never a
   * re-derivation.
   *
   * <p>Returns {@code false} — changing nothing — when the exact state at {@code point} is no
   * longer retained (a rollback deeper than the retained history, which honest Praos never
   * requires: the history spans {@code randomnessStabilisationWindow/80 = k} headers, the same
   * bound the chain store's volatile window keeps). The caller must then fail closed rather than
   * fold on. A rollback to at-or-above the last folded slot is a no-op {@code true}: nothing was
   * folded above it, so there is no header state to undo (the ordinary cursor-positioning
   * RollBackward).
   */
  synchronized boolean rollbackTo(LedgerPoint point) {
    if (lastFoldedSlot <= point.slot()) {
      return true; // nothing folded above the target — no header state to undo
    }
    Checkpoint target = null;
    for (Checkpoint checkpoint : history) {
      if (checkpoint.point().equals(point)) {
        target = checkpoint;
        break;
      }
    }
    if (target == null) {
      return false; // deeper than the retained history — the caller must fail closed
    }
    while (!history.isEmpty() && history.peekLast().point().slot() > point.slot()) {
      history.removeLast();
    }
    restoreValidationState(target.state());
    return true;
  }

  synchronized LiveSnapshot snapshotLiveState() {
    return new LiveSnapshot(validationState(), new ArrayList<>(history));
  }

  synchronized void restoreLiveState(LiveSnapshot snapshot) {
    restoreValidationState(snapshot.state());
    history.clear();
    history.addAll(snapshot.checkpoints());
  }

  /**
   * PERF-ALLOC-R3-01: O(1) single-header snapshot for {@link NodeFollower#checkHeaderThenAdopt}. A
   * header check appends at most one checkpoint (and trims at most one), so saving the live
   * endpoints is enough to undo it — no full-history copy. {@code prevLast}/{@code evictedFirst}
   * are the deque ends before the check ({@code null} when the history was empty).
   */
  record SingleHeaderSnapshot(
      ValidationState state, Checkpoint prevLast, Checkpoint evictedFirst) {}

  synchronized SingleHeaderSnapshot snapshotSingleHeader() {
    return new SingleHeaderSnapshot(validationState(), history.peekLast(), history.peekFirst());
  }

  synchronized void restoreSingleHeader(SingleHeaderSnapshot snap) {
    restoreValidationState(snap.state());
    if (!history.isEmpty() && !Objects.equals(history.peekLast(), snap.prevLast())) {
      history.removeLast();
    }
    if (snap.evictedFirst() != null && !Objects.equals(history.peekFirst(), snap.evictedFirst())) {
      history.addFirst(snap.evictedFirst());
    }
  }

  long epochOfSlot(long slot) {
    return epochs.epochOf(slot);
  }

  private ValidationState validationState() {
    if (cachedOcertSnapshot == null) {
      cachedOcertSnapshot = Map.copyOf(ocertCounters);
    }
    return new ValidationState(
        nonces,
        currentEpoch,
        lastFoldedSlot,
        cachedOcertSnapshot,
        maxProtocolMajor,
        leiosPredecessor);
  }

  private void restoreValidationState(ValidationState state) {
    nonces = state.nonces();
    currentEpoch = state.currentEpoch();
    lastFoldedSlot = state.lastFoldedSlot();
    publish();
    ocertCounters.clear();
    ocertCounters.putAll(state.ocertCounters());
    // The restored state's map is immutable (built by validationState), so it doubles as the
    // cache until the next real advance.
    cachedOcertSnapshot = state.ocertCounters();
    maxProtocolMajor = state.maxProtocolMajor();
    leiosPredecessor = state.leiosPredecessor();
  }

  private void recordCheckpoint(BlockHeader header) {
    history.addLast(
        new Checkpoint(new LedgerPoint(header.slot(), header.headerHash()), validationState()));
    trimHistory();
  }

  /**
   * The header hash folded at exactly {@code slot}, or {@code null} when the retained history no
   * longer covers it (or no block of ours sits at that slot) — the DEF-3 comparison source for the
   * idempotency guard in {@link #check}. Walks newest→oldest and stops once past the slot: the
   * checkpoints are appended in fold order, so their slots decrease along the descent.
   */
  private byte[] foldedHeaderHashAt(long slot) {
    var descending = history.descendingIterator();
    while (descending.hasNext()) {
      Checkpoint checkpoint = descending.next();
      if (checkpoint.point().slot() == slot) {
        return checkpoint.point().hash();
      }
      if (checkpoint.point().slot() < slot) {
        return null; // slot-ordered — nothing at this slot is retained
      }
    }
    return null;
  }

  private void trimHistory() {
    while (history.size() > maxHistory + 1) {
      history.removeFirst();
    }
  }

  /**
   * Gated diagnostic (off unless the two {@code -D}s are set): once the followed chain reaches the
   * reference snapshot's exact slot, compare the live evolved nonces — after this block's {@link
   * PraosNonces#applyBlock} — to that node-derived snapshot's stored nonces. A clean MATCH on every
   * field proves bean's per-block η evolution agrees with the network over the followed range (the
   * "oracle compare" for G1). Exact-slot only: the reference snapshot's point is a real block, so a
   * mismatch from applying a different number of blocks cannot masquerade as a nonce divergence.
   */
  private void maybeVerifyNonces(long slot) {
    if (nonceVerified || nonceVerifyStateFile == null || slot != nonceVerifySlot) {
      return;
    }
    nonceVerified = true;
    try {
      PraosNonces expected =
          SnapshotLoader.loadNonces(Files.readAllBytes(Path.of(nonceVerifyStateFile)));
      PraosNonces got = nonces;
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "[hdrmon] NONCE-VERIFY at slot %d vs %s (per-block η evolution vs the node):",
              slot, nonceVerifyStateFile));
      cmpNonce("epoch", expected.epoch(), got.epoch());
      cmpNonce("evolving", expected.evolving(), got.evolving());
      cmpNonce("candidate", expected.candidate(), got.candidate());
      cmpNonce("lab", expected.lab(), got.lab());
      cmpNonce("lastEpochBlock", expected.lastEpochBlock(), got.lastEpochBlock());
    } catch (Exception e) {
      LOG.log(System.Logger.Level.WARNING, "[hdrmon] nonce-verify failed: " + e);
    }
  }

  private static void cmpNonce(String name, Nonce expected, Nonce got) {
    boolean match = Arrays.equals(expected.value(), got.value());
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "  %-15s %-8s expected=%s got=%s",
            name,
            match ? "MATCH" : "MISMATCH",
            HexFormat.of().formatHex(expected.value()),
            HexFormat.of().formatHex(got.value())));
  }

  /** The maintained Praos nonces (epoch/evolving/candidate/lab/lastEpochBlock) — for tests. */
  PraosNonces nonces() {
    return nonces;
  }

  /** Headers verified so far (with or without leadership) — for tests / soak reporting. */
  public long checkedCount() {
    return checked;
  }

  /**
   * Of those, how many got a leadership verdict: the leader-stake threshold against the issuer's
   * own σ, or the refusal of an issuer that is absent from the distribution in force ({@code
   * VRFKeyUnknown}).
   */
  public long leadershipCheckedCount() {
    return leadershipChecked;
  }

  /** Header-validation divergences logged so far (should be zero on a healthy chain). */
  public long divergenceCount() {
    return divergences;
  }

  /**
   * Whether the block with this header hash FAILED bean's Praos header validation (G3
   * enforce-prep). A block producer consults this before forging, to avoid building on a tip bean
   * considers illegitimately produced. A hash this monitor never checked — e.g. bean's own forged
   * block, or a block from before the monitor started — is not divergent (returns {@code false}).
   * Thread-safe.
   */
  public boolean headerDiverged(byte[] blockHash) {
    return divergentHeaderHashes.contains(HexFormat.of().formatHex(blockHash));
  }

  /**
   * Record a header bean's validation rejected — by its identity hash ({@code
   * BlockHeader.headerHash} == the ChainDb tip hash) — so a block producer's {@link
   * #headerDiverged} check refuses to build on it (G3 enforce-prep). Called for every class of
   * divergence (Praos crypto/leadership, opcert counter, future protocol version), so the
   * producer's view is consistent regardless of WHY the header is bad. Bounded: a healthy chain
   * records none.
   */
  private void flagDivergentHeader(BlockHeader header) {
    if (divergentHeaderHashes.size() < MAX_TRACKED_DIVERGENT_HEADERS) {
      divergentHeaderHashes.add(HexFormat.of().formatHex(header.headerHash()));
    }
  }

  /** The epoch the monitor's maintained nonce is currently at (for tests). */
  public long currentEpoch() {
    return currentEpoch;
  }

  /**
   * Whether a header at {@code slot} passes the shared plausibility bound against the last folded
   * slot ({@link HeaderSlotBound#plausible}). The single-peer follow asks this BEFORE adopting the
   * block: {@link #check} answers an implausible slot with a bare {@code false} that the follow
   * discards, so a block the monitor skipped would still be adopted with η not evolved (the
   * implausible-slot follow-up to BEAN-AR-20260818-01).
   */
  public boolean slotPlausible(long slot) {
    return HeaderSlotBound.plausible(slot, lastFoldedSlot, lastFoldedSlot >= 0);
  }

  /**
   * Count a header the follow refused before adoption for an implausible slot (the single-peer
   * path, {@link NodeFollower#checkHeaderThenAdopt}), so it shows in {@link #implausibleSlots} like
   * the ones {@link #check} skips. Same writer discipline as that counter.
   */
  void noteImplausibleSlot() {
    implausibleSlots++;
  }

  /**
   * How many headers were refused unexamined for an implausible slot (BEAN-AR-20260818-01). Not a
   * divergence count: the network rejects these too. Non-zero means a peer is feeding us headers no
   * conforming node could produce.
   */
  public long implausibleSlots() {
    return implausibleSlots;
  }

  /**
   * How many headers arrived at an already-folded slot with a DIFFERENT hash and no intervening
   * rollback (DEF-3; see {@link #check}). Zero on a healthy follow: a re-delivered block is
   * hash-identical, and a replacement branch arrives behind a RollBackward. Non-zero means
   * same-slot equivocation or a follow-loop invariant breach.
   */
  public long sameSlotConflictCount() {
    return sameSlotConflicts;
  }

  /**
   * The live epoch nonce η for the monitor's current epoch — the network-matching η (G1a-verified
   * byte-identical to a stock node's protocol-state), maintained across boundaries by the follow.
   * Thread-safe ({@code nonces} is volatile + immutable): a block producer reads this to forge with
   * the chain's η rather than a self-evolved one. Pair with {@link #currentEpoch()} to confirm the
   * follow is at the slot's epoch before forging (it lags the tip by seconds at a boundary).
   */
  public byte[] liveEpochNonce() {
    return nonces.epoch().value();
  }

  /**
   * The projected η of the epoch <em>after</em> {@link #currentEpoch()} — {@code candidate ⭒
   * lastEpochBlock} ({@link PraosNonces#nextEpochNonce()}). Final only once the chain passes the
   * next epoch's randomness-stabilisation window (the candidate freezes there); before that it
   * still tracks the evolving candidate. The leadership-schedule emitter gates the next-epoch
   * schedule on that freeze, so a not-yet-frozen value here is never published. Pairs {@link
   * #liveEpochNonce()} for the {@link HeaderMonitorEpochNonceView}.
   */
  public byte[] nextEpochNonce() {
    return nonces.nextEpochNonce().value();
  }

  /**
   * Whether {@link #nextEpochNonce()} is final: the candidate froze once a header with {@code slot
   * + randomnessStabilisationWindow >= firstSlotOf(currentEpoch + 1)} was folded ({@code
   * PraosNonces.applyContribution}). Before that the value still moves with every block and is not
   * an η (the #201 rule {@link LiveEpochNonce} applies via its published triple).
   */
  public boolean nextEpochNonceFrozen() {
    long folded = lastFoldedSlot;
    return folded >= 0
        && folded + randomnessStabilisationWindow >= epochs.firstSlotOf(currentEpoch + 1);
  }

  /**
   * ZD56: η and its epoch from ONE consistent snapshot. A lock-free reader that called {@link
   * #currentEpoch}, {@link #nextEpochNonceFrozen} and {@link #nextEpochNonce} separately could
   * straddle a boundary tick and serve the next epoch's η as the current one's.
   */
  public EpochSnapshot epochSnapshot() {
    Published p = published;
    long folded = p.lastFoldedSlot();
    return new EpochSnapshot(
        p.epoch(),
        p.nonces().epoch().value(),
        p.nonces().nextEpochNonce().value(),
        folded >= 0 && folded + randomnessStabilisationWindow >= epochs.firstSlotOf(p.epoch() + 1));
  }

  /** The epoch, its η, the next epoch's projected η and whether that is frozen — one instant. */
  public record EpochSnapshot(long epoch, byte[] live, byte[] next, boolean nextFrozen) {
    /**
     * η for {@code wanted}: the current epoch's, or the immediate next epoch's once frozen, else
     * null (the same rule as {@code LiveEpochNonce.forEpoch}).
     */
    public byte[] forEpoch(long wanted) {
      if (epoch == wanted) {
        return live;
      }
      return wanted == epoch + 1 && nextFrozen ? next : null;
    }
  }

  /** Headers whose operational-cert counter was checked against a known baseline (CONS-5). */
  public long ocertCheckedCount() {
    return ocertChecked;
  }

  /** Operational-cert counter-rule violations logged so far (CONS-5; zero on a healthy chain). */
  public long ocertViolationCount() {
    return ocertViolations;
  }

  /**
   * Headers that failed an rc-2026w41 Leios header check so far (LF4; zero on a healthy chain, and
   * always zero outside rc-2026w41).
   */
  public long leiosHeaderViolationCount() {
    return leiosHeaderViolations;
  }

  /**
   * Cross-epoch certificates observed while {@code LEIOS_CERT_CROSS_EPOCH} is count-only (D2). Zero
   * on a chain that never certifies across an epoch, and zero while W42 is unarmed. The enforcing
   * property does not increment this; those headers are {@link #leiosHeaderViolationCount()}.
   */
  public long leiosCertCrossEpochCount() {
    return leiosCertCrossEpochCount;
  }

  /** The highest protocol major version seen on the followed chain (CONS-10; -1 before any). */
  public long maxProtocolMajorSeen() {
    return maxProtocolMajor;
  }

  /**
   * Headers whose protocol major exceeded bean's supported max (CONS-10; zero on a healthy chain —
   * nonzero means bean is too old to validate the chain and must be upgraded).
   */
  public long futureProtocolVersionCount() {
    return futureProtocolVersions;
  }

  /**
   * Headers that extended a ledger whose ENACTED protocol major exceeds bean's supported max
   * (K-OBSOLETE, upstream's {@code ObsoleteNode}). Zero unless bean is too old for the chain.
   */
  public long obsoleteNodeCount() {
    return obsoleteNodeHeaders;
  }
}
