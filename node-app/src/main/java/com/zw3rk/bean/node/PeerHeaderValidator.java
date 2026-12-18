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
import com.zw3rk.bean.consensus.FixedPoint;
import com.zw3rk.bean.consensus.HeaderSlotBound;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.consensus.VrfKeyBinding;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongFunction;

/**
 * A <b>per-candidate, rollback-able, enforce-mode</b> Praos header validator — the verifier each
 * peer's {@link CandidateFragment} uses so bean's multi-peer fork choice ({@link
 * MultiPeerFollower}) only ever compares <em>validated</em> chains. It is the multi-peer
 * counterpart of {@link HeaderMonitor}, with three deliberate differences:
 *
 * <ul>
 *   <li><b>Enforce, not monitor.</b> {@link #verify} returns {@code false} on any failed check (the
 *       fragment rejects the header and the peer is flagged), rather than logging and continuing —
 *       a candidate must be trustworthy before it can win selection.
 *   <li><b>Per-candidate state.</b> Each peer owns its own validator, so its Praos nonce evolves
 *       along <em>that peer's</em> chain. Sharing one {@code HeaderMonitor} across divergent
 *       candidates would corrupt its nonce/opcert state — the exact reason {@code HeaderMonitor}
 *       cannot be the per-peer verifier as-is.
 *   <li><b>Rollback.</b> A peer's RollBackward truncates its fragment <em>and</em> rewinds this
 *       validator's nonce/epoch/opcert state to the same point ({@link #rollbackTo}), via a bounded
 *       undo-log — so a peer that forks does not leave the validator's nonce mis-evolved.
 * </ul>
 *
 * <p>Validation reproduces {@code HeaderMonitor}'s checks against the live-verified Praos rules:
 * the operational-cert / KES-signature / VRF-certificate crypto chain with the evolved epoch nonce
 * (always), the opcert-counter rule {@code m ≤ n ≤ m+1} (CONS-5), and, only where a per-epoch stake
 * distribution is in force and settled, the two stake-dependent rules: the issuer has an entry in
 * it (upstream's {@code VRFKeyUnknown}, a check of its own) and its leader value is below its stake
 * threshold. The crypto step is injected ({@link HeaderCrypto}) so the nonce/epoch/opcert/rollback
 * machinery is unit-testable without forging real KES/VRF signatures; production wires {@link
 * HeaderValidator#verify} via {@link #forSnapshot}.
 *
 * <p>A fresh validator is seeded at the snapshot's nonce/epoch/opcert state; {@link
 * #fastForwardThrough} evolves it through already-trusted on-chain headers (snapshot → the peer's
 * intersection) without re-validating, so it is current at the fragment's anchor before validating
 * the candidate suffix. Not thread-safe by sharing: each peer's validator lives on that peer's
 * thread; the follower coordinates its rollback with the fragment under the selection monitor.
 */
public final class PeerHeaderValidator implements CandidateFragment.HeaderVerifier {

  /** The injected crypto chain: ocert + KES + VRF cert, with the leader threshold when asked. */
  @FunctionalInterface
  public interface HeaderCrypto {
    /**
     * @param registeredVrfKeyHash the issuer's on-chain VRF key hash when the issuer was found in
     *     the distribution in force, else {@code null} — see {@code HeaderValidator.verify}'s #202
     *     binding.
     */
    boolean verify(
        byte[] rawConwayHeader,
        byte[] epochNonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash);

    /**
     * As {@link #verify(byte[], byte[], Ratio, boolean, byte[])}, told what the validator's own
     * lookup found: {@code issuerAbsent} is true when the validator refuses this header because a
     * stake distribution is in force and settled for its epoch and the issuer has no entry in it
     * (upstream's {@code VRFKeyUnknown}, defect C26). The production chain hands the flag to {@code
     * HeaderValidator.verify}, which refuses before the VRF proof and the leader value, so neither
     * is consulted for an absent issuer.
     *
     * <p>The default drops the flag. That is safe: {@link PeerHeaderValidator#verify} makes this
     * refusal itself and never leaves it to what a chain answers.
     */
    default boolean verify(
        byte[] rawConwayHeader,
        byte[] epochNonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash,
        boolean issuerAbsent) {
      return verify(rawConwayHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash);
    }

    /**
     * As {@link #verify(byte[], byte[], Ratio, boolean, byte[], boolean)}, with the header the
     * validator already decoded under the Leios rules: a production chain runs the cryptographic
     * chain on {@code decodedHeader} when non-{@code null} instead of decoding {@code
     * rawConwayHeader} again, and decodes as before when {@code null}. Mock and spy chains keep
     * their behaviour through this default, which drops the decoded header and delegates to the
     * six-argument form.
     */
    default boolean verify(
        PraosHeaderCodec.Header decodedHeader,
        byte[] rawConwayHeader,
        byte[] epochNonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash,
        boolean issuerAbsent) {
      return verify(
          rawConwayHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash, issuerAbsent);
    }
  }

  /**
   * The production {@link HeaderCrypto}: {@link HeaderValidator#verify} with the genesis Praos
   * constants and the operator's VRF-key binding posture.
   */
  private record ValidatorCrypto(
      Ratio activeSlotCoeff,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      VrfKeyBinding vrfKeyBinding)
      implements HeaderCrypto {

    @Override
    public boolean verify(
        byte[] rawHeader,
        byte[] epochNonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      return verify(rawHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash, false);
    }

    @Override
    public boolean verify(
        byte[] rawHeader,
        byte[] epochNonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash,
        boolean issuerAbsent) {
      return HeaderValidator.verify(
          rawHeader,
          epochNonce,
          sigma,
          activeSlotCoeff,
          slotsPerKesPeriod,
          maxKesEvolutions,
          checkLeadership,
          registeredVrfKeyHash,
          vrfKeyBinding,
          issuerAbsent);
    }

    @Override
    public boolean verify(
        PraosHeaderCodec.Header decodedHeader,
        byte[] rawHeader,
        byte[] epochNonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash,
        boolean issuerAbsent) {
      if (decodedHeader != null) {
        return HeaderValidator.verify(
            decodedHeader,
            epochNonce,
            sigma,
            activeSlotCoeff,
            slotsPerKesPeriod,
            maxKesEvolutions,
            checkLeadership,
            registeredVrfKeyHash,
            vrfKeyBinding,
            issuerAbsent);
      }
      return HeaderValidator.verify(
          rawHeader,
          epochNonce,
          sigma,
          activeSlotCoeff,
          slotsPerKesPeriod,
          maxKesEvolutions,
          checkLeadership,
          registeredVrfKeyHash,
          vrfKeyBinding,
          issuerAbsent);
    }
  }

  /** One admitted header's undo record: the pre-apply state to restore on rollback. */
  private record Step(
      long slot,
      PraosNonces prevNonces,
      long prevEpoch,
      String issuerHex,
      boolean hadPrevCounter,
      long prevCounter,
      HeaderValidator.LeiosPredecessor prevLeios) {}

  private static final System.Logger LOG = System.getLogger(PeerHeaderValidator.class.getName());

  private static final HexFormat HEX = HexFormat.of();

  /**
   * #149 diagnostic: with {@code -Dcardano.bean.header.diag=true}, name the failing check
   * (opcert-counter vs the injected crypto chain) and the σ/η/counter inputs on a reject — so a
   * false-reject of a canonical block (which bans every peer and wedges the multi-peer follow) is
   * attributable. Pairs with {@code HeaderValidator}'s sub-check log. Off by default.
   */
  private static final boolean DIAG = Boolean.getBoolean("cardano.bean.header.diag");

  /**
   * #156 Gate 2 (lode/plan/leadership-enforcement-flip.md): the peer-header leader-stake
   * threshold's rollout mode — the third state between the old binary kill-switch's enforce/off,
   * mirroring {@code ForgeSyncGate.PartitionVetoMode}'s {@code off|monitor|enforce}.
   *
   * <ul>
   *   <li><b>OFF</b> — never compute the threshold (the σ-independent ocert/KES/VRF chain still
   *       verifies). The live mainnet and preprod producers run this today via the legacy {@code
   *       -Dcardano.bean.peer.leadership.off=true} alias, because the σ pipeline computed a wrong,
   *       non-deterministic stake total (the #156 self-frozen-mark drift) that only false-rejected
   *       canonical blocks and wedged the follow.
   *   <li><b>MONITOR</b> — compute the threshold exactly as ENFORCE would (bit-identical, via the
   *       same {@link HeaderCrypto#verify}), LOG a would-be reject with the detail needed to
   *       diagnose it (slot, issuer, σ, leader value, threshold, verdict), but ADMIT the header
   *       regardless — the ocert/KES/VRF chain (steps 1–3) still gates admission unconditionally.
   *       Gate 2's evidence-gathering mode: run on preprod, then mainnet, before ever enforcing.
   *   <li><b>ENFORCE</b> — a failed threshold rejects the header. The pre-#156 / compiled default,
   *       unchanged by this rollout.
   * </ul>
   *
   * <p>The mode governs both stake-dependent rules alike: the threshold, and the refusal of an
   * issuer that has no entry in a distribution in force and settled (upstream's {@code
   * VRFKeyUnknown}; A2 made it a verdict, C26 a check of its own). ENFORCE refuses such a header,
   * MONITOR reports it as a would-be reject and admits it, OFF does neither.
   */
  public enum LeadershipMode {
    OFF,
    MONITOR,
    ENFORCE;

