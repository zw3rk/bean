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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.Witnessing;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTransaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.SubTransaction;
import com.zw3rk.bean.network.protocols.leios.demo.VotePathTimers;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.LedgerHandle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * <b>Gate B — the authoritative Leios EB phase-1 validator</b> (M9.2 P2 §6.3, {@code
 * lode/plan/m9.2-authoritative-leios-eb-validation.md}). This is the focused composition helper
 * that phase-1-validates a certified EB's transaction closure against the magic-164 rules and
 * reports the result. It does not decide the fold: a certified closure is applied whatever this
 * says (see "the verdict is not the routing" below), so what it produces is a divergence
 * measurement — the soak evidence an enforce flip needs. It is the {@link
 * EbFoldingBlockSink.ClosureValidator} the follow loop installs on the Leios wire — the one place
 * the built-but-unwired validating path (D1 {@link LedgerHandleTxApplier} over O(1)-forkable {@link
 * LedgerHandle}s → {@code DijkstraLedgerValidator}) meets the production loop.
 *
 * <h2>What it does</h2>
 *
 * When {@link EbFoldingBlockSink} has <b>obtained</b> a certified EB's transaction closure (the WP9
 * availability fallback has already run, so a missing closure never reaches here), it asks this
 * gate whether to fold. The gate forks the <b>current live UTxO handle</b> ({@code liveBase} — the
 * selected fork of the multi-fork ledger, the state the EB builds on, captured <em>before</em> the
 * CertRB folds) and applies the closure through the authoritative validating applier in EB order,
 * so an intra-EB chained tx sees its predecessor's outputs (the same {@link
 * com.zw3rk.bean.consensus.leios.LeiosEbApplicator#applyEb} sequential-apply the D5
 * equivalence gate pins). Each transaction is decoded and phase-1-validated (UTXO inputs-exist →
 * the double-spend check, the validity interval against the EB's slot, UTXOW witnessing, value
 * conservation, and the withdrawal drain rule); the fork is thrown away — the gate only
 * <b>decides</b>, it never publishes state (the existing byte-exact fold does the folding on a FOLD
 * verdict, so a valid EB folds byte-identically to the pre-M9.2 path).
 *
 * <p><b>Decide and apply are one code path</b> (L-GB / L-SLOT). The speculative apply threading the
 * closure is {@link LedgerHandleTxApplier}, and it folds each transaction exactly as the live UTxO
 * fold does — level by level for a Dijkstra {@code sub_transactions} hierarchy, each level's
 * outputs under that level's own id — at the same {@code announceSlot} the validity-interval rule
 * is judged against. A speculative state that disagreed with the live fold would make the whole
 * measurement below report on a chain neither bean nor the network has.
 *
 * <p><b>Reward accounts are threaded like the UTxO handle</b> (#204). The closure is a sequence, so
 * the gate opens one account pass over it: a single atomic resolution of every account the closure
 * withdraws from, plus an overlay accumulating each applied transaction's drains and registrations.
 * Resolving live state per transaction would let two closure transactions each "fully drain" the
 * same balance and fold state the network rejects. This makes the injected {@link
 * RewardAccountView} load-bearing for <em>liveness</em> as well: the validator fails closed on a
 * withdrawal it cannot check, so an unwired gate routes every withdrawal-bearing certified EB to
 * BODY_ONLY/PARK.
 *
 * <h2>Verdict</h2>
 *
 * <ul>
 *   <li>every ledger tx validates (or every non-ledger entry belongs to the explicit synthetic DEMO
 *       profile) → {@link EbFoldingBlockSink.Verdict#FOLD};
 *   <li>a tx <b>decoded but failed</b> phase-1 → {@link Mode#MONITOR} (default): {@link
 *       EbFoldingBlockSink.Verdict#bodyOnly}; {@link Mode#ENFORCE} (owner-gated): {@link
 *       EbFoldingBlockSink.Verdict#park} (park the CertRB).
 *   <li>fold path only: a tx failed a rule that read account/certificate state, and that live state
 *       has already folded a block at or after the certifying RB (a boot replay below a re-folded σ
 *       tracker) → {@link EbFoldingBlockSink.Verdict.Decision#UNJUDGED_ACCOUNT_STATE_AHEAD}: not a
 *       disagreement, the closure folds on the certificate's authority (see {@link
 *       #setAccountStateApplied}).
 * </ul>
 *
 * <p><b>The fold path never decides (ZD18 Gate B, 2026-11-10).</b> Upstream applies a certified
 * closure with {@code ValidateNone} ({@code Shelley/Ledger/Leios.hs:209-251}): no phase 1 and no
 * phase 2 at the fold, the certificate is the sole authority, so refusing or parking a certified
 * closure forks bean off the network. This gate's fold-path verdicts are therefore diagnostics: the
 * DISAGREEMENT counts are the monitor, and {@link Mode#ENFORCE} on the fold path is a diagnostics
 * hold, never a live mode. The vote path (phase 2 withholds the vote under ENFORCE) is separate.
 *
 * <p><b>The verdict is not the routing.</b> This gate DECIDES; {@link EbFoldingBlockSink} routes. A
 * rejection no longer drops the closure: a certified EB was validated by a network quorum and
 * upstream applies it without re-validation, so {@code bodyOnly} is FOLDED on the certificate's
 * authority and bean's disagreement is counted and made sticky ({@code LeiosClosureDivergence}).
 * The verdict computation is untouched precisely because that signal is the soak evidence a future
 * enforce flip needs — see {@code EbFoldingBlockSink#foldOnCertificate}. The verdict NAMES below
 * are the gate's own vocabulary and are deliberately unchanged; they do not describe the fold.
 *
 * <p><b>Two explicit payload profiles.</b> The synthetic DEMO profile preserves best-effort skip
 * for prototype load entries that deliberately are not ledger transactions. The production CIP
 * profile is ledger-bearing: it requires live pparams/network/reward/certificate/governance state,
 * enforces fee/size/network rules, and treats any undecodable entry as a closure failure. A byte
 * that cannot be classified is never silently assigned to the synthetic profile.
 *
 * <h2>One verdict drives both UTxO and σ</h2>
 *
 * The live loop wraps <em>two</em> sinks with {@link EbFoldingBlockSink} — the UTxO fold and the
 * σ/CertState fold — and shares <b>one</b> gate instance between them, so a certified EB is
 * validated <b>once</b> and both sinks route on the same verdict. The verdict is memoized by EB
 * hash: the UTxO wrapper validates first (against the pre-fold live base) and caches; the σ wrapper
 * — which runs <em>after</em> the UTxO fold has already advanced the live state — reads the cache
 * rather than re-validating against a state where the EB's inputs are already spent (which would
 * false-reject). The memo is pruned by slot age. This is the "one validated result drives both UTxO
 * and σ" of §6.3.3 realized as a shared gate over the existing (byte-exact) fold, rather than a
 * second writer racing the multi-fork sink for the live UTxO fork.
 *
 * <h2>Threading</h2>
 *
 * The follow loop is the single writer through the composite sink (UTxO sink then, later, the σ
 * sink, for the same block), so the two gate consultations per certified EB are serialized on that
 * thread. The memo is a {@link ConcurrentHashMap} for defensive publication only; {@code
 * liveBase.get()} returns an <em>immutable</em> {@link LedgerHandle} snapshot, so validation reads
 * a consistent view.
 */
public final class LeiosEbValidatingGate implements EbFoldingBlockSink.ClosureValidator {

  private static final System.Logger LOG = System.getLogger(LeiosEbValidatingGate.class.getName());

  /** Fail-closed posture, staged like the header / phase-2 enforce flip (enforcement-flips.md). */
  public enum Mode {
    /**
     * DEFAULT: report a divergent EB and let the fold continue — never wedge (WP9 no-wedge
     * preserved). The closure is still applied, on the certificate's authority; this verdict is the
     * measurement, not the action (see the class doc).
     */
    MONITOR,
    /**
     * Owner-gated (post-soak): park a CertRB carrying an invalid EB tx — do not fold divergent
     * state.
     */
    ENFORCE
  }

  /**
   * How long a memoized EB verdict is retained (slots) before pruning — matches the announcer
   * window.
   */
  private static final long MEMO_RETENTION_SLOTS = 4_320;

  /**
   * Kill-switch for the witness pre-verify's worker-pool fan-out ({@value}). Default {@code
   * true}: VKey witnesses are verified in parallel ahead of the sequential UTxO fold. {@code
   * -Dcardano.bean.leios.validate.parallel=false} falls back to the sequential pre-verify (the
   * shared witness cache is still consulted, only the worker pool is bypassed).
   */
  public static final String PARALLEL_PROPERTY = "cardano.bean.leios.validate.parallel";

  /**
   * Closure sizes at or above which the witness pre-verify fans out to the worker pool ({@value},
   * default 16). Below it the pre-verify runs serially on this thread: dispatching a handful of
   * verifies costs more than the verifies themselves.
   */
  public static final String PARALLEL_THRESHOLD_PROPERTY =
      "cardano.bean.leios.validate.parallelThreshold";

  /** Default for {@link #PARALLEL_THRESHOLD_PROPERTY}: EBs of 16+ txs pre-verify in parallel. */
  static final int PARALLEL_THRESHOLD_DEFAULT = 16;

  /**
   * Whether the witness pre-verify may use the worker pool (default true; see {@link
   * #PARALLEL_PROPERTY}). Read per EB so tests and operators can flip it without a restart.
   */
  static boolean parallelEnabled() {
    String value = System.getProperty(PARALLEL_PROPERTY);
    return value == null || Boolean.parseBoolean(value);
  }

  /** The closure size at which the witness pre-verify fans out (see {@link
   * #PARALLEL_THRESHOLD_PROPERTY}). */
  static int parallelThreshold() {
    String value = System.getProperty(PARALLEL_THRESHOLD_PROPERTY);
    if (value == null) {
      return PARALLEL_THRESHOLD_DEFAULT;
    }
    try {
      return Math.max(1, Integer.parseInt(value));
    } catch (NumberFormatException bad) {
      return PARALLEL_THRESHOLD_DEFAULT;
    }
  }

  private final Supplier<LedgerHandle> liveBase;
  private final Mode mode;
  private final boolean ledgerBearing;
  private final Supplier<ProtocolParams> protocolParams;
  private final int networkId;
  private final CertStateSource certState;
  private final Supplier<GovState> govState;

  /**
   * Live reward-account state for the Conway withdrawal drain rule (#204), or {@code null}.
   *
   * <p>Not optional in production. The validator this gate drives <b>fails closed</b> on a
   * withdrawal-bearing transaction when no account state is wired — so leaving this null does not
   * mean "skip the rule". Whenever the gate is actually validating (a live base exists), any
   * closure carrying a <em>decodable</em> withdrawal-bearing transaction is then judged invalid and
   * routed to BODY_ONLY (MONITOR) or PARK (ENFORCE). Closures the gate does not validate are
   * unaffected only in the explicitly synthetic profile. Ledger-bearing validation requires this
   * view before it begins.
   */
  private final RewardAccountView rewardAccounts;

  /**
   * EB hash (hex) → the announce slot at which this EB's closure was validated <b>FOLD</b>, so the
   * sibling σ sink routes identically without re-validating against a state the UTxO fold has
   * already advanced.
   *
   * <p><b>P2d — only FOLD is memoized</b> ({@code lode/plan/leios-fork-recovery.md}). The memo
   * exists for exactly one reason: the σ wrapper consults the gate <em>after</em> the UTxO fold has
   * spent the EB's inputs, so re-validating a FOLD would false-reject. That reason does not apply
   * to PARK — nothing was folded — nor to BODY_ONLY, where what the σ wrapper re-validates is the
   * closure the UTxO wrapper folded on the CERTIFICATE's authority against its own separate state;
   * either way it recomputes rather than being served a stale answer. Memoizing them instead
   * created the cascade's ratchet: a PARK computed against one base was served for up to {@link
   * #MEMO_RETENTION_SLOTS} slots, including after a reorg onto a fork where the EB WOULD validate.
   *
   * <p><b>BEAN-AR-20260818-32 — a precondition on flipping {@link Mode#ENFORCE}, recorded here
   * because this is the field that carries the hazard.</b>
   *
   * <p>The key is the EB hash alone; nothing binds a verdict to the UTxO base it was computed
   * against, and the only eviction is slot age. So a rollback and re-advance that re-presents the
   * same EB is served the pre-reorg FOLD verdict — on a base that may no longer validate it.
   *
   * <p>Harmless under MONITOR, the shipped default, where the verdict routes nothing. Under ENFORCE
   * it is a park-bypass, on a network with documented equal-height races.
   *
   * <p>Deliberately not "fixed" by binding the base hash: the memo exists precisely because the σ
   * wrapper consults the gate AFTER the UTxO fold has spent the EB's inputs, so a re-validation
   * against the then-current base false-rejects (see the P2d note above — memoizing the other
   * verdicts caused exactly that cascade). Base-binding would reintroduce that.
   *
   * <p><b>CLOSED by invalidation instead</b> — see {@link #rollbackTo}. An earlier pass recorded
   * this as blocked because "this class has no rollback hook", which was wrong: {@code
   * EbFoldingBlockSink.rollbackTo} already unwinds {@code LeiosEbReuseSet} for exactly this reason
   * ("the reuse set is a property of the APPLIED chain, so it unwinds with it"), and Gate B's memo
   * is a property of the applied chain in precisely the same way. The signal was one line away the
   * whole time.
   */
  private final Map<String, Long> foldMemo = new ConcurrentHashMap<>();

  /**
   * LEI35-1: announcer-pinned parameter views by UTxO handle (identity). {@link #liveBaseForVote()}
   * pins the announcer's protocol parameters and governance state beside the handle it returns; the
   * delayed closure check resolves them from here and falls back to the live suppliers for handles
   * the gate never pinned. Bounded: at most one entry per announce, eldest evicted.
   */
  private final Map<LedgerHandle, AnnouncerLedger> announcerViews =
      Collections.synchronizedMap(
          new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<LedgerHandle, AnnouncerLedger> e) {
              return size() > 64;
            }
          });

  /** Closure entries skipped because they are not standalone Dijkstra transactions (P2c). */
  private final AtomicLong undecodableSkips = new AtomicLong();

  /**
   * NDC-A16: where Gate B's count-first {@link MonitoredRule} totals go besides this gate's own
   * accessors. Production wires {@code BlockValidator::recordMonitored} (see {@code
   * FoldSinkStage}), so a rule counted on a certified EB closure lands in the same totals the soak
   * and the monitored-rule reports read for followed blocks.
   */
  @FunctionalInterface
  public interface MonitoredSink {
    void record(MonitoredRule rule, long judged, long divergences, List<String> details);
  }

  private volatile MonitoredSink monitoredSink = (rule, judged, divergences, details) -> {};

  /**
   * The network slot-to-POSIX schedule the Phase-2 judgement translates script validity intervals
   * with (ZD18). Null leaves the applier's own default, which is anchored at the Unix epoch and so
   * wrong for every real network; the boot wires the live schedule.
   */
  private volatile SlotTime slotTime;

  /** Give {@code applier} the wired schedule, if any (ZD18); returns it. */
  LedgerHandleTxApplier withSchedule(LedgerHandleTxApplier applier) {
    SlotTime live = slotTime;
    if (live != null) {
      applier.setSlotTime(live);
    }
    return applier;
  }

  /** Wire the live schedule every ledger-bearing closure applier judges Phase-2 with (ZD18). */
  public void setSlotTime(SlotTime slotTime) {
    this.slotTime = slotTime;
  }

  /** Forward every counted closure's monitored totals to {@code sink} (null: this gate only). */
  public void setMonitoredSink(MonitoredSink sink) {
    this.monitoredSink = sink == null ? (rule, judged, divergences, details) -> {} : sink;
  }

  /** This gate's lifetime monitored totals per rule: {judged, divergences}. Guarded by this. */
  private final Map<MonitoredRule, long[]> monitored = new EnumMap<>(MonitoredRule.class);

  /**
   * EB hash (hex) → the announce slot of a closure whose monitored totals were already taken, so a
   * verdict that is recomputed (the sigma sink consults the gate again for every non-FOLD verdict)
   * does not count one closure twice. Pruned by slot age with {@link #foldMemo}.
   */
  private final Map<String, Long> countedClosures = new ConcurrentHashMap<>();

  /** Times {@code rule} compared a value over the certified EB closures validated so far. */
  public synchronized long monitoredJudged(MonitoredRule rule) {
    long[] counts = monitored.get(rule);
    return counts == null ? 0 : counts[0];
  }

  /** Count-first divergences of {@code rule} over the certified EB closures validated so far. */
  public synchronized long monitoredDivergenceCount(MonitoredRule rule) {
    long[] counts = monitored.get(rule);
    return counts == null ? 0 : counts[1];
  }

  /**
   * Take {@code applier}'s monitored totals once per closure: into this gate's accessors and the
   * {@link MonitoredSink}. Vote-time validation never calls this (it would count the same closure
   * again at certification).
   */
  private void absorbMonitored(String ebKey, long countedAtSlot, LedgerHandleTxApplier applier) {
    if (countedClosures.putIfAbsent(ebKey, countedAtSlot) != null) {
      return;
    }
    for (MonitoredRule rule : MonitoredRule.values()) {
      long judged = applier.monitoredJudged(rule);
      long divergences = applier.monitoredDivergenceCount(rule);
      if (judged == 0 && divergences == 0) {
        continue;
      }
      synchronized (this) {
        long[] counts = monitored.computeIfAbsent(rule, ignored -> new long[2]);
        counts[0] += judged;
        counts[1] += divergences;
      }
      monitoredSink.record(rule, judged, divergences, applier.monitoredDivergenceDetails(rule));
    }
  }

  /**
   * @param liveBase the current live UTxO handle the EB builds on — typically {@code
   *     multiForkSink::selectedHandle}; must return the state <em>before</em> the CertRB folds (the
   *     UTxO wrapper consults the gate before its delegate applies), or {@code null} when there is
   *     no live handle. The synthetic profile then defers to FOLD; ledger-bearing validation fails
   *     the closure.
   * @param mode MONITOR (shipped default) or ENFORCE (owner-gated).
   */
  public LeiosEbValidatingGate(Supplier<LedgerHandle> liveBase, Mode mode) {
    this(liveBase, mode, null);
  }

  /**
   * Explicit synthetic/demo form, with reward state for any decodable withdrawal-bearing fixture.
   */
  public LeiosEbValidatingGate(
      Supplier<LedgerHandle> liveBase, Mode mode, RewardAccountView rewardAccounts) {
    this.liveBase = liveBase;
    this.mode = mode;
    this.rewardAccounts = rewardAccounts;
    this.ledgerBearing = false;
    this.protocolParams = () -> null;
    this.networkId = -1;
    this.certState = null;
    this.govState = () -> null;
  }

  /**
   * Production ledger-bearing profile. Unlike the synthetic/demo constructors, every phase-1
   * dependency is mandatory and undecodable entries fail the closure atomically.
   */
  public LeiosEbValidatingGate(
      Supplier<LedgerHandle> liveBase,
      Mode mode,
      Supplier<ProtocolParams> protocolParams,
      int networkId,
      RewardAccountView rewardAccounts,
      CertStateSource certState,
      Supplier<GovState> govState) {
    this.liveBase = liveBase;
    this.mode = mode;
    this.rewardAccounts = rewardAccounts;
    this.ledgerBearing = true;
    this.protocolParams = protocolParams;
    this.networkId = networkId;
    this.certState = certState;
    this.govState = govState;
  }

  public Mode mode() {
    return mode;
  }

  @Override
  public EbFoldingBlockSink.Verdict validate(
      long announceSlot, byte[] ebHash, List<byte[]> closure) {
    // No certifying slot supplied (a direct caller / fixture): the announce slot is the only slot
    // known, so it is what the memo is keyed by — the pre-BEAN-AR-20260818-18 behaviour, kept for
    // callers that have nothing better. The production path goes through the four-argument form.
    return validate(announceSlot, announceSlot, ebHash, closure);
  }

  @Override
  public EbFoldingBlockSink.Verdict validate(
      long announceSlot, long certifySlot, byte[] ebHash, List<byte[]> closure) {
    String key = HexFormat.of().formatHex(ebHash);
    if (foldMemo.containsKey(key)) {
      // The sibling fold sink already validated this EB as FOLD — route identically rather than
      // re-validating against the state its fold just advanced.
      return EbFoldingBlockSink.Verdict.FOLD;
    }
    UnjudgedMemo unjudged = unjudgedMemo.get(key);
    if (unjudged != null && unjudged.certifySlot() == certifySlot) {
      // A sibling fold sink of the same CertRB: the first consultation could not judge it, and
      // re-validating here would read a UTxO its sibling already advanced (see unjudgedMemo).
      return unjudged.verdict();
    }
    EbFoldingBlockSink.Verdict verdict =
        computeVerdict(
            announceSlot, ebHash, closure, null, true, Math.max(announceSlot, certifySlot), null);
    if (verdict.decision() == EbFoldingBlockSink.Verdict.Decision.UNJUDGED_ACCOUNT_STATE_AHEAD) {
      unjudgedMemo.put(key, new UnjudgedMemo(certifySlot, verdict));
      pruneMemo(Math.max(announceSlot, certifySlot));
    }
    if (verdict.decision() == EbFoldingBlockSink.Verdict.Decision.FOLD) {
      // BEAN-AR-20260818-18: memoise by the CERTIFY slot — the slot at which this verdict joins the
      // applied chain. The announce slot is up to MIN_CERTIFICATION_GAP slots EARLIER, so a
      // rollback
      // into the announce→certify window unwound the fold and the reuse marks while leaving the
      // memo
      // in place; fork B's certifying RB then hit it and folded without re-validation. certifySlot
      // is never below announceSlot on the production path, but max() keeps the invariant local.
      long memoAt = Math.max(announceSlot, certifySlot);
      foldMemo.put(key, memoAt);
      pruneMemo(memoAt);
    }
    return verdict;
  }

  /** How many closure entries have been skipped as undecodable (P2c — a divergence signal). */
  public long undecodableSkips() {
    return undecodableSkips.get();
  }

  /**
   * The announcer's ledger bundle for a vote: the announcing RB's UTxO handle together with the
   * protocol parameters, certificate state, governance state and reward accounts the closure must
   * be judged under. Certificate, reward, parameter and proposal views may fall back to live
   * suppliers. The epoch-qualified hard-fork and enacted views retain captured nulls: a withheld
   * boundary view must never be replaced with a later epoch's live view.
   */
  public record AnnouncerLedger(
      LedgerHandle utxo,
      ProtocolParams pparams,
      CertState certState,
      GovState govState,
      RewardAccountView rewardAccounts,
      LedgerValidator.HardForkBase hardForkBase,
      LedgerValidator.EnactedGovView enactedGovView) {
    public AnnouncerLedger(
        LedgerHandle utxo,
        ProtocolParams pparams,
        CertState certState,
        GovState govState,
        RewardAccountView rewardAccounts) {
      this(utxo, pparams, certState, govState, rewardAccounts, null, null);
    }
  }

  private java.util.function.LongFunction<LedgerValidator.HardForkBase> hardForkBase = slot -> null;
  private java.util.function.LongFunction<LedgerValidator.EnactedGovView> enactedGovView = slot -> null;

  /** Share the RB validator's epoch-qualified governance context, captured at announce time. */
  public void setGovernanceContextSources(
      java.util.function.LongFunction<LedgerValidator.HardForkBase> hardForkBase,
      java.util.function.LongFunction<LedgerValidator.EnactedGovView> enactedGovView) {
    this.hardForkBase = Objects.requireNonNull(hardForkBase);
    this.enactedGovView = Objects.requireNonNull(enactedGovView);
  }

  /**
   * The supplier's current handle: the ledger a vote is checked against when the caller has not
   * pinned one. Production wires the supplier to the selected fork. The producer calls this once
   * while that fork is still the announcing RB — and that call also pins the announcer's protocol
   * parameters and governance state beside the handle (LEI35-1), so the delayed closure check
   * judges the closure under the announcing RB's rules rather than the moved tip's. A handle the
   * gate never pinned (synthetic test handles) falls back to the live suppliers.
   */
  public LedgerHandle liveBaseForVote() {
    LedgerHandle handle = liveBase == null ? null : liveBase.get();
    if (handle != null) {
      pinAnnouncerViews(handle, handle.slot());
    }
    return handle;
  }

  /**
   * The exact-point source for {@link #exactBaseForVote}: the sink's {@code handleAt}. Null until
   * wired; an unwired gate offers no exact base (the vote-time check then does not run).
   */
  private volatile java.util.function.Function<LedgerPoint, Optional<LedgerHandle>> exactBase;

  /**
   * Trackers whose applied point must equal the announcer before {@link #exactBaseForVote} offers a
   * handle (σ, governance). Production wires both; an empty list adds no readiness condition.
   */
  private volatile List<Supplier<Optional<LedgerPoint>>> appliedTrackers = List.of();

  /** Wire the trackers that must have applied the announcer point (copied). */
  public void setAppliedTrackers(List<Supplier<Optional<LedgerPoint>>> trackers) {
    this.appliedTrackers = trackers == null ? List.of() : List.copyOf(trackers);
  }

  /**
   * The chain point the account and certificate state has been folded to — the state {@link
   * #rewardAccounts} and {@link #certState} read. Production wires {@code
   * LedgerStateTracker::appliedPointLockFree}, the tracker that backs both views. Null: unwired,
   * and every fold-path verdict is judged as before.
   *
   * <p><b>Why the fold path needs it.</b> Those two views are LIVE: they are not pinned to the
   * certifying RB's parent (see {@link #pinAnnouncerViews}). In the live follow that is the same
   * thing, because the σ tracker is the LAST sink of the fan-out (UTxO, governance, enactors, σ),
   * so at every Gate B consultation for a CertRB at slot {@code s} it has applied the parent, a
   * point below {@code s}. A boot is different: {@code FromGenesisCertStateReplay} re-folds the
   * tracker to the chain-store tip and {@code SettledSinkReplay} then replays older CertRBs through
   * this gate. Their account-dependent rules were then judged against TIP accounts (magic-164,
   * 2026-11-02: a direct deposit into an account a LATER block deregistered became a false {@code
   * DirectDepositAccountsMissing} DISAGREEMENT). A tracker at or past {@code s} has, by
   * construction, applied a block at or after the one being judged, so its state is not the parent
   * state; see {@link #accountStateAheadOf}.
   */
  private volatile Supplier<Optional<LedgerPoint>> accountStateApplied;

  /** Wire the applied point of the account/certificate state source (see the field doc). */
  public void setAccountStateApplied(Supplier<Optional<LedgerPoint>> applied) {
    this.accountStateApplied = applied;
  }

  /** An unjudged verdict, kept for the sibling fold sinks of the SAME certifying RB. */
  private record UnjudgedMemo(long certifySlot, EbFoldingBlockSink.Verdict verdict) {}

  /**
   * EB hash (hex) → the {@link EbFoldingBlockSink.Verdict.Decision#UNJUDGED_ACCOUNT_STATE_AHEAD}
   * verdict computed for it, with the certify slot it was computed at.
   *
   * <p>It exists for the reason {@link #foldMemo} does. The UTxO wrapper consults the gate first
   * and folds the closure; the governance and σ wrappers then consult it again for the same CertRB.
   * Recomputing there judges the closure against a UTxO that already spent its inputs, and on a tx
   * that touches no account state that is a {@code BadInputsUTxO} DISAGREEMENT — a different kind
   * from the first consultation's, so the per-(CertRB, kind) dedup would not absorb it. Served only
   * for the exact certify slot it was computed at, invalidated by {@link #rollbackTo} and pruned by
   * slot age like {@link #foldMemo}.
   */
  private final Map<String, UnjudgedMemo> unjudgedMemo = new ConcurrentHashMap<>();

  /** Wire the exact-point ledger source (production: {@code MultiForkUtxoSink::handleAt}). */
  public void setExactBase(
      java.util.function.Function<LedgerPoint, Optional<LedgerHandle>> exactBase) {
    this.exactBase = exactBase;
  }

  /**
   * The ledger state AT the announcing RB ({@code announceSlot}, {@code rbHash}), or null while the
   * sink has not folded that exact block (or is on another fork). Never falls back to the selected
   * tip: that fallback is what made the vote-time check judge against the PARENT state. Pins the
   * announcer's parameter views beside the handle, as {@link #liveBaseForVote()} does.
   */
  public LedgerHandle exactBaseForVote(long announceSlot, byte[] rbHash) {
    java.util.function.Function<LedgerPoint, Optional<LedgerHandle>> source = exactBase;
    if (source == null || rbHash == null) {
      return null;
    }
    // The follow fan-out folds the UTxO first and governance and the σ tracker later, so the exact
    // UTxO handle can exist while protocol parameters, governance and certificate/reward state are
    // still the PARENT's (live reads). Pairing them would judge post-RB UTxO under pre-RB rules.
    // Not ready until every wired tracker has applied exactly this point.
    LedgerPoint announcer = new LedgerPoint(announceSlot, rbHash);
    for (Supplier<Optional<LedgerPoint>> tracker : appliedTrackers) {
      Optional<LedgerPoint> applied;
      try {
        applied = tracker.get();
      } catch (RuntimeException unreadable) {
        return null;
      }
      if (applied == null || applied.isEmpty() || !applied.get().equals(announcer)) {
        return null;
      }
    }
    LedgerHandle handle = source.apply(new LedgerPoint(announceSlot, rbHash)).orElse(null);
    if (handle != null) {
      pinAnnouncerViews(handle, announceSlot);
    }
    return handle;
  }

  /**
   * LEI35-1: snapshot the announcer's parameter views beside {@code handle}. Protocol parameters
   * and governance state are immutable values, so pinning them is exact; the certificate state
   * needs the closure's credential scope (known only at check time) and the reward accounts a
   * point-pinned read, so both stay unset here and fall back to the live sources until the tracker
   * threads point-pinned reads through. The capture map is bounded: each announce pins at most one
   * entry and the eldest entries are evicted.
   */
  private void pinAnnouncerViews(LedgerHandle handle, long announceSlot) {
    ProtocolParams pinnedPparams = null;
    GovState pinnedGov = null;
    try {
      pinnedPparams = protocolParams == null ? null : protocolParams.get();
    } catch (RuntimeException pinned) {
      // A failing supplier must not break the capture: the vote still checks under live views.
    }
    try {
      pinnedGov = govState == null ? null : govState.get();
    } catch (RuntimeException pinned) {
      // As above.
    }
    synchronized (announcerViews) {
      announcerViews.put(
          handle,
          new AnnouncerLedger(
              handle,
              pinnedPparams,
              null,
              pinnedGov,
              null,
              hardForkBase.apply(announceSlot),
              enactedGovView.apply(announceSlot)));
    }
  }

  /**
   * Vote-time entry point: phase-1-validate a closure the Leios producer is about to vote on.
   * {@link #validateForVote(long, byte[], List, LedgerHandle)} carries the announcing RB's ledger.
   * This overload reads {@code liveBase}.
   *
   * <p><b>Deliberately bypasses {@link #foldMemo} in both directions</b> — it neither reads nor
   * writes it:
   *
   * <ul>
   *   <li>reading it would serve a verdict computed for the fold-sink pairing's own reason (the σ
   *       sink must not re-validate against a base its sibling UTxO fold already advanced) to a
   *       caller with an entirely different base and timing, which is simply the wrong answer;
   *   <li>writing it would put a vote-time verdict into fold-routing state that {@link #rollbackTo}
   *       governs for the certified-fold cascade (BEAN-AR-20260818-18) and that a stale entry can
   *       bypass a park under {@link Mode#ENFORCE} (BEAN-AR-20260818-32) — a hazard this new caller
   *       has no business introducing.
   * </ul>
   *
   * <p>So this always recomputes, via {@link #computeVerdict}, same as a memo miss would.
   */
  public EbFoldingBlockSink.Verdict validateForVote(
      long announceSlot, byte[] ebHash, List<byte[]> closure) {
    return validateForVote(announceSlot, ebHash, closure, null);
  }

  /**
   * As {@link #validateForVote(long, byte[], List)}, against {@code announcerLedger} when it is
   * non-null. That handle is the selected fork captured while the tip was the announcing RB. A null
   * handle reads {@code liveBase}. The post-deadline sweep passes the capture so a ranking block
   * adopted after the vote cannot tombstone an input the announcer still holds. Still bypasses
   * {@link #foldMemo}.
   */
  public EbFoldingBlockSink.Verdict validateForVote(
      long announceSlot, byte[] ebHash, List<byte[]> closure, LedgerHandle announcerLedger) {
    // NO_CERTIFY_SLOT: the vote path never classifies a verdict as unjudged; it is unchanged.
    AtomicLong voteHits = new AtomicLong();
    try {
      return computeVerdict(
          announceSlot, ebHash, closure, announcerLedger, false, NO_CERTIFY_SLOT, voteHits);
    } finally {
      voteCacheHits.set(voteCacheHits.get() + voteHits.get());
    }
  }

  /**
   * Witness triples the shared {@link
   * com.zw3rk.bean.ledger.conway.WitnessVerificationCache} answered (no Ed25519 ran for them)
   * during the current thread's last {@link #validateForVote}, drained by {@link
   * #consumeVoteCacheHits}. Thread-local: concurrent votes on different threads each see their
   * own count.
   */
  private final ThreadLocal<Long> voteCacheHits = ThreadLocal.withInitial(() -> 0L);

  /**
   * The current thread's {@link #validateForVote} witness-cache hits, drained (reset to zero).
   * The producer reads this right after its vote-time check returns, on the same thread, to log
   * the vote-path line's {@code cacheHits=}.
   */
  public long consumeVoteCacheHits() {
    long hits = voteCacheHits.get();
    voteCacheHits.remove();
    return hits;
  }

  /** {@link #computeVerdict}'s "not the fold path": no account-state-ahead classification. */
  private static final long NO_CERTIFY_SLOT = -1;

  /**
   * Fork the live base and phase-1-validate the closure in EB order (the {@code applyEb} sequential
   * apply). A decodable tx that fails a ledger rule is the M9.2 threat → a non-FOLD verdict. An
   * undecodable entry is skipped only in the explicit synthetic profile; it fails a ledger-bearing
   * closure. The forked handles are immutable and discarded.
   *
   * @param certifySlot the certifying RB's slot on the fold path, or {@link #NO_CERTIFY_SLOT}. On
   *     the fold path a failure that depended on account/certificate state is classified {@link
   *     EbFoldingBlockSink.Verdict.Decision#UNJUDGED_ACCOUNT_STATE_AHEAD} when that state is
   *     already at or past this slot ({@link #accountStateAheadOf}).
   */
  private EbFoldingBlockSink.Verdict computeVerdict(
      long announceSlot,
      byte[] ebHash,
      List<byte[]> closure,
      LedgerHandle announcerLedger,
      boolean countMonitored,
      long certifySlot,
      AtomicLong voteHitsOut) {
    // The fold path passes null and reads liveBase, which that caller sampled before the CertRB.
    // A vote passes the announcer snapshot and must not fall through to the tip.
    LedgerHandle base =
        announcerLedger != null ? announcerLedger : (liveBase == null ? null : liveBase.get());
    if (base == null) {
      return ledgerBearing
          ? invalidVerdict("certified ledger-bearing EB has no live UTxO base")
          : EbFoldingBlockSink.Verdict.FOLD;
    }
    // Fold path only (a vote passes its announcer snapshot, or NO_CERTIFY_SLOT): is the live
    // account/certificate state already past this CertRB's parent? Sampled once, before the views
    // below are read, on the follow thread that is the only writer of that state.
    LedgerPoint accountStateAhead =
        announcerLedger == null && certifySlot != NO_CERTIFY_SLOT
            ? accountStateAheadOf(certifySlot)
            : null;
    // Bare validation over an O(1) fork of the live handle (the D1/harness convention): UTXO
    // inputs-exist (the double-spend check), UTXOW witnessing, value conservation. Layers are
    // stamped at the EB's anchoring slot but the fork is thrown away — only the accept/reject
    // matters.
    //
    // LEI35-1: the phase-1 views come from the announcing RB when they were pinned beside this
    // handle (liveBaseForVote at announce time); a handle the gate never pinned — synthetic test
    // handles and the fold path's null, which reads liveBase above — falls back to the live
    // suppliers, the pre-LEI35-1 posture.
    AnnouncerLedger pinned = announcerLedger == null ? null : announcerViews.get(announcerLedger);
    ProtocolParams livePparams =
        pinned != null && pinned.pparams() != null ? pinned.pparams() : protocolParams.get();
    // R3-S3-019: decode each closure entry once — shared by the projections below, the
    // accounts pass, and the fold. Undecodable entries record their error for the fold to
    // rethrow at the same index (the exact set apply() skips).
    List<Transaction> projected = new ArrayList<>(closure.size());
    DijkstraTx.DecodedTransaction[] decodedTxs = new DijkstraTx.DecodedTransaction[closure.size()];
    RuntimeException[] decodeErrors = new RuntimeException[closure.size()];
    for (int i = 0; i < closure.size(); i++) {
      try {
        DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeClosureEntry(closure.get(i));
        decodedTxs[i] = decoded;
        projected.addAll(DijkstraLedgerValidator.levelProjections(decoded));
      } catch (CborException
          | IllegalStateException
          | IllegalArgumentException
          | IndexOutOfBoundsException undecodable) {
        decodeErrors[i] = undecodable;
      }
    }
    CertState liveCertState =
        pinned != null && pinned.certState() != null
            ? pinned.certState()
            : certState == null
                ? null
                : certState.snapshot(
                    CertStateSource.credentialsFor(projected),
                    CertStateSource.poolIdsFor(projected));
    GovState liveGovState =
        pinned != null && pinned.govState() != null ? pinned.govState() : govState.get();
    RewardAccountView effectiveRewards =
        pinned != null && pinned.rewardAccounts() != null
            ? pinned.rewardAccounts()
            : rewardAccounts;
    if (ledgerBearing
        && (livePparams == null
            || networkId < 0
            || effectiveRewards == null
            || liveCertState == null
            || liveGovState == null)) {
      return invalidVerdict(
          "certified ledger-bearing EB is missing live phase-1 state"
              + " (pparams="
              + (livePparams != null)
              + ", networkId="
              + networkId
              + ", rewards="
              + (effectiveRewards != null)
              + ", cert="
              + (liveCertState != null)
              + ", governance="
              + (liveGovState != null)
              + ")");
    }
    // consensus#2581 (rc-2026w50): an EB must not reference a transaction whose serialized size
    // exceeds maxTxSize. The single-level Dijkstra fold charges fee/size through the bare Conway
    // applyTransaction, which omits the size rule (only the sub-transaction path prices it), so
    // judge the canonical standalone size here, once, for every decodable closure entry. The
    // measure mirrors the ledger's toCBORForSizeComputation: a fixed 3-element
    // [body, wits, aux/null] envelope over the preserved raw parts.
    if (ledgerBearing
        && livePparams != null
        && (livePparams.maxTxSizePresent() || livePparams.maxTxSize() > 0)) {
      for (int index = 0; index < decodedTxs.length; index++) {
        DijkstraTx.DecodedTransaction decoded = decodedTxs[index];
        if (decoded == null) {
          continue; // undecodable entries are judged by the fold below
        }
        long size =
            1L
                + (decoded.rawBody() == null ? 0L : decoded.rawBody().length)
                + (decoded.rawWitnessSet() == null ? 1L : decoded.rawWitnessSet().length)
                + (decoded.rawAuxiliaryData() == null ? 1L : decoded.rawAuxiliaryData().length);
        if (Long.compareUnsigned(size, livePparams.maxTxSize()) > 0) {
          return invalidVerdict(
              "certified EB "
                  + shortHex(ebHash)
                  + " closure entry "
                  + index
                  + " serialized size "
                  + size
                  + " exceeds maxTxSize "
                  + livePparams.maxTxSize());
        }
      }
    }
    LedgerHandleTxApplier applier =
        ledgerBearing
            ? new LedgerHandleTxApplier(
                announceSlot,
                livePparams,
                networkId,
                liveCertState,
                liveGovState,
                true,
                pinned != null ? pinned.hardForkBase() : hardForkBase.apply(announceSlot),
                pinned != null ? pinned.enactedGovView() : enactedGovView.apply(announceSlot))
            : new LedgerHandleTxApplier(announceSlot);
    // #204: the closure is a sequence, so reward accounts are threaded through it exactly as the
    // UTxO handle is — ONE atomic resolution of every account the closure withdraws from, plus an
    // overlay carrying each applied transaction's drains and registrations forward. Resolving live
    // state per transaction would let two closure transactions both "fully drain" the same account.
    applier.setRewardAccounts(effectiveRewards);
    withSchedule(applier);
    if (applier instanceof LedgerHandleTxApplier lha) {
      lha.beginAccountsPassForProjected(projected);
    } else {
      applier.beginAccountsPass(closure);
    }
    // B-EB-PARALLEL: verify every closure witness ahead of the sequential UTxO fold (Ed25519
    // and hashing are pure and stateless across txs) and hand the memo to the fold, which skips
    // only the now-redundant crypto. The fold below still runs every state-dependent check per
    // transaction, in EB order, so the first failure reported is exactly the sequential run's.
    Witnessing.BatchPreverify preverify = preverifyWitnesses(decodedTxs);
    if (voteHitsOut != null) {
      voteHitsOut.set(preverify.cacheHits());
    }
    try {
      return Witnessing.withPreverified(
          preverify.preverified(),
          () ->
              foldClosure(
                  applier,
                  base,
                  announceSlot,
                  ebHash,
                  closure,
                  decodedTxs,
                  decodeErrors,
                  accountStateAhead,
                  certifySlot));
    } finally {
      applier.endAccountsPass();
      if (countMonitored) {
        // NDC-A16: the count-first rules judged on this closure (the applier runs block-path).
        // AD44: keyed by the certify slot (as foldMemo), so rollbackTo can forget it.
        absorbMonitored(
            HexFormat.of().formatHex(ebHash), Math.max(announceSlot, certifySlot), applier);
      }
    }
  }

  /**
   * Collect every decodable closure entry's per-level witness pairs and verify them ahead of the
   * sequential fold, consulting the shared witness cache first.
   *
   * <p>Entries that failed to decode contribute nothing here — the fold reports them at their own
   * index, exactly as before. A transaction whose witness set the typed decoder defers likewise
   * contributes nothing: the fold re-derives it and reports the deferral. Either way the
   * pre-verify never changes which entry fails or why; it only lets the fold skip Ed25519 work
   * for triples that already verified.
   *
   * <p>Fans out to the worker pool at or above {@link #parallelThreshold()} closure entries
   * (kill-switch: {@link #PARALLEL_PROPERTY}); below it — or with the switch off — the same
   * cache-aware verify runs serially on this thread.
   */
  private static Witnessing.BatchPreverify preverifyWitnesses(
      DijkstraTx.DecodedTransaction[] decodedTxs) {
    List<Witnessing.TxWitnesses> pairs = new ArrayList<>();
    for (DijkstraTx.DecodedTransaction decoded : decodedTxs) {
      if (decoded == null) {
        continue;
      }
      try {
        pairs.addAll(DijkstraLedgerValidator.vkeyWitnessPairs(decoded));
      } catch (RuntimeException deferred) {
        // A witness-set novelty (or any decode-shape refusal) the fold reports itself.
      }
    }
    if (pairs.isEmpty()) {
      return new Witnessing.BatchPreverify(Witnessing.Preverified.empty(), 0, 0);
    }
    int closures = decodedTxs.length;
    boolean parallel = parallelEnabled() && closures >= parallelThreshold();
    return Witnessing.preverifyBatch(pairs, parallel);
  }

  /**
   * The closure fold itself — see {@link #computeVerdict}, which owns the account pass around it.
   * Each entry was decoded once up front: a recorded decode error is rethrown at its own index
   * (landing in the undecodable branch below, exactly as a fresh decode failure would), otherwise
   * the shared decoded transaction is applied.
   */
  private EbFoldingBlockSink.Verdict foldClosure(
      LedgerHandleTxApplier applier,
      LedgerHandle base,
      long announceSlot,
      byte[] ebHash,
      List<byte[]> closure,
      DijkstraTx.DecodedTransaction[] decodedTxs,
      RuntimeException[] decodeErrors,
      LedgerPoint accountStateAhead,
      long certifySlot) {
    LedgerHandle work = base;
    // Vote-path timers (default off): null unless a vote-time check opened a per-tx sink on THIS
    // thread, so the fold path pays one volatile read and a ThreadLocal miss per closure.
    VotePathTimers pathTimers = VotePathTimers.active();
    VotePathTimers.TxSink txSink = pathTimers == null ? null : pathTimers.currentTxSink();
    for (int index = 0; index < closure.size(); index++) {
      byte[] txBytes = closure.get(index);
      long txStartNanos = txSink == null ? 0L : System.nanoTime();
      try {
        if (applier instanceof LedgerHandleTxApplier lha) {
          RuntimeException decodeError = decodeErrors[index];
          if (decodeError != null) {
            throw decodeError;
          }
          work = lha.applyDecoded(work, decodedTxs[index]);
        } else {
          work = applier.apply(work, txBytes);
        }
        if (txSink != null) {
          txSink.add(System.nanoTime() - txStartNanos);
        }
      } catch (ValidationException invalid) {
        // The threat: a decodable tx that violates a phase-1 rule (double-spend / bad witness / …).
        String reason =
            "certified EB "
                + shortHex(ebHash)
                + " (announce slot "
                + announceSlot
                + ") carries a tx that fails phase-1: "
                + invalid.getMessage();
        // Measurement only, on the failure path only: `work` is EXACTLY the handle this
        // transaction was judged against (apply() throws before it returns a successor), so the
        // 3-state read below reports the state validation actually saw, including the spends of
        // the closure entries already applied ahead of this one.
        String detail = failureDetail(work, index, closure.size(), invalid);
        // E48 (recorded semantics, owner-delegated decision 2026-11-10): this check deliberately
        // precedes the mode switch below, so the ahead-state case folds under ENFORCE as well as
        // MONITOR; it does not take ENFORCE's bounded park. The fold path never decides: a valid
        // quorum certificate means the network adopted the closure (upstream applies a certified
        // closure with ValidateNone, Shelley/Ledger/Leios.hs:209-251), so parking would fork bean
        // off the network and the DISAGREEMENT counts stay the monitor. What would shrink the
        // UNJUDGED count is point-pinned account reads at the announcing RB (LedgerStateTracker
        // .lookupAt / .certStateAt, which AnnouncerLedger's null fields leave unset); journal
        // depth is k, so a boot replay older than k stays unpinnable and stays unjudged.
        if (accountStateAhead != null && failedAnAccountStateRule(decodedTxs[index], invalid)) {
          // The rule this tx failed read account/certificate state that has already folded a
          // block at or after this CertRB: the verdict is about another ledger instant, so it is
          // neither an agreement nor a disagreement. See #accountStateApplied.
          return EbFoldingBlockSink.Verdict.unjudgedAccountStateAhead(
              reason,
              detail
                  + " accounts-at="
                  + accountStateAhead.slot()
                  + "/"
                  + shortHex(accountStateAhead.hash())
                  + " certified-at="
                  + certifySlot);
        }
        return mode == Mode.ENFORCE
            ? EbFoldingBlockSink.Verdict.park(reason, detail)
            : EbFoldingBlockSink.Verdict.bodyOnly(reason, detail);
      } catch (CborException
          | IllegalStateException
          | IllegalArgumentException
          | IndexOutOfBoundsException undecodable) {
        if (ledgerBearing) {
          return invalidVerdict(
              "certified ledger-bearing EB "
                  + shortHex(ebHash)
                  + " contains undecodable closure entry "
                  + index
                  + " ("
                  + undecodable.getClass().getSimpleName()
                  + ")");
        }
        // P2c — the DEFINED decode failures only. Not a closure transaction this generation
        // reads: malformed CBOR, a mempool envelope where W42 requires a block_transaction, or a
        // truncated item. Skip it in the synthetic profile, exactly as the live fold skips a
        // payload it cannot apply. A W42 is_valid=false entry is a block_transaction and is not
        // this case: it validates and applies as collateral only. Anything else — a storage fault,
        // an NPE, a programming error — PROPAGATES instead of being swallowed as "undecodable".
        long n = undecodableSkips.incrementAndGet();
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "🌿 Leios Gate B: skipping closure entry %d of certified EB %s (announce slot %d) —"
                    + " not"
                    + " a standalone Dijkstra transaction [%s: %s] (%d skipped this run)",
                index,
                shortHex(ebHash),
                announceSlot,
                undecodable.getClass().getSimpleName(),
                undecodable.getMessage(),
                n));
      }
    }
    return EbFoldingBlockSink.Verdict.FOLD;
  }

  /**
   * The compact measurement attached to a phase-1 refusal: which closure entry failed, plus — when
   * the failure is {@code BadInputsUTxO} — whether each missing input is a tombstone (bean already
   * spent it, so this is bean's false-reject) or absent (no record on bean's chain). See {@link
   * MissingInputStates}. Never logs a transaction body; a closure runs to thousands of entries.
   */
  private static String failureDetail(
      LedgerHandle work, int index, int closureSize, ValidationException invalid) {
    String where = "entry=" + index + "/" + closureSize;
    String states = MissingInputStates.classify(work, invalid).render();
    return states.isEmpty() ? where : where + " " + states;
  }

  /**
   * The account/certificate state's applied point when it is at or past {@code certifySlot}, else
   * null (behind it, unwired, empty, or unreadable: judge as before).
   *
   * <p>Reliable in the one direction that matters. The tracker's point is published at each block
   * commit and rollback; a point at slot {@code >= certifySlot} means a block at or after the
   * CertRB being judged has been folded into the views (on this chain or another fork), so they
   * cannot be the CertRB parent's state. A point below {@code certifySlot} is the live-follow case
   * (σ is the last sink of the fan-out) and keeps today's verdicts and DISAGREEMENTs.
   */
  private LedgerPoint accountStateAheadOf(long certifySlot) {
    Supplier<Optional<LedgerPoint>> source = accountStateApplied;
    if (source == null) {
      return null;
    }
    Optional<LedgerPoint> applied;
    try {
      applied = source.get();
    } catch (RuntimeException unreadable) {
      return null;
    }
    if (applied == null || applied.isEmpty()) {
      return null;
    }
    return applied.get().slot() >= certifySlot ? applied.get() : null;
  }

  /**
   * Whether {@code invalid}, raised by {@code decoded}, is a rule that reads the live account /
   * certificate / governance views — the views that are ahead. <b>An explicit allow-list keyed on
   * the failing rule</b>, never on what the transaction merely carries: a withdrawal-bearing
   * transaction that fails its witnesses, fee, size or validity interval fails those against the
   * UTxO, the parameters and the slot, whatever the account state, so it stays a DISAGREEMENT.
   * Every rule not named here stays a DISAGREEMENT too, {@code BadInputsUTxO} included.
   *
   * <p>Governance-state rules are listed although the signal is the σ tracker's point: the boot
   * rebuild ({@code FromGenesisCertStateReplay}) re-folds governance and σ together, so a σ tracker
   * ahead of the CertRB comes with a governance state ahead of it as well.
   */
  static boolean failedAnAccountStateRule(
      DijkstraTx.DecodedTransaction decoded, ValidationException invalid) {
    ConwayApplyTxErr structured = invalid.structuredError().orElse(null);
    if (structured != null) {
      return switch (structured) {
        // Withdrawals: registration of the withdrawn-from account, its balance (drain / subtract
        // rule) and its DRep delegation are reward-account state.
        case ConwayApplyTxErr.WithdrawalsMissingAccounts ignored -> true;
        case ConwayApplyTxErr.IncompleteWithdrawals ignored -> true;
        case ConwayApplyTxErr.ExceededBalancesInWithdrawals ignored -> true;
        case ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep ignored -> true;
        // DELEG / POOL: whether a stake credential, pool or VRF key is already registered, a
        // deregistered account's remaining balance, and a refund against the recorded deposit
        // are certificate state.
        case ConwayApplyTxErr.StakeKeyAlreadyRegistered ignored -> true;
        case ConwayApplyTxErr.StakeKeyNotRegistered ignored -> true;
        case ConwayApplyTxErr.StakeKeyNonZeroBalance ignored -> true;
        case ConwayApplyTxErr.DelegDepositMismatch ignored -> true;
        case ConwayApplyTxErr.DelegateeStakePoolNotRegistered ignored -> true;
        case ConwayApplyTxErr.DelegateeDRepNotRegistered ignored -> true;
        case ConwayApplyTxErr.PoolNotRegistered ignored -> true;
        case ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered ignored -> true;
        // GOVCERT: DRep registration membership; committee membership and resignation.
        case ConwayApplyTxErr.DRepAlreadyRegistered ignored -> true;
        case ConwayApplyTxErr.DRepNotRegistered ignored -> true;
        case ConwayApplyTxErr.UnknownCommitteeMember ignored -> true;
        case ConwayApplyTxErr.CommitteeHasPreviouslyResigned ignored -> true;
        // GOV: proposals and votes are judged against the proposal set, the enacted roots, the
        // constitution, the committee, the registered voters and the registered return accounts.
        case ConwayApplyTxErr.GovActionsDoNotExist ignored -> true;
        case ConwayApplyTxErr.VotersDoNotExist ignored -> true;
        case ConwayApplyTxErr.DisallowedVoters ignored -> true;
        case ConwayApplyTxErr.VotingOnExpiredActions ignored -> true;
        case ConwayApplyTxErr.UnelectedCommitteeVoters ignored -> true;
        case ConwayApplyTxErr.InvalidPrevGovActionId ignored -> true;
        case ConwayApplyTxErr.ProposalCantFollow ignored -> true;
        case ConwayApplyTxErr.InvalidGuardrailsScriptHash ignored -> true;
        case ConwayApplyTxErr.ProposalReturnAccountDoesNotExist ignored -> true;
        case ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist ignored -> true;
        // The declared current treasury value is compared with the ledger's treasury.
        case ConwayApplyTxErr.TreasuryValueMismatch ignored -> true;
        // Conservation reads account/certificate state only through the terms named there.
        case ConwayApplyTxErr.ValueNotConserved ignored -> carriesStateDependentValue(decoded);
        default -> false;
      };
    }
    // The Dijkstra ENTITIES / account rules carry no structured form; their messages name the
    // upstream predicate failure, which is what is matched (DijkstraLedgerValidator).
    String message = invalid.getMessage() == null ? "" : invalid.getMessage();
    for (String rule : DIJKSTRA_ACCOUNT_STATE_RULES) {
      if (message.contains(rule)) {
        return true;
      }
    }
    return (message.startsWith("aggregate value not conserved")
            || message.startsWith("aggregate value created"))
        && carriesStateDependentValue(decoded);
  }

  /**
   * The Dijkstra account / governance rules {@code DijkstraLedgerValidator} raises without a
   * structured error, by the text its message carries.
   */
  private static final List<String> DIJKSTRA_ACCOUNT_STATE_RULES =
      List.of(
          // ENTITIES: a direct deposit's payee must be a registered account.
          "DirectDepositAccountsMissing",
          // Keys 26/27: the bound account must be registered, and its balance within the bound.
          "account_balance_intervals binds an unregistered account",
          "account_balance_intervals bound violated",
          // ENTITIES: withdrawals against the accounts before the hierarchy, and their balances.
          "SubWithdrawalAccountsMissing",
          "WithdrawalAccountsMissingFromOriginal",
          "WithdrawalAmountsExceedingOriginalBalance",
          // A vote names a proposal the governance state must hold.
          "governance action does not exist");

  /**
   * Whether value conservation for {@code decoded} has a term that depends on account or
   * certificate state: a withdrawal (from an account whose state is judged), a certificate (a
   * refund is checked against the recorded deposit, and a pool's deposit depends on whether it is
   * already registered), a direct deposit, or a proposal deposit. Without any of them the conserved
   * quantities are inputs, outputs, fee and mint, which the UTxO alone decides. Unreadable levels
   * answer false — the verdict is then judged as before.
   */
  static boolean carriesStateDependentValue(DijkstraTx.DecodedTransaction decoded) {
    if (decoded == null) {
      return false;
    }
    try {
      List<DijkstraTransaction> bodies = new ArrayList<>();
      for (SubTransaction sub : decoded.body().subTransactionsDecoded().orElse(List.of())) {
        bodies.add(sub.body());
      }
      bodies.add(decoded.body());
      for (DijkstraTransaction body : bodies) {
        if (body.directDeposits().isPresent()) {
          return true;
        }
      }
      for (Transaction level : DijkstraLedgerValidator.levelProjections(decoded)) {
        if (!level.certificates().certs().isEmpty()
            || level.withdrawals() != 0
            || !level.withdrawalEntries().isEmpty()
            || !level.directDeposits().isEmpty()
            || !level.governanceProposals().isEmpty()) {
          return true;
        }
      }
      return false;
    } catch (RuntimeException unreadable) {
      return false;
    }
  }

  private EbFoldingBlockSink.Verdict invalidVerdict(String reason) {
    return mode == Mode.ENFORCE
        ? EbFoldingBlockSink.Verdict.park(reason)
        : EbFoldingBlockSink.Verdict.bodyOnly(reason);
  }

  /**
   * BEAN-AR-20260818-32 — drop every memoised verdict at or above the rollback point.
   *
   * <p>The memo is keyed by EB hash alone, so nothing in the key ties a verdict to the UTxO base it
   * was computed against; slot-age pruning alone let a rollback-and-re-advance re-present the same
   * EB and be served the pre-reorg answer. Harmless under MONITOR, a park-bypass under ENFORCE on a
   * net with documented equal-height races.
   *
   * <p>BEAN-AR-20260818-18: the value compared here is the <b>certify</b> slot (see {@link
   * #validate(long, long, byte[], java.util.List)}) — the slot the verdict joined the applied chain
   * at. Comparing the announce slot left a window the width of the announce→certify gap in which a
   * rollback unwound the fold but not the memo.
   *
   * <p>Invalidating on rollback rather than binding the base hash into the key is deliberate: the
   * memo exists precisely because the sigma wrapper consults the gate AFTER the UTxO fold has spent
   * the EB's inputs, so re-validating against the then-current base false-rejects (the P2d note
   * above — memoising the other verdicts caused exactly that cascade). Dropping stale entries keeps
   * that protection for the entries that are still live.
   */
  @Override
  public void rollbackTo(long slot) {
    foldMemo.values().removeIf(announceSlot -> announceSlot >= slot);
    // AD44: a re-presented EB is re-judged on the new fork; its totals must be counted again.
    countedClosures.values().removeIf(at -> at >= slot);
    unjudgedMemo.values().removeIf(memo -> memo.certifySlot() >= slot);
  }

  /**
   * Test seam: memoise a FOLD verdict directly (BEAN-AR-20260818-32). {@code certifySlot} is the
   * slot the verdict joined the applied chain at — what {@link #rollbackTo} compares against.
   */
  void memoiseForTest(String ebHashHex, long certifySlot) {
    foldMemo.put(ebHashHex, certifySlot);
  }

  /** Test seam: how many verdicts are memoised. */
  int memoSizeForTest() {
    return foldMemo.size();
  }

  /** Test seam: whether a verdict is still memoised. */
  boolean memoContainsForTest(String ebHashHex) {
    return foldMemo.containsKey(ebHashHex);
  }

  private void pruneMemo(long nowSlot) {
    foldMemo.values().removeIf(at -> nowSlot - at > MEMO_RETENTION_SLOTS);
    countedClosures.values().removeIf(at -> nowSlot - at > MEMO_RETENTION_SLOTS);
    unjudgedMemo.values().removeIf(memo -> nowSlot - memo.certifySlot() > MEMO_RETENTION_SLOTS);
  }

  private static String shortHex(byte[] b) {
    if (b == null) {
      return "null";
    }
    String h = HexFormat.of().formatHex(b);
    return h.substring(0, Math.min(12, h.length()));
  }
}