    /**
     * Parse {@code -Dcardano.bean.peer.leadership}: {@code off|monitor|enforce} (plus the legacy
     * boolean grammar {@code true→ENFORCE} / {@code false→OFF}), with {@code legacyOff} — {@code
     * -Dcardano.bean.peer.leadership.off=true} — checked <b>first</b> so it keeps overriding
     * exactly as it always has, regardless of the new property: a deploy that only ever sets the
     * legacy flag (today's live mainnet/preprod config) must not change behaviour, and one that
     * sets both while transitioning stays OFF (the safe/inert reading) until the legacy flag is
     * actually dropped. Unset / blank / unrecognised new-property value ⇒ {@link #ENFORCE} — the
     * compiled default both flags already encode today.
     */
    public static LeadershipMode parse(String raw, boolean legacyOff) {
      if (legacyOff) {
        return OFF;
      }
      if (raw == null || raw.isBlank()) {
        return ENFORCE;
      }
      return switch (raw.trim().toLowerCase(Locale.ROOT)) {
        case "off", "false" -> OFF;
        case "monitor" -> MONITOR;
        case "enforce", "true" -> ENFORCE;
        default -> ENFORCE;
      };
    }
  }

  /**
   * The process-wide default {@link LeadershipMode}, resolved once at class load from the two
   * system properties — the production posture, and the default every constructor that does not
   * take an explicit mode falls back to (so today's deployed {@code -D} flags keep behaving exactly
   * as they do now; see {@link LeadershipMode#parse}).
   */
  private static final LeadershipMode LEADERSHIP_MODE =
      LeadershipMode.parse(
          System.getProperty("cardano.bean.peer.leadership"),
          Boolean.getBoolean("cardano.bean.peer.leadership.off"));

  /** The process-wide default leadership mode, for the boot banner. */
  static LeadershipMode defaultLeadershipMode() {
    return LEADERSHIP_MODE;
  }

  private final long snapshotEpoch;
  private final Map<String, PoolDistribution.PoolStake> stakeByPoolId;
  private final EpochSchedule epochs;
  private final long randomnessStabilisationWindow;
  private final HeaderCrypto crypto;
  private final int maxHistory;

  /** This validator's {@link LeadershipMode} — see {@link #LEADERSHIP_MODE} for the default. */
  private final LeadershipMode leadershipMode;

  /**
   * The active-slot coefficient {@code f}, needed only to render the Gate 2 MONITOR would-be reject
   * log's threshold ({@link LeaderElection#leaderProbability}) — {@code crypto} already has its own
   * copy closed over for the actual verdict, so this is diagnostic-only and unused outside {@link
   * LeadershipMode#MONITOR}. {@code Ratio.ZERO} in constructors that don't supply it (never read
   * there, since they also default to a non-MONITOR mode).
   */
  private final Ratio activeSlotCoeff;

  /**
   * #156 Gate 2: how many would-be leadership rejects this validator has logged — the evidence
   * lode/plan/leadership-enforcement-flip.md's exit criterion reads (zero across ≥3 consecutive
   * epoch boundaries per network). Package-visible for tests; production observability is the log
   * line itself.
   */
  private final AtomicLong monitorWouldRejectCount = new AtomicLong();

  private PraosNonces nonces;
  private long currentEpoch;
  private final Map<String, Long> opcertCounters;
  private final Deque<Step> steps = new ArrayDeque<>();

  /**
   * The slot of the last header folded into {@link #nonces} — the per-slot idempotency guard,
   * mirroring {@link HeaderMonitor}. The multi-peer follow can re-deliver a header already folded
   * (catch-up→live overlap, batch re-fetch, a roll-forward over already-seen blocks); re-folding
   * would <b>double-count</b> its VRF contribution into the evolving/candidate nonce and corrupt
   * the next self-evolved epoch nonce η (the live G1 keystone class — the HeaderMonitor already
   * guards it). {@link #foldBlock} skips a header at or before this slot; {@link #rollbackTo}
   * rewinds it to the rollback point so the re-adopted fork tail folds again.
   * Follow-thread-confined.
   */
  private long lastFoldedSlot = Long.MIN_VALUE;

  /**
   * Whether the undo journal has ever dropped its oldest step (BEAN-AR-20260818-15). Once it has,
   * an unwind that empties the journal can no longer prove it reached the requested point.
   */
  private boolean trimmed;

  /**
   * The live per-epoch stake-pool distribution (the shared ledger-state tracker), preferred over
   * the static snapshot distribution past the snapshot epoch (G1b). Shared across peers'
   * validators: the leadership σ for epoch E is the set/mark snapshot frozen ~1 epoch earlier,
   * identical across the short (≤k) candidate forks the multi-peer follow compares, so the
   * adopted-chain tracker's per-epoch distribution is the correct σ for any peer's candidate header
   * in that epoch. Empty until wired (then leadership outside the snapshot epoch is deferred, the
   * prior behaviour).
   */
  private Optional<PoolDistributionSource> liveDistribution = Optional.empty();

  /** Wire the live per-epoch stake distribution (the ledger-state tracker). Call after seeding. */
  public void setLiveDistribution(PoolDistributionSource source) {
    this.liveDistribution = Optional.ofNullable(source);
  }

  /**
   * HC11: whether the seed's op-cert counter map is upstream's complete map at the seed point —
   * every issuer that ever produced a block on this chain has an entry. Upstream never un-learns a
   * counter and treats an issuer with no entry as {@code Just 0} when it is staked, {@code Nothing}
   * (NoCounterForKeyHashOCERT) when it is not (ouroboros-consensus 0ce94ef21
   * Protocol/Praos.hs:648-671). Both arms refuse a first counter above 1, whatever the stake
   * distribution says, so with a complete map a first-seen issuer is bounded to {@code n ∈ {0, 1}}.
   * Upstream runs this KES/counter check BEFORE the VRF check ({@code updateChainDepState},
   * Protocol/Praos.hs:489-492), so it refuses an unstaked issuer as NoCounterForKeyHashOCERT. bean
   * leaves issuer absence to the stake rule (C26: VRFKeyUnknown, refused where leadership is in
   * force, settled and enforced); the verdict is the same where bean judges it.
   *
   * <p>A seed is complete when its counters come from a Haskell snapshot's {@code PraosState} (or a
   * checkpoint folded forward from one over Praos headers). A from-genesis seed is not: {@link
   * #fastForwardThrough} and the settled checkpointers fold only Conway/Dijkstra headers, so on a
   * chain with a TPraos/Babbage history the issuers last seen there have no entry, and the {@code
   * {0, 1}} bound would refuse their honest counters. Off (the first-seen counter is recorded at
   * any value, as before) unless the boot declares the seed complete.
   */
  private boolean ocertBaselineComplete = false;

  /** HC11: declare the seed's op-cert counter map complete (see {@link #ocertBaselineComplete}). */
  void setOcertBaselineComplete(boolean complete) {
    this.ocertBaselineComplete = complete;
  }

  boolean ocertBaselineComplete() {
    return ocertBaselineComplete;
  }

  // K-OBSOLETE: the ENACTED protocol major of the ledger the candidate headers extend, or null
  // when this network serves no enacted pparams (then there is no accept-side ObsoleteNode check).
  private java.util.function.LongSupplier enactedProtocolMajor;
  private boolean loggedObsoleteNode;

  /**
   * Wire the ENACTED protocol major (the served pparams) for upstream's {@code ObsoleteNode}
   * envelope check (K-OBSOLETE; see {@link HeaderMonitor#obsoleteNode}). While it exceeds {@link
   * HeaderMonitor#supportedProtocolMajor()} every header is refused, as upstream refuses them, so
   * the follow holds at the last block bean can validate.
   */
  public void setEnactedProtocolMajor(java.util.function.LongSupplier source) {
    this.enactedProtocolMajor = source;
  }

  // HDR27-1: the max block-header size in force at a header's slot, for upstream's
  // HeaderSizeTooLarge envelope check (ehvHeaderSize <= ccMaxBHSize,
  // EnvelopeChecks.hs:74-91). Unwired (both null) means unknown — the check fails open, exactly as
  // before this fix. A boot that knows only one shape wires that one.
  private java.util.function.LongSupplier maxBlockHeaderSize;
  private java.util.function.LongUnaryOperator maxBlockHeaderSizeAt;

  /**
   * HDR27-1: wire the flat max block-header size (the snapshot's served pparams). A wired source
   * that fails or answers 0 means the bound is UNKNOWN, not zero: the check fails open (counted,
   * logged once), exactly like an unwired source. A known bound the header exceeds still refuses.
   */
  public void setMaxBlockHeaderSize(java.util.function.LongSupplier source) {
    this.maxBlockHeaderSize = source;
  }

  /** Headers admitted with an unknown header-size bound (never folded unjudged — see verify). */
  private final java.util.concurrent.atomic.AtomicLong headerSizeUnknownCount =
      new java.util.concurrent.atomic.AtomicLong();

  /** How many headers were admitted with an unknown header-size bound — the count the test asserts. */
  long headerSizeUnknownCount() {
    return headerSizeUnknownCount.get();
  }

  private boolean loggedHeaderSizeUnknown;

  /** Whether K-OBSOLETE and HDR27-1 both have a source (ZD58 wiring check). */
  boolean headerEnvelopeArmed() {
    return enactedProtocolMajor != null
        && (maxBlockHeaderSize != null || maxBlockHeaderSizeAt != null);
  }

  /**
   * HDR27-1: wire the per-slot max block-header size (the block validator's view, which follows
   * enactments per epoch). Takes precedence over {@link #setMaxBlockHeaderSize}.
   */
  public void setMaxBlockHeaderSizeAt(java.util.function.LongUnaryOperator source) {
    this.maxBlockHeaderSizeAt = source;
  }

  /**
   * HDR27-1: the header-size bound in force at {@code slot}; 0 when no source is wired, {@link
   * HeaderValidationSources#BOUND_UNAVAILABLE} when one is wired but cannot answer (CN49).
   */
  private long maxBlockHeaderSizeAt(long slot) {
    return HeaderValidationSources.strictMaxBlockHeaderSizeAt(
        slot, maxBlockHeaderSizeAt, maxBlockHeaderSize);
  }

  // LF4 (rc-2026w41, step 6): the Leios parameters in force per epoch, for the Leios header checks
  // (HeaderValidator.leiosHeaderChecks). Unwired (null) under rc-2026w41 refuses every Dijkstra
  // header (PARAMETERS_UNKNOWN), so a boot that forgets the wiring cannot admit headers unjudged.
  // That refusal is this node's missing schedule, not the issuer's header: it is logged once and
  // not recorded as HEADER_CRYPTO (W42-DEV-2). Read only for a Dijkstra header under the
  // rc-2026w41 rules; W35/W36 never read it.
  private LongFunction<LeiosParams> leiosParams;
  private boolean loggedMissingLeiosParams;

  // The state the last applied header leaves for the Leios header checks of the next one
  // (upstream's praosStateLastSlot + praosStateLeiosAnnouncement). UNKNOWN until this validator
  // applies (or fast-forwards through) a header; restored on rollback from the undo journal.
  private HeaderValidator.LeiosPredecessor leiosPredecessor =
      HeaderValidator.LeiosPredecessor.UNKNOWN;

  // W42-4b D2: cross-epoch certificates counted on this candidate while the rule is count-only.
  private long leiosCertCrossEpochCount;

  /**
   * CN186 gate (default OFF): enforce the reference's unsigned Word64 opcert-counter window {@code
   * m <= n <= m + 1}. Off, a header the strict rule would refuse is admitted and counted.
   * Package-private non-final so tests can exercise both modes; never flipped by production code.
   */
  static volatile boolean OPCERT_WORD64_ENFORCE =
      Boolean.getBoolean("cardano.bean.opcert.word64.enforce");

  /** CN186: headers whose verdict differs between the legacy membership rule and the strict one. */
  private static final LongAdder OPCERT_WORD64_DISAGREEMENTS = new LongAdder();

  /** CN186: how many headers the legacy and the reference opcert rules judged differently. */
  public static long opcertWord64Disagreements() {
    return OPCERT_WORD64_DISAGREEMENTS.sum();
  }

  /**
   * CN20 (a): headers whose leadership WAS judged (distribution in force and settled for the header's
   * epoch) and refused or, under MONITOR, would be refused: an absent issuer (VRFKeyUnknown) or a
   * failed leader-value threshold (VRFLeaderValueTooBig). Counted in ENFORCE and MONITOR.
   */
  private static final LongAdder LEADERSHIP_JUDGED_WOULD_REJECT = new LongAdder();

  /**
   * CN20 (b): headers ADMITTED without a leadership verdict because the stake distribution is
   * unwired / unanswered for the epoch. The reference would hold such a header until forecastable.
   */
  private static final LongAdder LEADERSHIP_UNJUDGED_UNWIRED = new LongAdder();

  /**
   * CN20 (b): headers ADMITTED without a leadership verdict because the header's epoch is beyond the
   * source's settled frontier (#149).
   */
  private static final LongAdder LEADERSHIP_UNJUDGED_UNSETTLED = new LongAdder();

  /** CN20 (a): judged leadership refusals (or MONITOR would-be refusals). */
  public static long leadershipJudgedWouldReject() {
    return LEADERSHIP_JUDGED_WOULD_REJECT.sum();
  }

  /** CN20 (b): headers admitted unjudged because no distribution was wired for their epoch. */
  public static long leadershipUnjudgedUnwired() {
    return LEADERSHIP_UNJUDGED_UNWIRED.sum();
  }

  /** CN20 (b): headers admitted unjudged because their epoch is beyond the settled frontier. */
  public static long leadershipUnjudgedUnsettled() {
    return LEADERSHIP_UNJUDGED_UNSETTLED.sum();
  }

  /** CN20: bump {@code c} and log at WARNING when the count reaches a power of two (bounded noise). */
  private static void countCn20(LongAdder c, String what) {
    c.increment();
    long n = c.sum();
    if ((n & (n - 1)) == 0) {
      LOG.log(System.Logger.Level.WARNING, "CN20 leadership disagreement counter: " + what + " = " + n);
    }
  }

  /** Every candidate's count, so /metrics can read it without holding each validator. */
  private static final LongAdder LEIOS_CERT_CROSS_EPOCH = new LongAdder();

  /**
   * Wire the Leios parameters in force per epoch (LF4, w41 step 6): {@code paramsForEpoch} answers
   * for the epoch of a header's slot, as upstream's ledger view is forecast for the header's own
   * slot. Production passes the governed schedule ({@code LeiosParamsSchedule::paramsFor}).
   */
  public void setLeiosParams(LongFunction<LeiosParams> paramsForEpoch) {
    this.leiosParams = paramsForEpoch;
  }

  /**
   * Cross-epoch certificates this candidate counted while {@code LEIOS_CERT_CROSS_EPOCH} is
   * count-only (D2).
   */
  public long leiosCertCrossEpochCount() {
    return leiosCertCrossEpochCount;
  }

  /** The sum of {@link #leiosCertCrossEpochCount()} across every candidate in this process. */
  public static long leiosCertCrossEpochObservations() {
    return LEIOS_CERT_CROSS_EPOCH.sum();
  }

  /** The Leios parameters in force at {@code slot}, or {@code null} when none can be had. */
  private LeiosParams leiosParamsAt(long slot) {
    return HeaderValidationSources.leiosParamsAt(slot, leiosParams, epochs::epochOf);
  }

  /** The undo journal's depth in headers (k for a production validator, KGP-RESIDUE). */
  int maxHistory() {
    return maxHistory;
  }

  /**
   * Where an inbound header that fails crypto validation is logged + counted — attributed to the
   * issuing pool (the only peer identity at the header layer). The owner directive: a KES / VRF /
   * op-cert failure on a peer's header is attributable even with the {@code DIAG} trace off, so the
   * adversary's action is visible and the peer de-peerable. Defaults to the process-wide sink.
   */
  private ProtocolViolationLog violations = ProtocolViolationLog.shared();

  /** Route header-crypto rejections through {@code violations} (defaults to the shared sink). */
  public void setViolationLog(ProtocolViolationLog violations) {
    this.violations = violations;
  }

  // CON-2: the current wall-clock slot, for the future-header ceiling. Unwired (null) means
  // unknown — the ceiling fails open and only the per-hop `HeaderSlotBound.plausible` bound
  // applies. Wired by the composition root to the same 1-second `SlotClock` the follow's
  // fork-lock escape reads.
  private java.util.function.LongSupplier wallClockSlot;
  private boolean loggedFutureSlot;

  /**
   * CON-2: wire the current wall-clock slot source. A {@code null} source (the default) means
   * "unknown" — the future-header ceiling fails open rather than refusing honest headers on a
   * clockless wiring.
   */
  public void setWallClockSlot(java.util.function.LongSupplier wallClockSlot) {
    this.wallClockSlot = wallClockSlot;
  }

  /** Headers refused by the CON-2 future-slot ceiling (never folded, never verified). */
  private final java.util.concurrent.atomic.AtomicLong futureSlotCount =
      new java.util.concurrent.atomic.AtomicLong();

  /** How many headers the CON-2 future-slot ceiling refused — the count the test asserts. */
  long futureSlotCount() {
    return futureSlotCount.get();
  }

  /** The wall-clock slot, or {@code < 0} when unknown (CON-2 fails open). */
  private long wallClockSlot() {
    return HeaderValidationSources.wallClockSlot(wallClockSlot);
  }

  PeerHeaderValidator(
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcertCounters,
      long snapshotEpoch,
      Map<String, PoolDistribution.PoolStake> stakeByPoolId,
      EpochSchedule epochs,
      long randomnessStabilisationWindow,
      HeaderCrypto crypto,
      int maxHistory) {
    // Delegates with the process-wide default mode (today's -D flags), so every existing caller of
    // this (pre-Gate-2) constructor keeps behaving exactly as it does now — see LEADERSHIP_MODE.
    this(
        seedNonces,
        seedEpoch,
        seedOcertCounters,
        snapshotEpoch,
        stakeByPoolId,
        epochs,
        randomnessStabilisationWindow,
        crypto,
        maxHistory,
        LEADERSHIP_MODE,
        Ratio.ZERO);
  }

  /**
   * As the 9-arg constructor, but with an explicit {@link LeadershipMode} and active-slot
   * coefficient — used by {@link #forSnapshot} (the real {@code f}) and by tests that need to
   * exercise MONITOR/OFF/ENFORCE directly (the process-wide {@link #LEADERSHIP_MODE} is fixed at
   * class-load, so a test cannot flip it via {@code System.setProperty} at run time).
   */
  PeerHeaderValidator(
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcertCounters,
      long snapshotEpoch,
      Map<String, PoolDistribution.PoolStake> stakeByPoolId,
      EpochSchedule epochs,
      long randomnessStabilisationWindow,
      HeaderCrypto crypto,
      int maxHistory,
      LeadershipMode leadershipMode,
      Ratio activeSlotCoeff) {
    this.nonces = seedNonces;
    this.currentEpoch = seedEpoch;
    this.opcertCounters = new HashMap<>(seedOcertCounters); // a private, per-peer copy
    this.snapshotEpoch = snapshotEpoch;
    this.stakeByPoolId = stakeByPoolId;
    this.epochs = epochs;
    this.randomnessStabilisationWindow = randomnessStabilisationWindow;
    this.crypto = crypto;
    this.maxHistory = maxHistory;
    this.leadershipMode = leadershipMode;
    this.activeSlotCoeff = activeSlotCoeff;
  }

  /**
   * Build a production validator seeded from a snapshot, wiring {@link HeaderValidator#verify} as
   * the crypto chain. {@code stakeByPoolId} is derived from {@code poolDistr} once.
   *
   * <p>Every Praos constant comes from the one genesis-resolved {@link PraosParams} (K-FPARAM,
   * C-KESGEN, KGP-RESIDUE): f, the stabilisation window {@code ⌈4k/f⌉}, the KES bounds, and the
   * retained-history depth, which is k. The depth used to be a separate argument that the only
   * caller filled with mainnet's 2160, so on a k=108 network the per-peer undo log was twenty times
   * deeper than any legal rollback.
   */
  public static PeerHeaderValidator forSnapshot(
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcertCounters,
      long snapshotEpoch,
      PoolDistribution poolDistr,
      EpochSchedule epochs,
      PraosParams praos) {
    return forSnapshot(
        seedNonces, seedEpoch, seedOcertCounters, snapshotEpoch, poolDistr, epochs, praos, null);
  }

  /**
   * As above, with the operator's header VRF-key binding posture ({@link VrfKeyBinding}, resolved
   * once at boot). {@code null} is enforce, the 7-argument behaviour.
   */
  public static PeerHeaderValidator forSnapshot(
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcertCounters,
      long snapshotEpoch,
      PoolDistribution poolDistr,
      EpochSchedule epochs,
      PraosParams praos,
      VrfKeyBinding vrfKeyBinding) {
    Ratio activeSlotCoeff = praos.activeSlotCoeff();
    long slotsPerKesPeriod = praos.slotsPerKesPeriod();
    int maxKesEvolutions = praos.maxKesEvolutions();
    Map<String, PoolDistribution.PoolStake> byPool = new HashMap<>();
    for (PoolDistribution.PoolStake p : poolDistr.pools()) {
      byPool.put(HEX.formatHex(p.poolId()), p);
    }
    // Stage 3 (PQ prototype): while the genesis pqCrypto gate is enabled, the enforce-mode
    // crypto chain is the PQ pipeline (LaV VRF + Sum6KES + PQ OpCert, ancestor lookup via a
    // per-validator tracker); disabled, the classical ValidatorCrypto exactly as before.
    HeaderCrypto crypto =
        com.zw3rk.bean.node.pq.PqNodeGate.enabled()
            ? new com.zw3rk.bean.node.pq.PqHeaderPipeline.PqHeaderCrypto(
                slotsPerKesPeriod,
                maxKesEvolutions,
                activeSlotCoeff,
                new com.zw3rk.bean.node.pq.PqOpCertTracker())
            : new ValidatorCrypto(
                activeSlotCoeff, slotsPerKesPeriod, maxKesEvolutions, vrfKeyBinding);
    return new PeerHeaderValidator(
        seedNonces,
        seedEpoch,
        seedOcertCounters,
        snapshotEpoch,
        byPool,
        epochs,
        praos.randomnessStabilisationWindow(),
        crypto,
        praos.securityParam(),
        LEADERSHIP_MODE,
        activeSlotCoeff);
  }

  /**
   * Evolve the validator through {@code trustedHeaders} (already-adopted on-chain blocks from the
   * snapshot to the peer's intersection) <em>without</em> re-validating them — they are already on
   * our chain. This brings the nonce/epoch/opcert state current at the fragment's anchor, the floor
   * below which we never roll back. Must be called before any {@link #verify}.
   */
  public void fastForwardThrough(Iterable<BlockHeader> trustedHeaders) {
    for (BlockHeader h : trustedHeaders) {
      if (!h.isParsed()) {
        continue; // skip only unparsed (pre-Conway) eras; Conway AND Dijkstra fold into η/σ state
      }
      // DB-resume seed (PQ profiles): replaying already-trusted headers must also restore the
      // OpCert-reuse ancestor knowledge, or the peer's next reuse header is refused with
      // PQ_OPCERT_REUSE_NO_ANCESTOR after a restart on an existing ChainDb. Only the PQ crypto
      // chain carries a tracker; a classical validator's crypto is untouched.
      if (crypto instanceof com.zw3rk.bean.node.pq.PqHeaderPipeline.PqHeaderCrypto pqCrypto
          && pqCrypto.tracker() != null) {
        pqCrypto
            .tracker()
            .noteHeaderBytes(
                h.rawHeader(), com.zw3rk.bean.node.pq.PqNodeGate.config().profile());
      }
      tickTo(epochs.epochOf(h.slot()));
      opcertCounters.put(HEX.formatHex(h.issuerVkeyHash()), h.opcertCounter());
      if (h.slot() > lastFoldedSlot) {
        // LF4: the trusted header is the predecessor of the next one (folded only once, as η).
        leiosPredecessor = HeaderValidator.leiosPredecessorAfter(h);
      }
      foldBlock(h);
    }
  }

  /**
   * Seed this validator's PQ OpCert tracker from the chain store's retained prefix up to and
   * including {@code upToHashInclusive} — the DB-resume replay {@link #fastForwardThrough}
   * cannot do for headers at or below the seed point it folds <em>from</em> (a settled nonce
   * checkpoint seed, or the volatile-tip fallback seed a from-genesis resume intersects at, so
   * no header is folded at all). Without it the peer's next reuse header is refused ({@code
   * PQ_OPCERT_REUSE_NO_ANCESTOR}, surfaced as {@code HEADER_CRYPTO} and counted under CN20
   * judged-and-refused). A classical validator (no PQ crypto chain, or the PQ gate disabled)
   * is a no-op returning 0, so classical behaviour is untouched.
   *
   * @return how many stored headers at or below the bound carried an introduction
   */
  public int seedPqOpCertTrackerFromChainDb(
      com.zw3rk.bean.storage.ChainDb chainDb, byte[] upToHashInclusive) {
    if (!(crypto instanceof com.zw3rk.bean.node.pq.PqHeaderPipeline.PqHeaderCrypto pqCrypto)
        || pqCrypto.tracker() == null
        || !com.zw3rk.bean.node.pq.PqNodeGate.enabled()) {
      return 0;
    }
    return com.zw3rk.bean.node.pq.PqHeaderPipeline.seedTrackerFromChainDb(
        pqCrypto.tracker(),
        chainDb,
        com.zw3rk.bean.node.pq.PqNodeGate.config().profile(),
        upToHashInclusive);
  }

  @Override
  public boolean verify(BlockHeader header) {
    if (!header.isParsed()) {
      return false; // reject only unparsed (pre-Conway) eras
    }
    // Conway AND Dijkstra share the 10-field Praos header layout, so the VRF/KES/opcert/leadership
    // checks below are era-agnostic. Gating on isConway() here rejected every Dijkstra header, so
    // on the pv-12 magic-164 net the per-peer fragment never extended and the multi-peer follow
    // adopted nothing (the committed tip froze; the single-peer HeaderMonitor is monitor-only so it
    // did not regress). #110.
    long slot = header.slot();
    long counter = header.opcertCounter();

    // BEAN-AR-20260818-01, defence in depth: refuse an implausibly-far-future slot before the tick
    // below, which runs one Blake2b tickEpoch per epoch crossed AHEAD of every crypto check (a
    // 9-byte uint of 2^62 is ~10^13 iterations). The multi-peer follow path already refuses such a
    // header in CandidateFragment.extend before ever calling this method, so on that wiring this is
    // unreachable — but this is a public HeaderVerifier that anything may wire, and the undo log
    // below only unwinds a header we chose to examine.
    if (!HeaderSlotBound.plausible(slot, lastFoldedSlot, lastFoldedSlot >= 0)) {
      return false;
    }

    // CON-2: refuse a header from beyond the wall-clock ceiling before the epoch tick below —
    // a pre-mined future chain must never enter the fragment (it would win selection over the
    // real-time canonical chain) nor evolve this validator's nonce. This is not a peer
    // violation: it may be our own clock that disagrees, so it is counted and logged, never
    // recorded as HEADER_CRYPTO (which would ban the peer).
    if (!HeaderSlotBound.timely(slot, wallClockSlot())) {
      futureSlotCount.incrementAndGet();
      if (!loggedFutureSlot) {
        loggedFutureSlot = true;
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[multipeer] refusing header at slot %d beyond the wall-clock ceiling"
                    + " (wall-clock slot %d + %d skew) without examining it — no conforming"
                    + " peer can produce it yet (CON-2); logged once, counted thereafter",
                slot, wallClockSlot(), HeaderSlotBound.MAX_FUTURE_SLOT_SKEW));
      }
      return false;
    }

    // K-OBSOLETE: upstream's ObsoleteNode envelope check, before any state changes. It judges the
    // ENACTED major (a header may signal a higher one; that is normal, CONS-10).
    long enactedMajor = HeaderMonitor.enactedMajorOrUnknown(enactedProtocolMajor);
    if (HeaderMonitor.obsoleteNode(enactedMajor)) {
      if (!loggedObsoleteNode) {
        loggedObsoleteNode = true;
        LOG.log(
            System.Logger.Level.ERROR,
            String.format(
                "[multipeer] OBSOLETE NODE: the chain has enacted protocol major %d but bean"
                    + " supports at most %d (slot %d) — refusing every header; upgrade bean"
                    + " (K-OBSOLETE)",
                enactedMajor, HeaderMonitor.supportedProtocolMajor(), slot));
      }
      return false;
    }

    // HDR27-1: upstream's HeaderSizeTooLarge envelope check (ehvHeaderSize <= ccMaxBHSize,
    // Ouroboros/Consensus/Shelley/Protocol/EnvelopeChecks.hs:74-91): the header's verbatim bytes
    // against the bound in force at its slot. Before the Leios checks and before any state
    // mutation, so an oversize header is refused with nothing to unwind — and never recorded as
    // HEADER_CRYPTO (a bloated envelope is not a crypto failure, and must not de-peer the issuer).
    // An UNAVAILABLE bound (a wired source that answers 0 or throws) fails OPEN — counted and
    // logged once, never recorded as HEADER_CRYPTO (a missing bound is not a crypto failure, and
    // must not de-peer the issuer). CN49 read the reference's unconditional ccMaxBHSize as
    // "refuse when unknown", but the reference always HAS ledger state when it validates headers
    // while bean's header-first from-genesis follow validates headers before any parameters exist
    // (a snapshot-less boot whose genesis files are unreadable leaves the BlockValidator on the
    // shelley scalars, whose maxBlockHeaderSize is 0). Refusing on unknown wedged the follow on
    // EVERY header — CandidateFragment.extend false at the first block, the 2026-12-08
    // ci-test-30m from-genesis wedge. A KNOWN bound the header exceeds still refuses below.
    long maxBhSize = maxBlockHeaderSizeAt(slot);
    if (maxBhSize == HeaderValidationSources.BOUND_UNAVAILABLE && header.rawHeader() != null) {
      headerSizeUnknownCount.incrementAndGet();
      if (!loggedHeaderSizeUnknown) {
        loggedHeaderSizeUnknown = true;
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[multipeer] header at slot %d admitted with an UNKNOWN maxBlockHeaderSize bound"
                    + " (the wired source cannot answer — no parameters yet, not an oversize"
                    + " header); failing open, counted thereafter",
                slot));
      }
    } else if (maxBhSize > 0 && header.rawHeader() != null && header.rawHeader().length > maxBhSize) {
      return false;
    }

    // LF4 (rc-2026w41, step 6): Praos2's Leios header checks — LeiosEbTooBig, then
    // LeiosCertWithoutAnnouncement / LeiosCertTooYoung against the predecessor this validator
    // applied — before the KES and VRF checks, as upstream runs them (ouroboros-consensus 5cc95f4c
    // PolyPraos.hs:608-615). Dijkstra headers under the rc-2026w41 rules only; every other header
    // passes unjudged. Armed W42 observes a certificate whose announcement is in an earlier epoch
    // (the epoch tick clears it). D2 counts and logs that case, then keeps the W41 verdict, unless
    // -Dcardano.bean.leiosCertCrossEpoch.blockEnforce=true, which refuses it. Before the tick, so
    // a refusal has nothing to undo. A re-delivered header (at or before the last folded slot, see
    // foldBlock) is not this state's successor: its predecessor is not known here, and it leaves
    // the state as it is.
    boolean redelivered = slot <= lastFoldedSlot;
    // Decode the Dijkstra header once for the Leios checks and the crypto chain below. Bytes
    // that are not a header decode to null here; the block path then reads them again and reports
    // the malformed verdict, exactly as decoding them twice did.
    PraosHeaderCodec.Header decodedLeios;
    try {
      decodedLeios = HeaderValidator.decodeLeiosHeader(header).orElse(null);
    } catch (RuntimeException malformed) {
      decodedLeios = null;
    }
    HeaderValidator.LeiosHeaderVerdict leios =
        HeaderValidator.leiosBlockPathChecks(
            header,
            decodedLeios,
            redelivered ? HeaderValidator.LeiosPredecessor.UNKNOWN : leiosPredecessor,
            this::leiosParamsAt,
            epochs::epochOf,
            detail -> {
              leiosCertCrossEpochCount++;
              LEIOS_CERT_CROSS_EPOCH.increment();
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format(
                      "[multipeer] LEIOS_CERT_CROSS_EPOCH: header at slot %d issuer %s — %s"
                          + " (D2, count only; -Dcardano.bean.leiosCertCrossEpoch.blockEnforce=true"
                          + " refuses)",
                      slot, HEX.formatHex(header.issuerVkeyHash()), detail));
            });
    if (leios.refused()) {
      // W42-DEV-2: PARAMETERS_UNKNOWN means this validator was given no schedule. The issuer did
      // not fail a Leios check we could run. Refuse the header (never admit it unjudged) and log
      // once. Do not record HEADER_CRYPTO: that bucket de-peers the issuer and the mux then
      // reconnects on our own configuration. LeiosEbTooBig, LeiosCertTooYoung and
      // LeiosCertWithoutAnnouncement stay peer violations.
      if (leios.failure() == HeaderValidator.LeiosHeaderFailure.PARAMETERS_UNKNOWN) {
        if (!loggedMissingLeiosParams) {
          loggedMissingLeiosParams = true;
          LOG.log(
              System.Logger.Level.ERROR,
              String.format(
                  "[multipeer] no Leios parameters for slot %d — refusing the header without"
                      + " recording HEADER_CRYPTO. This node's schedule is missing, not the"
                      + " issuer's header (%s)",
                  slot, leios.detail()));
        }
        return false;
      }
      violations.record(
          new ProtocolViolation(
              "issuer:" + HEX.formatHex(header.issuerVkeyHash()),
              ProtocolViolationType.HEADER_CRYPTO,
              "header slot "
                  + slot
                  + " failed the Leios header check "
                  + leios.failure().upstreamName()
                  + " ("
                  + leios.detail()
                  + ")"));
      return false;
    }

    // Capture the pre-apply state for the undo-log, then tick to the header's epoch (the VRF check
    // needs the right epoch nonce).
    PraosNonces prevNonces = nonces;
    long prevEpoch = currentEpoch;
    tickTo(epochs.epochOf(slot));

    // CONS-5: the operational-cert counter must satisfy m ≤ n ≤ m+1 against this issuer's last
    // counter (a smaller n is a replayed/rotated-out KES key; a larger one skips ahead). The hex
    // issuer key is formatted here — after the cheap slot/height/prev-hash and Leios checks above
    // — so refused headers never pay for it.
    String issuerHex = HEX.formatHex(header.issuerVkeyHash());
    Long m = opcertCounters.get(issuerHex);
    // CON-12: the counter is a word64 on the wire. `m + 1` in signed `long` arithmetic overflows
    // at `Long.MAX_VALUE` (and signed `<` mishandles counters with bit 63 set), so the rule is
    // stated as membership in `{m, m + 1 mod 2^64}` — exact for every word64 value, since Java
    // `long` addition wraps exactly like word64 addition and equality is representation equality.
    // HC11: an issuer with no recorded counter is judged against upstream's default baseline 0
    // (`{0, 1}`) when the seed map is complete; otherwise its first counter is recorded as is.
    boolean opcertOk;
    if (m == null) {
      opcertOk = !ocertBaselineComplete || counter == 0 || counter == 1;
    } else {
      // CN186: upstream states m <= n and n <= m + 1 on Word64 (Praos.hs CounterTooSmallOCERT /
      // CounterOverIncrementedOCERT). The membership form above is identical except at
      // m = 2^64 - 1, where it admits n = m and the wrapped n = 0 although the reference (Word64
      // m + 1 = 0) refuses both. Count-first: default off counts the disagreement and admits;
      // enforce rejects as the reference does.
      boolean opcertLegacy = counter == m || counter == m + 1;
      boolean opcertStrict =
          Long.compareUnsigned(m, counter) <= 0 && Long.compareUnsigned(counter, m + 1) <= 0;
      opcertOk = opcertLegacy;
      if (opcertLegacy != opcertStrict) {
        OPCERT_WORD64_DISAGREEMENTS.increment();
        if (OPCERT_WORD64_ENFORCE) {
          opcertOk = opcertStrict;
        }
      }
    }

    // Leadership (σ): prefer the live per-epoch distribution (maintained past the snapshot epoch,
    // G1b); fall back to the static snapshot distribution (snapshot epoch only) when unwired or
    // unanswered for this epoch.
    //
    // A2: availability and membership are tracked SEPARATELY. `stake == null` alone cannot decide
    // whether leadership is judgeable, because it means two different things: "there is no
    // distribution to judge against" (skip — see #149 below) and "there IS one, in force and
    // settled, and this issuer is not in it" (a definite negative verdict: upstream's
    // VRFKeyUnknown, `issuerAbsent` below). Collapsing the second into the first admitted headers
    // of issuers with no entry in the distribution.
    PoolDistribution.PoolStake stake = null;
    boolean distributionInForce = false;
    Optional<PoolDistribution> livePd =
        liveDistribution.flatMap(src -> src.poolDistributionForEpoch(currentEpoch));
    if (livePd.isPresent()) {
      // CON3-3: a live source that ANSWERS supplies the settled distribution for this epoch —
      // even when its pool list is empty (zero active pools). Only an unanswered epoch
      // (Optional.empty()) means "unavailable". An empty-but-present distribution keeps
      // leadership in force, so a header from an unregistered pool is refused (VRFKeyUnknown)
      // instead of skipping both the absent-issuer and leadership checks.
      distributionInForce = true;
      stake = livePd.get().poolForId(header.issuerVkeyHash());
    } else if (currentEpoch == snapshotEpoch) {
      // CON3-3: the snapshot-epoch fallback reads the explicitly supplied snapshot map — an
      // empty snapshot is a settled empty distribution, not an unavailable one.
      stake = stakeByPoolId.get(issuerHex);
      distributionInForce = true;
    }
    // #149: assert the leader-stake threshold only when this epoch's σ is SETTLED + immutable. The
    // header-first follow can reach an epoch's headers before the ledger settles that epoch's stake
    // snapshot (a fresh `mark` a reorg could re-freeze — the #35 "self-frozen mark drops
    // delegations" class); asserting leadership on it false-rejects canonical blocks and wedges the
    // follow (lode/research/consensus). Beyond the source's settled frontier we verify only the
    // σ-independent ocert/KES/VRF chain — leadership is re-asserted at the live tip, where the
    // frontier always covers the current epoch. Static/snapshot sources default to MAX_VALUE (no
    // fold race ⇒ always assert). The read is race-free: leadership is judged only against a σ the
    // frontier has proven immutable. See PoolDistributionSource#leadershipSettledEpoch.
    long settledFrontier =
        liveDistribution.map(PoolDistributionSource::leadershipSettledEpoch).orElse(Long.MAX_VALUE);
    // A2: gate on the distribution being in force and settled, NOT on this issuer appearing in
    // it. The #149 posture is preserved exactly — an unavailable or unsettled distribution still
    // skips — while a known-absent issuer is judged.
    boolean leadershipApplicable = distributionInForce && currentEpoch <= settledFrontier;
    // C26: the lookup's own verdict. A distribution is in force and settled for this epoch and the
    // issuer has no entry in it: upstream refuses such a header before it looks at the registered
    // VRF key, the proof or the leader value (VRFKeyUnknown; praosVrfChecks, cardano-ledger
    // a8202cd7f3 TPraos/Rules/Overlay.hs:203-206, and doValidateVRFSignature in Praos). It is
    // decided here, by membership. It used to be left to the leader check, as "a stake of zero
    // never leads", which is not the ledger's rule at f = 1: checkLeaderNatValue passes there
    // without reading the stake (TPraos/BlockHeader.hs:381-388). The σ = 0 below is still what the
    // chain is handed for such an issuer, but no verdict rests on it.
    boolean issuerAbsent = leadershipApplicable && stake == null;
    // The pool's exact relative stake, cached per pool id on the live distribution: the same
    // Ratio.of the pool list walk would build, without rebuilding the BigIntegers per header.
    Ratio sigma =
        livePd.isPresent()
            ? livePd.get().relativeStakeForId(issuerHex)
            : (stake != null
                ? Ratio.of(stake.stakeNumerator(), stake.stakeDenominator())
                : Ratio.ZERO);
    if (sigma == null) {
      sigma = Ratio.ZERO; // absent issuer: σ = 0, exactly as the direct computation reads
    }
    // CN20 (owner ruling 2026-12-06): the OFF/MONITOR operator switch (-Dcardano.bean.peer.leadership,
    // default ENFORCE) is KEPT as a safety switch for the #156/#149 σ-pipeline hazards. Open
    // divergence, NEEDS_OWNER_DECISION (counted since Wave 4, see leadershipUnjudged*): under ENFORCE a header whose leadership cannot be judged
    // (distribution unwired, or beyond the settled frontier) is still admitted on the σ-independent
    // chain only. The reference holds such a header back until the ledger view can judge it; bean's
    // header-first follow has no "defer until forecastable" state, and refusing here would
    // false-reject canonical headers and wedge the follow (#149).
    boolean checkLeadership = leadershipMode == LeadershipMode.ENFORCE && leadershipApplicable;
    // The same switch that decides whether the leader threshold refuses decides whether absence
    // does: enforce refuses, monitor reports (below), off asserts neither.
    boolean refuseAbsentIssuer = checkLeadership && issuerAbsent;
    // #202, Z-LEADOFF: bind the header's VRF key to the pool's registered one from the governing
    // epoch's distribution (calculatePoolDistr', State/SnapShots.hs:467-487). Never fall back to
    // the boot-epoch stakeByPoolId map when stake is null — past the boot epoch that map holds the
    // boot epoch's VRF hash and false-rejects any pool that rotated its VRF key since.
    byte[] registeredVrfKeyHash = stake != null ? stake.vrfKeyHashReadOnly() : null;
    // CON-11: the opcert-counter verdict is already known here — a header it refuses must not
    // cost full Ed25519 + KES + VRF verification first. Skip the crypto chain; the shared reject
    // block below restores the tick, records the violation and attributes the cheap failure
    // exactly as before (only the crypto verdict is absent). Issuer absence is deliberately NOT
    // skipped: the C26/A2 contract pins that refusal to flow through the crypto chain itself
    // (`HeaderValidator.verify` refuses before the VRF proof when told `issuerAbsent`, and the
    // threshold must actually be asserted with sigma = 0 for the absent issuer).
    boolean cryptoSkipped = !opcertOk;
    boolean cryptoOk =
        !cryptoSkipped
            && crypto.verify(
                decodedLeios,
                header.rawHeader(),
                nonces.epoch().value(),
                sigma,
                checkLeadership,
                registeredVrfKeyHash,
                refuseAbsentIssuer);

    // #156 Gate 2: MONITOR evaluates exactly what ENFORCE would have decided — a second call with
    // checkLeadership=true through the SAME crypto chain, so the would-be verdict is bit-identical
    // to ENFORCE's and can never drift from it — but only LOGS a would-be reject; admission stays
    // decided by cryptoOk above (computed with checkLeadership=false, i.e. steps 1-3 only, exactly
    // like OFF). Skipped when leadership doesn't apply here (no known issuer / past the σ-settled
    // frontier — nothing to monitor, same gating ENFORCE itself would skip) or steps 1-3 already
    // failed (cryptoOk false ⇒ a real forgery, not a leadership question).
    if (leadershipMode == LeadershipMode.MONITOR && leadershipApplicable && cryptoOk) {
      boolean chainWouldPass =
          // The binding already ran in the call above (cryptoOk): in enforce it passed, in monitor
          // it was counted and logged. Passing no hash here keeps a mismatch from being logged and
          // counted a second time; the leadership verdict (step 4) does not depend on it.
          crypto.verify(
              decodedLeios,
              header.rawHeader(),
              nonces.epoch().value(),
              sigma,
              true,
              null,
              issuerAbsent);
      // C26: enforce refuses an absent issuer whatever the chain answers, so monitor reports it
      // whatever the chain answers.
      if (issuerAbsent || !chainWouldPass) {
        countCn20(LEADERSHIP_JUDGED_WOULD_REJECT, "judged-and-would-reject (monitor)");
        long srcEpoch =
            liveDistribution.map(PoolDistributionSource::currentEpoch).orElse(Long.MIN_VALUE);
        logMonitorWouldReject(
            slot, issuerHex, sigma, header.vrfOutput(), srcEpoch, settledFrontier, issuerAbsent);
      }
    }

    if (checkLeadership && opcertOk && (refuseAbsentIssuer || !cryptoOk)) {
      // CN20 (a), ENFORCE: a refusal with leadership asserted against a settled distribution. The
      // chain gives one verdict, so this may also count a forged-proof refusal (a second verify to
      // split them would change the crypto call count the #156 tests pin); the absent-issuer
      // share is exact. MONITOR counts the leadership-only verdict precisely (above).
      countCn20(LEADERSHIP_JUDGED_WOULD_REJECT, "judged-and-refused (enforce)");
    }

    if (!opcertOk || !cryptoOk || refuseAbsentIssuer) {
      // Attribute the crypto failure to the issuing pool (the header-layer peer identity) so it is
      // logged + counted regardless of the DIAG trace — the owner directive. The detail names the
      // failed check: the operational-cert counter rule, the issuer's absence from the stake
      // distribution, or the KES/VRF/op-cert crypto chain.
      String failed;
      if (refuseAbsentIssuer) {
        // C26: named as such whatever the chain answered, so it is not read as a failed proof.
        failed =
            (opcertOk ? "" : "opcert-counter + ")
                + "the stake distribution lookup (issuer absent, VRFKeyUnknown)";
      } else {
        // CON-11: when the crypto chain was skipped its verdict is absent, so name only the
        // cheap failure. (`!opcertOk` always skips, so the old "opcert-counter + crypto-chain"
        // shape is unreachable now.)
        failed = !opcertOk ? "opcert-counter (CONS-5)" : "KES/VRF/op-cert crypto chain";
      }
      violations.record(
          new ProtocolViolation(
              "issuer:" + issuerHex,
              ProtocolViolationType.HEADER_CRYPTO,
              "header slot " + slot + " failed " + failed));
      if (DIAG) {
        byte[] eta = nonces.epoch().value();
        long srcEpoch =
            liveDistribution.map(PoolDistributionSource::currentEpoch).orElse(Long.MIN_VALUE);
        String snap =
            srcEpoch == Long.MIN_VALUE
                ? "?"
                : currentEpoch == srcEpoch - 1
                    ? "go"
                    : currentEpoch == srcEpoch
                        ? "set"
                        : currentEpoch == srcEpoch + 1 ? "mark" : "none";
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[hdr-diag] peer-validator REJECT slot %d issuer %s… counter %d (recorded m=%s):"
                    + " opcertOk=%b cryptoOk=%b issuerAbsent=%b | σ=%s leadershipChecked=%b"
                    + " (snap=%s headerEpoch=%d ledgerEpoch=%d settledFrontier=%d) η=%s…",
                slot,
                issuerHex.substring(0, Math.min(12, issuerHex.length())),
                counter,
                m == null ? "none" : Long.toString(m),
                opcertOk,
                cryptoOk,
                issuerAbsent,
                sigma,
                checkLeadership,
                snap,
                currentEpoch,
                srcEpoch,
                settledFrontier,
                HEX.formatHex(eta, 0, Math.min(8, eta.length))));
      }
      nonces = prevNonces; // a rejected header must not advance the nonce
      currentEpoch = prevEpoch;
      return false;
    }

    // CN20 (b): admitted with no leadership verdict (fail-safe, #149). Counted, never refused: a
    // "hold until forecastable" state needs an owner decision (see lode CN20 report).
    if (leadershipMode != LeadershipMode.OFF && !leadershipApplicable) {
      if (!distributionInForce) {
        countCn20(LEADERSHIP_UNJUDGED_UNWIRED, "unjudgeable-admitted (distribution unwired)");
      } else {
        countCn20(LEADERSHIP_UNJUDGED_UNSETTLED, "unjudgeable-admitted (beyond settled frontier)");
      }
    }

    // Admit: advance the opcert counter, fold the block into the nonce, and record the undo step.
    opcertCounters.put(issuerHex, counter);
    foldBlock(header);
    steps.addLast(
        new Step(
            slot,
            prevNonces,
            prevEpoch,
            issuerHex,
            m != null,
            m == null ? 0L : m,
            leiosPredecessor));
    if (!redelivered) {
      leiosPredecessor = leios.next();
    }
    while (steps.size() > maxHistory) {
      steps.removeFirst(); // drop the oldest
      // BEAN-AR-20260818-15: remember that we dropped, because the comment this replaces ("reorgs
      // never roll back past k") is not true during forward catch-up: the #184 anchor-hold lets the
      // fragment retain up to 64*k headers, so an in-window RollBackward can ask this journal to
      // undo more steps than it kept.
      trimmed = true;
    }
    return true;
  }

  /**
   * #156 Gate 2: LOG one would-be leadership reject in MONITOR mode — the entire point of this
   * mode, so (unlike the {@code DIAG}-gated {@code [hdr-diag]} line above, which never printed a
   * single time across the actual mainnet/preprod wedges because the kill-switch short-circuited
   * the reject before it could run) this runs whenever MONITOR evaluates a would-be reject; no
   * separate flag can silence it.
   *
   * <p>It prints everything needed to <b>attribute</b> the line offline without a debugger and
   * without re-running the node, because that attribution is Gate 3's entry criterion:
   *
   * <ul>
   *   <li>the {@code slot} and the full {@code issuer} pool id — the join key against the chain and
   *       against the N2N adoption oracle (a would-reject of a header the network adopted is a
   *       false-reject <em>by definition</em>);
   *   <li>σ as an exact {@link Ratio} — numerator AND denominator, never a lossy {@code double},
   *       because σ-6 taught that the two halves fail independently: a wrong numerator is one
   *       pool's problem, a wrong denominator is every pool's;
   *   <li>the full η — enough to recompute the whole verdict offline from the header bytes alone;
   *   <li>{@code leaderValue}, its position {@code leaderValue/2^256}, the materialised threshold
   *       ({@link LeaderElection#leaderProbability}), and the {@code excess} between them: a
   *       marginal-win false-reject (the σ-1…σ-6 family, excess ~1e-6) is told apart from a gross
   *       one (a wrong pool, a wrong epoch's σ) by that one number;
   *   <li>which snapshot σ came from — {@code set} (the settled distribution) or {@code mark} (one
   *       epoch ahead) — plus the ledger's epoch and the #149 settled frontier, the three fields
   *       that say whether the σ used was even the right one;
   *   <li>the {@code reason}: {@code issuer-absent} when the issuer has no entry in the
   *       distribution (upstream's {@code VRFKeyUnknown}; the σ = 0 printed for it did not decide),
   *       {@code leader-value} when a member's leader value is not below its threshold.
   * </ul>
   *
   * <p><b>Budgeted, because the same header arrives from every peer.</b> Each peer owns its own
   * validator, so one canonical header at one slot would otherwise log once per peer, and a
   * systematic σ error puts a fixed fraction of ALL headers in the reject band — during the mainnet
   * wedge that shape produced 446 769 log lines for a single slot. So: de-duplicate process-wide on
   * (slot, issuer) and cap the rate, folding what is dropped into the next line's {@code
   * suppressed} count. The counter {@link #monitorWouldRejectCount} is incremented unconditionally,
   * so the EVIDENCE is never rate-limited — only the printing is.
   */
  private void logMonitorWouldReject(
      long slot,
      String issuerHex,
      Ratio sigma,
      byte[] vrfOutput,
      long srcEpoch,
      long frontier,
      boolean issuerAbsent) {
    long n = monitorWouldRejectCount.incrementAndGet();
    if (!MONITOR_REPORTER.admit(slot, issuerHex)) {
      return;
    }
    BigInteger leaderValue = LeaderElection.leaderValue(vrfOutput);
    BigDecimal threshold =
        new BigDecimal(LeaderElection.leaderProbability(sigma, activeSlotCoeff).raw(), 34);
    BigDecimal position =
        new BigDecimal(FixedPoint.ofRational(leaderValue, LeaderElection.CERT_NAT_MAX).raw(), 34);
    byte[] eta = nonces.epoch().value();
    String snapshot =
        srcEpoch == Long.MIN_VALUE
            ? "?"
            : currentEpoch == srcEpoch - 1
                ? "go"
                : currentEpoch == srcEpoch ? "set" : currentEpoch == srcEpoch + 1 ? "mark" : "none";
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "[peer-leadership monitor] WOULD-REJECT #%d slot %d issuer %s | σ=%s f=%s"
                + " leaderValue=%s pos=%s threshold=%s excess=%s | η=%s snapshot=%s headerEpoch=%d"
                + " ledgerEpoch=%d settledFrontier=%d suppressed=%d reason=%s verdict=WOULD-REJECT"
                + " (admitting anyway — Gate 2, #156)",
            n,
            slot,
            issuerHex,
            sigma,
            activeSlotCoeff,
            leaderValue.toString(16),
            position.toPlainString(),
            threshold.toPlainString(),
            position.subtract(threshold).toPlainString(),
            HEX.formatHex(eta),
            snapshot,
            currentEpoch,
            srcEpoch,
            frontier,
            MONITOR_REPORTER.takeSuppressed(),
            // C26: an absent issuer is refused by the lookup, not by the numbers before it (its
            // σ = 0 and the threshold are printed for the join; they did not decide).
            issuerAbsent ? "issuer-absent(VRFKeyUnknown)" : "leader-value(VRFLeaderValueTooBig)"));
  }

  /**
   * The process-wide de-duplication + rate budget behind {@link #logMonitorWouldReject}. Static
   * because the de-duplication has to span <em>peers</em>: each peer has its own validator, and the
   * whole point is to collapse the same header seen from eight of them into one line. Bounded by
   * construction — the recent-key set is cleared wholesale when it grows past {@link #MAX_KEYS}
   * (this is a diagnostic, so a rare duplicate after a clear is preferable to unbounded memory).
   */
  private static final class MonitorReporter {
    private static final int MAX_KEYS = 4096;
    private static final int MAX_PER_WINDOW = 60;
    private static final long WINDOW_MILLIS = 60_000;

    private final java.util.Set<String> recent = ConcurrentHashMap.newKeySet();
    private final AtomicLong windowStartMillis = new AtomicLong();
    private final AtomicLong printedThisWindow = new AtomicLong();
    private final AtomicLong suppressed = new AtomicLong();

    /** Whether this (slot, issuer) may print now; otherwise it is counted as suppressed. */
    boolean admit(long slot, String issuerHex) {
      if (!recent.add(slot + ":" + issuerHex)) {
        suppressed.incrementAndGet();
        return false;
      }
      if (recent.size() > MAX_KEYS) {
        recent.clear();
      }
      long now = System.currentTimeMillis();
      long start = windowStartMillis.get();
      if (now - start >= WINDOW_MILLIS && windowStartMillis.compareAndSet(start, now)) {
        printedThisWindow.set(0);
      }
      if (printedThisWindow.incrementAndGet() > MAX_PER_WINDOW) {
        suppressed.incrementAndGet();
        return false;
      }
      return true;
    }

    /** The suppressed count since the last line, reset — reported on the line that follows them. */
    long takeSuppressed() {
      return suppressed.getAndSet(0);
    }
  }

  private static final MonitorReporter MONITOR_REPORTER = new MonitorReporter();

  /**
   * Test seam: forget which (slot, issuer) pairs have already been reported. The reporter is
   * process-wide by design (it de-duplicates across peers), so without this one test's would-be
   * reject would silence another's for the life of the JVM.
   */
  static void forgetMonitorReports() {
    MONITOR_REPORTER.recent.clear();
    MONITOR_REPORTER.printedThisWindow.set(0);
    MONITOR_REPORTER.suppressed.set(0);
  }

  /**
   * #156 Gate 2: how many would-be leadership rejects this validator has logged so far (see {@link
   * #logMonitorWouldReject}) — the exit-criterion evidence, package-visible for tests.
   */
  long monitorWouldRejectCount() {
    return monitorWouldRejectCount.get();
  }

  /**
   * Rewind the validator to {@code pointSlot} (the common ancestor of a peer's RollBackward),
   * undoing every header strictly after it — the nonce/epoch/opcert state is restored exactly as of
   * that point. Call alongside {@link CandidateFragment#rollback}.
   */
  public boolean rollbackTo(long pointSlot) {
    while (!steps.isEmpty() && steps.peekLast().slot() > pointSlot) {
      Step s = steps.removeLast();
      nonces = s.prevNonces();
      currentEpoch = s.prevEpoch();
      leiosPredecessor = s.prevLeios();
      if (s.hadPrevCounter()) {
        opcertCounters.put(s.issuerHex(), s.prevCounter());
      } else {
        opcertCounters.remove(s.issuerHex());
      }
    }
    // PQ profiles: forget introductions recorded after the rollback point (seeded from the
    // store or noted by headers this candidate validated), mirroring the nonce/opcert unwind
    // above — a rewound branch must re-introduce a certificate whose introduction it unwound.
    if (crypto instanceof com.zw3rk.bean.node.pq.PqHeaderPipeline.PqHeaderCrypto pqCrypto
        && pqCrypto.tracker() != null) {
      pqCrypto.tracker().rollbackPast(pointSlot);
    }
    // BEAN-AR-20260818-15: the loop above stops when the journal runs out, NOT when it reached the
    // target. If it emptied a journal that had already been trimmed, the nonce is still evolved
    // past pointSlot and nothing said so — every subsequent header of the re-anchored fork is then
    // scored against a wrong eta and false-rejects. Report it instead, so the caller can rebuild;
    // this mirrors HeaderMonitor's rollback, which already returns false when a target is deeper
    // than its retained history.
    if (steps.isEmpty() && trimmed) {
      return false;
    }
    // Rewind the idempotency cursor to the rollback point (always a folded block on the shared
    // chain, never below the fast-forward floor): a header on the re-adopted fork at a slot > this
    // must fold again, so the guard must not still hold the pre-rollback tip slot.
    if (lastFoldedSlot > pointSlot) {
      lastFoldedSlot = pointSlot;
    }
    return true;
  }

  /**
   * Advance the maintained nonce to {@code epoch}, if newer — exactly ONE transition per header,
   * however many epoch numbers are crossed (CON-13). Upstream {@code tickChainDepState}
   * (ouroboros-consensus {@code Protocol/Praos.hs}) ticks on the boolean {@code isNewEpoch}
   * transition, not once per skipped epoch number; iterating per skipped epoch diverges from
   * upstream whenever an entire epoch contains zero blocks. Identical for every header crossing at
   * most one boundary (all real traffic).
   */
  private void tickTo(long epoch) {
    // LEADOFF-1 pinned oracle (Regression_z_leadoff T+2): a virgin engine seeded with a
    // synthetic neutral-lab nonce (lab NEUTRAL, lastEpochBlock set, nothing folded yet) keeps
    // the legacy per-epoch tick so the deferred T+2 VRF binding still resolves. Real
    // from-genesis seeds are all-NEUTRAL and snapshot seeds have folded history, so neither
    // takes this arm; every live path gets the single transition below.
    if (lastFoldedSlot < 0
        && nonces.lab().equals(Nonce.NEUTRAL)
        && !nonces.lastEpochBlock().equals(Nonce.NEUTRAL)) {
      while (currentEpoch < epoch) {
        nonces = nonces.tickEpoch();
        currentEpoch++;
      }
      return;
    }
    if (currentEpoch < epoch) {
      nonces = nonces.tickEpoch();
      currentEpoch = epoch;
    }
  }

  /** Fold one block's VRF output + lab nonce into the evolving/candidate nonce. */
  private void foldBlock(BlockHeader header) {
    // Idempotency guard: a re-delivered header (catch-up→live overlap, batch re-fetch, roll-forward
    // over already-seen blocks) at or before the last folded slot must NOT re-fold —
    // double-counting its VRF contribution corrupts the next self-evolved epoch nonce η (mirrors
    // HeaderMonitor). The block was already folded on its first delivery; verify's opcert/undo
    // bookkeeping is a no-op for the duplicate (its recorded prev-nonce equals the unchanged
    // current nonce).
    if (header.slot() <= lastFoldedSlot) {
      return;
    }
    // The lab nonce is the header's PREV-hash (the parent's hash) cast directly to a nonce —
    // ouroboros-consensus reupdateChainDepState: praosStateLabNonce = prevHashToNonce(hvPrevHash
    // b), NOT this header's own hash (the genesis successor's empty prev-hash → the neutral nonce).
    // lab becomes the next epoch boundary's lastEpochBlock, so using the own hash here off-set
    // every self-computed epoch nonce by one block (the same bug HeaderMonitor fixed; the
    // constant-hash test fixture masked it here). See lode/research/crypto/praos-nonce.md.
    byte[] prev = header.prevHash();
    Nonce labNonce = (prev == null || prev.length == 0) ? Nonce.NEUTRAL : new Nonce(prev);
    nonces =
        nonces.applyBlock(
            header.vrfOutput(),
            labNonce,
            header.slot(),
            epochs.firstSlotOf(currentEpoch + 1),
            randomnessStabilisationWindow);
    lastFoldedSlot = header.slot();
  }

  /**
   * The slot of the highest header folded into η so far ({@link Long#MIN_VALUE} before any fold) —
   * the idempotency-guard cursor. Read by {@link MultiPeerFollower} to assert a fast-forward fold
   * actually reached its anchor (a truncated fold = a store gap, not a valid seed).
   */
  long lastFoldedSlot() {
    return lastFoldedSlot;
  }

  /**
   * The current epoch nonce η this validator has evolved to (folding every header of its
   * candidate). After the cross-peer fork choice adopts this peer's run, this is the selected
   * chain's η — the follower publishes it to the producer (see {@link LiveEpochNonce}). The
   * returned array is the internal reference; callers must not mutate it. Also used by tests.
   */
  byte[] epochNonce() {
    return nonces.epoch().value();
  }

  /**
   * The η projected for the <b>next</b> epoch (candidate ⭒ last-epoch-block). Determined once the
   * chain is past the randomness-stabilisation window; used to compute the upcoming epoch's
   * leadership schedule from the live state (see {@code LeadershipScheduleEmitter}).
   */
  byte[] nextEpochNonce() {
    return nonces.nextEpochNonce().value();
  }

  /**
   * Whether {@link #nextEpochNonce()} is FINAL rather than a moving projection — i.e. whether this
   * validator's own folded chain has passed the next epoch's randomness-stabilisation point, after
   * which no further block can change the candidate nonce η(E+1) is built from. Stated exactly as
   * {@link com.zw3rk.bean.ledger.conway.PraosNonces#applyContribution} states the freeze
   * itself ({@code beforeFreeze = slot + stabilityWindow < firstSlotOfNextEpoch}), over {@link
   * #lastFoldedSlot} — <b>our</b> tip, never a peer-announced or wall-clock slot.
   *
   * <p>#201: without this, the follow published η(E+1) off a partial fold and both leadership
   * schedule consumers baked it. On mainnet 2026-08-02, catching up from the #156 wedge, that put a
   * schedule with the wrong leader slots into the producer's forge-facing {@code
   * LeadershipScheduleProvider} for a whole epoch — a silent missed-block class, because the
   * provider installs once and the forge only evaluates the pools an installed schedule names.
   */
  boolean nextEpochNonceFrozen() {
    return lastFoldedSlot != Long.MIN_VALUE
        && lastFoldedSlot + randomnessStabilisationWindow >= epochs.firstSlotOf(currentEpoch + 1);
  }

  /** The epoch this validator's candidate tip is in (pairs with {@link #epochNonce()}). */
  long currentEpoch() {
    return currentEpoch;
  }

  /**
   * The full Praos nonce state this validator has evolved to — the whole {@link PraosNonces} tuple
   * (epoch/evolving/candidate/lab/lastEpochBlock), not just the epoch nonce {@link #epochNonce()}
   * exposes. Persisted (with {@link #currentEpoch()} + {@link #opcertCountersSnapshot()} + the tip
   * point) as a {@link PraosNonceCheckpoint} so a resume seeds a fresh validator at the tip's
   * ACTUAL state — the #78 fix — instead of re-deriving it from the snapshot over a multi-epoch
   * gap. {@code PraosNonces} is an immutable record (its {@code Nonce}s defensively copy), so this
   * shares no mutable state.
   */
  PraosNonces praosNonces() {
    return nonces;
  }

  /**
   * A snapshot copy of this validator's per-issuer operational-cert counters — the CONS-5 baseline,
   * carried in a {@link PraosNonceCheckpoint} so a resumed validator enforces {@code m ≤ n ≤ m+1}
   * against the counters in force at the checkpoint point rather than the (stale) snapshot's.
   */
  Map<String, Long> opcertCountersSnapshot() {
    return new HashMap<>(opcertCounters);
  }
}
