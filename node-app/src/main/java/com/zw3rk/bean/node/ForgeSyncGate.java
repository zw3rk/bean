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

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.consensus.peras.PerasChainOrder;
import com.zw3rk.bean.consensus.peras.WeightedSelectView;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;

/**
 * The producer's <b>caught-up gate</b>: a pool may lead a slot only when bean's adopted ChainDb tip
 * is level with the network. Forging on a tip that lags the network produces a block that is born a
 * height-tie and loses the fork-choice race — exactly the orphans seen while the node was still
 * catching up after a re-fold. cardano-node has the same rule: it does not lead unless it is at the
 * chain tip.
 *
 * <p>The network tip is the best tip a peer has announced over ChainSync ({@code
 * rollForward.tip()}, observed by {@link MultiPeerFollower} and published on {@link
 * LiveEpochNonce}). The caller clamps it to the wall-clock slot before calling here, so a peer that
 * lies with a future-slot tip cannot suppress our forging beyond "we are behind wall-clock". On an
 * <em>active</em> chain bean's honest tip is itself within a few slots of wall-clock, so the clamp
 * already neutralises a liar there. The residual exposure is narrow: a peer that
 * <em>continuously</em> announces a tip near wall-clock during a genuine quiet stretch (when bean's
 * honest tip is legitimately &gt; {@link #MAX_SLOTS_BEHIND} behind wall-clock) could suppress a
 * gap-ending forge — a missed slot, never a bad block. The robust refinement (follow-up) is to gate
 * on the best <em>validated</em> candidate-chain tip ({@code MultiPeerSelection} / {@code
 * registry.candidateTips()}), which a liar's unvalidatable headers can't inflate, rather than any
 * announced tip.
 *
 * <p><b>Fail-open.</b> An unknown network tip (no announcement yet) never blocks forging — the gate
 * only adds a skip when there is positive evidence bean is behind. So a broken/empty tip signal
 * degrades to today's always-forge behaviour rather than stalling production.
 *
 * <p><b>Wall-clock liveness backstop (#68).</b> The announced network tip is a <em>running max</em>
 * ({@link LiveEpochNonce#observeNetworkTip}); when the follow stalls, no fresh RollForward arrives
 * and that max <em>freezes</em> — at the 4400466 wedge it froze at bean's own tip, so {@code
 * networkTip - beanTip = 0} read as "caught up" and bean forged on a 404-slot-stale tip (an instant
 * orphan that then wedged the node). A frozen max is indistinguishable from "level with the
 * network" on the announced-tip axis alone. So the gate adds a second, independent axis: if the
 * announcement is <em>stale</em> (no fresh RollForward — the follow is blind) <b>and</b> bean's tip
 * trails <em>wall-clock</em> by more than {@link #MAX_SLOTS_BEHIND_WALLCLOCK}, we refuse to lead. A
 * <em>fresh</em> signal at the same tip means the network genuinely is there (a real quiet stretch,
 * follow alive) and we still lead — so the backstop only fires when we are provably blind.
 *
 * <p><b>FORGE-3.</b> That wall-clock backstop is additionally gated on the validated
 * peer-ahead-by-height signal ({@link #behindNetworkByHeight}): on a low-density net
 * (leios/magic-164: f=0.05, 70-180 s gaps) the signal legitimately goes stale between blocks and a
 * current head is legitimately far behind wall-clock even when it IS the true tip, so a stale
 * signal + wall-clock lag with <em>no peer ahead</em> is a normal gap, not a blind follow — bean
 * must still forge. The backstop fires only when a validated peer really is two or more blocks
 * higher (one above is a fair slot battle our forge can still win), mirroring the #177
 * recalibration of the {@link LegacySkip#TIP_TOO_STALE} floor.
 */
public final class ForgeSyncGate {

  /**
   * A pool may lead only when its adopted tip is within this many slots of the network tip. Chosen
   * well above the steady-state follow gap (bean adopts an announced block within ~1–2 slots, so
   * the healthy gap is ~0) and well below a catch-up / multi-block-behind hole (the observed orphan
   * was 142 slots behind), while tolerating the rare reorg that leaves the running-max network tip
   * briefly stale. Package-visible so tests and the producer share one value.
   */
  static final long MAX_SLOTS_BEHIND = 50;

  /**
   * The liveness backstop tolerance: when the network-tip signal is stale, a pool may lead only if
   * its tip is within this many slots of <em>wall-clock</em>. Larger than {@link #MAX_SLOTS_BEHIND}
   * — a healthy tip already trails wall-clock by roughly one block interval (~20–40 slots on
   * Preview) plus reorg jitter, so this must clear that to avoid spurious skips — yet far below a
   * stall (the 4400466 wedge sat 404 slots behind wall-clock). A genuine network-wide quiet stretch
   * longer than this with no peer announcement yields a skipped slot, never a born-orphan.
   */
  static final long MAX_SLOTS_BEHIND_WALLCLOCK = 90;

  /**
   * #137 default {@code K}: a tip more than this many slots behind wall-clock is too stale to forge
   * — a guaranteed orphan on an active chain. Configurable via {@code --forge-max-slots-behind}.
   * ~45 separates the live forge-on-fork orphans (62–87 behind) from the landings (3–17). See
   * event-driven-forge-veto.md §Tuning.
   */
  static final long FORGE_MAX_SLOTS_BEHIND_WALLCLOCK = 45;

  /**
   * The default stale-tip probability bound (veto redesign 2026-11-28): a tip {@code L} slots
   * behind wall-clock is veto-eligible only when P(no block in L slots) = (1−f)^L falls below this
   * bound, with f the chain's active-slot coefficient from genesis. At f=0.05 (leios/magic-164 and
   * mainnet) the derived threshold is 180 slots: P = 0.95^180 ≈ 1e-4. The old fixed K=45 sat inside
   * normal Poisson spacing on a low-density net (a block every ~22 s ⇒ 46+ idle slots are
   * ordinary), so it vetoed 76 adopted blocks in 40 h on darwin-2 (vetocompare 2026-11-28).
   */
  public static final double DEFAULT_STALE_TIP_P_BOUND = 1e-4;

  /**
   * The veto redesign's lag threshold: the smallest L with (1−f)^L &lt; {@code pBound} — i.e.
   * {@code ceil(ln(pBound) / ln(1−f))}. Derived from the chain's active-slot coefficient (never a
   * bean constant), so the false-veto rate is bounded on any network: a healthy tip trails
   * wall-clock by ~one block interval, and P(a gap this long with no block) is below the bound by
   * construction. For f=0.05 and the default bound that is 180 slots.
   *
   * <p><b>Fail-open.</b> A non-positive (or ≥1) density or bound — misconfiguration, or an
   * unparseable genesis value — returns {@link Long#MAX_VALUE}, so the lag axis never vetoes and
   * only the peer-tip-ahead evidence can skip a slot.
   *
   * @param activeSlotsPerSecond the chain's active-slot coefficient f (0,1]
   * @param pBound the veto-eligibility probability bound (0,1)
   * @return the lag threshold in slots, or {@link Long#MAX_VALUE} when the inputs are degenerate
   */
  public static long staleTipLagThreshold(double activeSlotsPerSecond, double pBound) {
    if (!(activeSlotsPerSecond > 0.0)
        || activeSlotsPerSecond > 1.0
        || !(pBound > 0.0)
        || !(pBound < 1.0)) {
      return Long.MAX_VALUE; // degenerate density/bound ⇒ lag axis never vetoes (fail-open)
    }
    double threshold = Math.log(pBound) / Math.log1p(-activeSlotsPerSecond);
    if (!(threshold >= 0.0) || threshold >= (double) Long.MAX_VALUE) {
      return Long.MAX_VALUE;
    }
    return (long) Math.ceil(threshold);
  }

  /**
   * P(no block in {@code lagSlots} slots) = (1−f)^{@code lagSlots}: the monitor-log field that
   * shows how implausible the observed gap is under the chain's own density. {@link Double#NaN}
   * when the inputs are degenerate (no tip, or a non-positive density).
   */
  public static double noBlockProbability(long lagSlots, double activeSlotsPerSecond) {
    if (lagSlots < 0 || !(activeSlotsPerSecond > 0.0) || !(activeSlotsPerSecond <= 1.0)) {
      return Double.NaN;
    }
    return Math.pow(1.0 - activeSlotsPerSecond, (double) lagSlots);
  }

  /**
   * The effective stale-tip lag threshold for one producer: an explicit {@code
   * --forge-max-slots-behind} (CLI or env) wins verbatim — the operator override — otherwise the
   * threshold is derived from the chain's active-slot coefficient and the configured probability
   * bound ({@link #staleTipLagThreshold}). "Default to protocol parameters, keep overrides": a
   * default boot on any net gets the Poisson bound for its own f; an operator who measured their
   * net keeps a hand-set K.
   *
   * @param configuredK the parsed {@code --forge-max-slots-behind} value
   * @param configuredExplicitly whether the operator set it (else the default is just the unset
   *     sentinel — it must not shadow the derived threshold)
   * @param activeSlotsPerSecond the chain's active-slot coefficient f from genesis
   * @param pBound the configured probability bound
   */
  public static long resolveStaleTipThreshold(
      long configuredK, boolean configuredExplicitly, double activeSlotsPerSecond, double pBound) {
    if (configuredExplicitly) {
      return configuredK;
    }
    return staleTipLagThreshold(activeSlotsPerSecond, pBound);
  }

  private ForgeSyncGate() {}

  /**
   * The robust fork-choice gate (the validated-candidate refinement the class doc promised): bean
   * may lead only when its adopted tip is <em>at most one block behind the best validated
   * cross-peer candidate chain</em>. Unlike {@link #caughtUp} — which trusts an announced tip
   * <em>slot</em> and so passes when bean sits a block or two behind on a fork (the slot gap is
   * within {@link #MAX_SLOTS_BEHIND}) — this compares block <em>height</em> against chains {@link
   * MultiPeerFollower} has actually <em>validated</em>. A peer cannot inflate it with unvalidatable
   * headers. Being <em>two or more</em> blocks behind a validated chain means forging here builds a
   * strictly shorter chain that cannot win — a born-orphan on the losing fork (the height-battle
   * orphans root-caused in #101). Being exactly one behind is a fair slot battle instead: the
   * forged block reaches the peer's height and may still win the Praos tiebreak (Leios slot
   * 3819712: peer 170758 pending while our tip was 170757 — we forged our own 170758 and won it),
   * so a one-behind peer never vetoes. The tiebreak is the restricted VRF window (maxDist 5): only
   * a peer block within a few slots of our slot is a winnable battle; upstream forges either way,
   * and so do we.
   *
   * <p><b>Fail-open.</b> When no validated peer candidate is known ({@code Long.MIN_VALUE} — the
   * single-peer / sole-producer path), the gate never blocks: it degrades to today's behaviour
   * rather than stalling a devnet's only forger.
   *
   * @param ourBlockNo bean's adopted ChainDb tip block number, or a negative value if no tip yet
   * @param bestCandidateBlockNo the highest <em>validated</em> cross-peer candidate block number,
   *     or {@code Long.MIN_VALUE} if no peer candidate is known
   * @return true if bean is at most one block behind the best validated chain and may lead; false
   *     if a validated peer chain is two or more blocks higher (forging now would build a strictly
   *     shorter chain)
   */
  static boolean onBestValidatedChain(long ourBlockNo, long bestCandidateBlockNo) {
    if (bestCandidateBlockNo == Long.MIN_VALUE) {
      return true; // no validated peer candidate known ⇒ fail-open (sole producer / single-peer)
    }
    // One behind is a fair slot battle (our forge reaches the peer's height); two or more behind
    // builds a strictly shorter chain. Written against the candidate side so a huge ourBlockNo
    // cannot overflow.
    return ourBlockNo >= bestCandidateBlockNo - 1;
  }

  /**
   * P1.1 (#143): a torn-free snapshot of the best validated cross-peer candidate — the tip's Praos
   * {@link SelectView} <em>and</em> its identity hash, published TOGETHER (one immutable value in
   * one volatile reference) by {@code MultiPeerFollower} so the VRF-aware forge gate never reads a
   * mismatched (view, hash) pair. The gate VRF-tiebreaks bean's own tip against {@link #view()} at
   * equal height via {@link ChainOrder#preferCandidate}.
   */
  /**
   * Peras Wave P2: the normalized suffix boosts of our chain vs the best validated candidate (both
   * relative to their common anchor, as computed by the follower's selection tick), plus whether
   * the weighted comparison is active (snapshot non-empty AND normalization succeeded). {@link
   * #INACTIVE} (zero boosts, inactive) makes every weighted overload delegate to the legacy
   * raw-{@code blockNo} gate bit-for-bit — the {@code --peras}-off behaviour.
   *
   * @param ourBoost boost summed over our suffix after the common anchor
   * @param candBoost boost summed over the candidate suffix after the common anchor
   * @param active whether the weighted comparison is armed
   */
  public record WeightedBoosts(long ourBoost, long candBoost, boolean active, byte[] ourTipHash) {

    public WeightedBoosts {
      ourTipHash = ourTipHash == null ? null : ourTipHash.clone();
    }

    /** Legacy 3-arg form (no bound our-tip hash): the boosts apply to any tip. */
    public WeightedBoosts(long ourBoost, long candBoost, boolean active) {
      this(ourBoost, candBoost, active, null);
    }

    /** Legacy behaviour: no Peras weighting (the default with {@code --peras} off). */
    public static final WeightedBoosts INACTIVE = new WeightedBoosts(0L, 0L, false);

    /** Defensive copy of the bound our-tip hash (null when unbound). */
    @Override
    public byte[] ourTipHash() {
      return ourTipHash == null ? null : ourTipHash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof WeightedBoosts that
          && ourBoost == that.ourBoost
          && candBoost == that.candBoost
          && active == that.active
          && Arrays.equals(ourTipHash, that.ourTipHash);
    }

    @Override
    public int hashCode() {
      return 31 * Objects.hash(ourBoost, candBoost, active) + Arrays.hashCode(ourTipHash);
    }

    /**
     * Whether these boosts were computed against {@code tipHash}: true when unbound (null hash on
     * either side) or the hashes match. A stale bound boost (our tip advanced by forge/reorg since
     * publication) does not apply.
     */
    public boolean appliesToTip(byte[] tipHash) {
      return ourTipHash == null
          || tipHash == null
          || tipHash.length == 0
          || Arrays.equals(ourTipHash, tipHash);
    }

    /** This boosts if it applies to {@code tipHash}, else {@link #INACTIVE} (fail to legacy). */
    public WeightedBoosts forTip(byte[] tipHash) {
      return appliesToTip(tipHash) ? this : INACTIVE;
    }
  }

  /**
   * The follower's atomic forge-gate snapshot: the best validated candidate, its normalized boosts,
   * and the our-tip hash the boosts were computed against — published together in one volatile
   * reference so the forge gate never pairs a candidate with stale boosts from a different
   * anchor/tip. {@code ourTipHash} may be null (unbound; boosts then apply to any tip).
   */
  public record ForgeGateSnapshot(BestCandidateTip best, WeightedBoosts boosts, byte[] ourTipHash) {
    public ForgeGateSnapshot {
      Objects.requireNonNull(boosts, "boosts");
      ourTipHash = ourTipHash == null ? null : ourTipHash.clone();
    }

    @Override
    public byte[] ourTipHash() {
      return ourTipHash == null ? null : ourTipHash.clone();
    }

    /** The boosts bound to this snapshot's our-tip (INACTIVE when the tip has moved on). */
    public WeightedBoosts boostsForCurrentTip(byte[] currentTipHash) {
      if (ourTipHash != null
          && currentTipHash != null
          && currentTipHash.length != 0
          && !Arrays.equals(ourTipHash, currentTipHash)) {
        return WeightedBoosts.INACTIVE;
      }
      return boosts.forTip(currentTipHash);
    }
  }

  /** Saturating addition at {@link Long#MAX_VALUE} (never wraps negative or modulo 2^64). */
  public static long saturatingAdd(long a, long b) {
    long r = a + b;
    if (((a ^ r) & (b ^ r)) < 0) {
      return a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
    }
    return r;
  }

  /** Overflow/underflow-proof {@code cand >= our + 2} on unsigned totals. */
  public static boolean atLeastTwoHeavier(long candTotal, long ourTotal) {
    return Long.compareUnsigned(candTotal, ourTotal) > 0
        && Long.compareUnsigned(candTotal - ourTotal, 2L) >= 0;
  }

  public record BestCandidateTip(SelectView view, byte[] tipHash) {
    /**
     * Defensive copy: a record carrying {@code byte[]} must copy on the way in, so a caller
     * mutating its own array cannot rewrite a constructed value.
     */
    public BestCandidateTip {
      tipHash = tipHash.clone();
    }

    /** The candidate tip's identity hash (a defensive copy; safe to mutate). */
    @Override
    public byte[] tipHash() {
      return tipHash.clone();
    }
  }

  /**
   * P1.1 (#143): the <b>VRF-aware</b> fork-choice gate — the refinement the class doc promised.
   * Unlike the height-only {@link #onBestValidatedChain(long, long)} (which passes at equal height
   * on <em>any</em> sibling fork the selector would reject on the VRF tiebreak — the "465–1301
   * pulls, still orphaned" born-orphan class), this consults the same Praos {@link ChainOrder} the
   * cross-peer selector ({@code MultiPeerFollower.selectAndMaybeSwitch}) uses, so the forge gate
   * and fork choice can never disagree at equal height.
   *
   * <ul>
   *   <li><b>Different height</b> — longest chain decides (byte-identical to the height-only gate):
   *       forge iff we are at most one block behind ({@code ourTip.blockNo() >= cand.blockNo() -
   *       1}) — a forged block from one behind reaches the peer's height (a fair slot battle),
   *       while two or more behind builds a strictly shorter chain that cannot win.
   *   <li><b>Equal height, policy OFF</b> — stays height-only (forge). A relayed producer whose
   *       forges reach the network keeps the strict tie it legitimately won (preview/preprod).
   *   <li><b>Equal height, policy ON</b> — the VRF-aware abandon: SKIP only when the best candidate
   *       is <em>strictly</em> preferred to our own tip by {@link ChainOrder#preferCandidate} (our
   *       VRF <em>loses</em> the same-slot tie / a peer's opcert outranks ours). When our VRF
   *       <em>wins</em> — or a peer is merely serving our own block back — {@code preferCandidate}
   *       is false, so we keep forging: a legitimately-won tie is never surrendered. This refines
   *       the blunt {@code --abandon-equal-height-fork} ({@code MultiPeerSelection}), which
   *       abandons every equal-height sibling regardless of the VRF.
   * </ul>
   *
   * <p><b>Fail-open.</b> A {@code null} candidate snapshot (single-peer / sole-producer, before the
   * first cross-peer selection) or a {@code null} own tip never blocks — degrades to always-forge.
   *
   * @param ourTip bean's adopted ChainDb tip view, or {@code null} if there is no tip yet
   * @param best the torn-free best-validated-candidate snapshot, or {@code null} if none is known
   * @param abandonOwnForkAtEqualHeight the {@code NodeConfig.abandonOwnForkAtEqualHeight()} policy
   *     — only under it does the equal-height VRF tiebreak arm (the no-relay multi-peer producer)
   * @param order the Praos chain order (reuse the shipped comparator — never re-implement)
   * @return true if bean may lead (at most one behind, or the VRF-winner at, the best validated
   *     chain); false if a validated peer chain is two or more blocks higher, or strictly wins the
   *     equal-height tiebreak (forging now would build a born-orphan)
   */
  public static boolean onBestValidatedChain(
      SelectView ourTip,
      BestCandidateTip best,
      boolean abandonOwnForkAtEqualHeight,
      ChainOrder order) {
    if (best == null || ourTip == null) {
      return true; // fail-open: no candidate / no tip ⇒ never block (single-peer / sole-producer)
    }
    SelectView cand = best.view();
    if (cand.blockNo() != ourTip.blockNo()) {
      // Longest chain decides — byte-identical to the height-only gate for the non-tie cases: forge
      // iff we are at most one block behind a validated candidate (one behind reaches the peer's
      // height after our forge; two or more behind cannot win).
      return ourTip.blockNo() >= cand.blockNo() - 1;
    }
    // Equal height. Off the abandon policy the gate stays height-only (forge) — a relayed producer
    // whose forge reaches the network keeps the equal-height tie it legitimately holds. This is
    // byte-identical to the old gate at equal height (ourBlockNo >= bestCandidateBlockNo ⇒ true).
    if (!abandonOwnForkAtEqualHeight) {
      return true;
    }
    // The VRF-aware abandon (refines the blunt --abandon-equal-height-fork): SKIP only when the
    // best
    // candidate is STRICTLY preferred to our own tip by the shipped Praos ChainOrder — i.e. our VRF
    // LOSES the same-slot tie (or a peer's opcert outranks ours). When preferCandidate is false —
    // our
    // VRF WINS, or a peer is merely serving our own block back — we keep forging: a
    // legitimately-won
    // tie is never surrendered. Reuses the exact comparator the cross-peer selector folds, so the
    // forge gate and fork choice can never disagree at equal height.
    return !order.preferCandidate(ourTip, cand);
  }

  /**
   * Peras Wave P2 weighted form of {@link #onBestValidatedChain(SelectView, BestCandidateTip,
   * boolean, ChainOrder)}: the forge gate must agree with weighted fork choice — forging on a chain
   * a heavier boosted candidate beats is a born-orphan, and skipping a forge because a
   * longer-but-lighter candidate is ahead by raw height strands a heavier chain. Rules (active
   * boosts only; inactive delegates to the legacy overload exactly):
   *
   * <ul>
   *   <li>candidate total weight more than one above ours ⇒ skip (the "two or more behind" rule, in
   *       weight);
   *   <li>equal total weight ⇒ the equal-height treatment: policy OFF forges; policy ON skips iff
   *       the weighted order prefers the candidate (Praos tiebreak at equal weight);
   *   <li>ours heavier (or exactly one behind in weight) ⇒ forge.
   * </ul>
   *
   * <p>AUDIT: this replaces the raw-{@code blockNo} height shortcut (legacy {@code cand.blockNo()
   * != ourTip.blockNo()} branch) under {@code --peras}; {@link #isPendingSibling} stays
   * height-based by design (a fetch-wait adjacency hint, not fork choice — a heavier candidate
   * two-plus weight ahead still skips via {@link #behindNetworkByHeight} weighted).
   */
  public static boolean onBestValidatedChain(
      SelectView ourTip,
      BestCandidateTip best,
      boolean abandonOwnForkAtEqualHeight,
      ChainOrder order,
      WeightedBoosts boosts) {
    if (boosts == null || !boosts.active()) {
      return onBestValidatedChain(ourTip, best, abandonOwnForkAtEqualHeight, order);
    }
    if (best == null || ourTip == null) {
      return true; // fail-open, as legacy
    }
    long ourTotal = saturatingAdd(ourTip.blockNo(), boosts.ourBoost());
    long candTotal = saturatingAdd(best.view().blockNo(), boosts.candBoost());
    if (atLeastTwoHeavier(candTotal, ourTotal)) {
      return false; // candidate heavier by ≥2: a forge here cannot win (weighted "two behind")
    }
    if (Long.compareUnsigned(candTotal, ourTotal) == 0) {
      if (!abandonOwnForkAtEqualHeight) {
        return true; // equal weight, policy off: height-only forge, as legacy equal-height
      }
      return !new PerasChainOrder(order)
          .preferCandidate(
              new WeightedSelectView(ourTip.blockNo(), boosts.ourBoost(), ourTip),
              new WeightedSelectView(best.view().blockNo(), boosts.candBoost(), best.view()));
    }
    return true; // ours heavier, or candidate exactly one weight ahead (fair slot battle)
  }

  /**
   * P1.1 (#143): the VRF-aware form of {@link #legacyForgeSkip} — identical caught-up gate, but the
   * fork-choice sub-gate uses {@link #onBestValidatedChain(SelectView, BestCandidateTip, boolean,
   * ChainOrder)} (the Praos VRF tiebreak at equal height) instead of the height-only compare. The
   * producer's {@code mayForge} calls this so a same-height sibling fork bean would lose is skipped
   * before it is forged.
   *
   * @param ourTipView bean's adopted ChainDb tip view, or {@code null} if no tip yet
   * @param bestCandidate the torn-free best-validated-candidate snapshot, or {@code null} if none
   * @param abandonOwnForkAtEqualHeight the equal-height self-abandon policy (see the overload
   *     above)
   * @param order the Praos chain order (reuse the shipped comparator)
   */
  public static LegacySkip legacyForgeSkip(
      NodeConfig.ForgeVetoMode mode,
      long beanTipSlot,
      long networkTipSlot,
      long wallClockSlot,
      boolean networkTipFresh,
      SelectView ourTipView,
      BestCandidateTip bestCandidate,
      boolean abandonOwnForkAtEqualHeight,
      ChainOrder order) {
    // Pre-#177 overload without the peer-ahead staleness floor: delegate with the floor DISABLED
    // (followingNetwork=false ⇒ behindNetworkByHeight fails open). Retained so callers that don't
    // supply the floor param keep the exact caught-up + fork-choice behaviour.
    return legacyForgeSkip(
        mode,
        beanTipSlot,
        networkTipSlot,
        wallClockSlot,
        networkTipFresh,
        ourTipView,
        bestCandidate,
        abandonOwnForkAtEqualHeight,
        order,
        /* followingNetwork= */ false);
  }

  /**
   * #177 (leios follow-stall → stale-forge), <b>recalibrated to peer-ahead-by-height</b> (vetoge2:
   * peer ≥2 ahead): {@link #legacyForgeSkip} PLUS a staleness floor that skips ({@link
   * LegacySkip#TIP_TOO_STALE}) only when bean is <em>provably behind the network by height</em> — a
   * validated peer chain is at least two blocks higher ({@link #behindNetworkByHeight}) — never on
   * raw wall-clock slot lag. Exactly one block above is a fair slot battle (our forge reaches the
   * peer's height), never a skip.
   *
   * <p><b>Why the floor is height-based, not wall-clock.</b> The original #177 floor used {@link
   * #tipTooStaleToForge}: a tip more than {@code --forge-max-slots-behind} slots behind wall-clock
   * was skipped. That is <em>miscalibrated for a low-density net</em> (leios/magic-164: f=0.05, 1 s
   * slots ⇒ 70-180 s block gaps): a <b>current head</b> is legitimately many slots behind
   * wall-clock even when it is the true tip, so the wall-clock floor skipped legitimate forges
   * every gap (fewer blocks = worse). The correct "we are behind" signal is not the clock but the
   * network: bean is behind only when a peer has a <em>higher block</em> it is not receiving. When
   * no peer is ahead — the "network 0" state, a frozen tip with the running-max peer height level
   * with ours — the frozen tip is normal (no newer block exists yet) and bean MUST still forge on
   * it. So the floor gates on {@link #behindNetworkByHeight} (the validated cross-peer candidate,
   * which a liar's unvalidatable headers cannot inflate and which drops when a peer disconnects),
   * not the clock. It fails open when bean is not following a network (sole producer / devnet),
   * preserving M3.5 liveness. In ENFORCE the whole gate steps aside (the {@link LateForgeSpinner}
   * owns it).
   *
   * <p>This is strictly more correct on the higher-density nets too (preview/preprod): there a tip
   * 45+ slots behind wall-clock almost always coincides with a peer being ahead by height, so the
   * skip decision is unchanged — except in the rare quiet stretch where bean IS the head, where
   * peer-ahead correctly forges rather than mis-skipping.
   *
   * @param followingNetwork whether bean is following a real network (a peer tip was ever observed)
   */
  public static LegacySkip legacyForgeSkip(
      NodeConfig.ForgeVetoMode mode,
      long beanTipSlot,
      long networkTipSlot,
      long wallClockSlot,
      boolean networkTipFresh,
      SelectView ourTipView,
      BestCandidateTip bestCandidate,
      boolean abandonOwnForkAtEqualHeight,
      ChainOrder order,
      boolean followingNetwork) {
    return legacyForgeSkip(
        mode,
        beanTipSlot,
        networkTipSlot,
        wallClockSlot,
        networkTipFresh,
        ourTipView,
        bestCandidate,
        abandonOwnForkAtEqualHeight,
        order,
        followingNetwork,
        /* forgeOnPendingCandidate= */ false);
  }

  /**
   * As the overload above, with {@code forgeOnPendingCandidate}: when true a validated peer chain
   * that is exactly one block above bean's tip, from an earlier slot, no longer skips the slot
   * ({@link LegacySkip#TIP_TOO_STALE}, nor the {@link LegacySkip#ON_WORSE_FORK} that would follow
   * it); a gap of two or more still skips. Since vetoge2 the ≥2-ahead rule subsumes this: one above
   * never skips even with the flag off, so the flag is retained for wiring compatibility but no
   * longer changes the verdict. Upstream forges on its current selection and a sibling at an
   * adjacent slot is a VRF race, not a born orphan; the leader-only {@code ForgePendingWait} gate
   * waits briefly for the known block and then forges on whatever the tip is. The caught-up gate
   * ({@link LegacySkip#BEHIND_NETWORK}) and the equal-height VRF fork gate are unchanged.
   */
  public static LegacySkip legacyForgeSkip(
      NodeConfig.ForgeVetoMode mode,
      long beanTipSlot,
      long networkTipSlot,
      long wallClockSlot,
      boolean networkTipFresh,
      SelectView ourTipView,
      BestCandidateTip bestCandidate,
      boolean abandonOwnForkAtEqualHeight,
      ChainOrder order,
      boolean followingNetwork,
      boolean forgeOnPendingCandidate) {
    return legacyForgeSkip(
        mode,
        beanTipSlot,
        networkTipSlot,
        wallClockSlot,
        networkTipFresh,
        ourTipView,
        bestCandidate,
        abandonOwnForkAtEqualHeight,
        order,
        followingNetwork,
        forgeOnPendingCandidate,
        WeightedBoosts.INACTIVE);
  }

  /**
   * Peras Wave P2 weighted form of the 12-arg {@link #legacyForgeSkip}: identical caught-up gate,
   * but the peer-ahead floor ({@link #behindNetworkByHeight} weighted) and the fork-choice sub-gate
   * ({@link #onBestValidatedChain} weighted) compare TOTAL WEIGHT when {@code boosts} is active, so
   * a shorter-but-heavier candidate still skips (never forge a born-orphan onto the lighter chain)
   * and a longer-but-lighter candidate no longer suppresses forging on our heavier chain. Inactive
   * boosts delegate to the legacy behaviour bit-for-bit.
   */
  public static LegacySkip legacyForgeSkip(
      NodeConfig.ForgeVetoMode mode,
      long beanTipSlot,
      long networkTipSlot,
      long wallClockSlot,
      boolean networkTipFresh,
      SelectView ourTipView,
      BestCandidateTip bestCandidate,
      boolean abandonOwnForkAtEqualHeight,
      ChainOrder order,
      boolean followingNetwork,
      boolean forgeOnPendingCandidate,
      WeightedBoosts boosts) {
    if (!legacySkipsActive(mode)) {
      return LegacySkip.NONE; // ENFORCE: the event-driven veto owns the decision.
    }
    long netTip = Math.min(networkTipSlot, wallClockSlot);
    // FORGE-3: the peer-ahead-by-height signal (#177) also gates the caught-up wall-clock backstop,
    // not just the TIP_TOO_STALE floor. Computed once and threaded into caughtUp so a stale signal
    // + a tip trailing wall-clock is treated as evidence of a blind/stalled follow ONLY when a
    // validated peer really is ahead — never on a normal low-density gap where bean IS the head.
    boolean behindByHeight =
        behindNetworkByHeight(ourTipView, bestCandidate, followingNetwork, boosts);
    if (!caughtUp(
        beanTipSlot,
        netTip,
        wallClockSlot,
        networkTipFresh,
        MAX_SLOTS_BEHIND,
        MAX_SLOTS_BEHIND_WALLCLOCK,
        behindByHeight)) {
      return LegacySkip.BEHIND_NETWORK;
    }
    if (behindByHeight) {
      // behindByHeight now means two or more above (vetoge2), so the +1 sibling carve-out below
      // can no longer fire — kept for wiring compatibility. A gap this big cannot be caught up by
      // waiting: still stale.
      return forgeOnPendingCandidate && isPendingSibling(ourTipView, bestCandidate, wallClockSlot)
          ? LegacySkip.NONE
          : LegacySkip.TIP_TOO_STALE;
    }
    if (!onBestValidatedChain(
        ourTipView, bestCandidate, abandonOwnForkAtEqualHeight, order, boosts)) {
      return LegacySkip.ON_WORSE_FORK;
    }
    return LegacySkip.NONE;
  }

  /**
   * Is the best validated candidate exactly ONE block above bean's tip with its tip slot before
   * {@code ledSlot}? That is the adjacent sibling race ({@code ForgePendingWait} waits for it); a
   * larger gap, or a candidate at/after the led slot, is not.
   */
  public static boolean isPendingSibling(
      SelectView ourTipView, BestCandidateTip best, long ledSlot) {
    return ourTipView != null
        && best != null
        && best.view().blockNo() == ourTipView.blockNo() + 1
        && best.view().slot() < ledSlot;
  }

  /**
   * #177 (recalibrated) + vetoge2 (peer ≥2 ahead): is bean <b>provably behind the network by
   * height</b> — i.e. a validated cross-peer candidate chain is <em>at least two blocks</em> above
   * bean's adopted tip? This is the peer-ahead-by-height signal that replaces the miscalibrated
   * wall-clock floor: on a low-density net a current head is legitimately far behind wall-clock, so
   * only a peer with a higher block proves bean is actually behind (rather than at a normal
   * inter-block gap). Exactly one block above is a fair slot battle — our forged block reaches the
   * peer's height (Leios slot 3819712) — so only a gap of two or more counts as behind.
   *
   * <p>Uses the <em>validated</em> candidate (not a raw advertised tip): a liar cannot inflate it
   * with unvalidatable headers, and it drops when the peer disconnects — so it can neither suppress
   * forging forever nor be gamed, exactly the robustness a forge-skip trigger needs.
   *
   * <p><b>Fail-open.</b> {@code !followingNetwork} (sole producer / devnet — its own tip IS the
   * tip) or a {@code null} candidate / own-tip view (single-peer bootstrap, or a decode hiccup)
   * never blocks: the floor only adds a skip when there is positive evidence a validated peer is at
   * least two blocks higher.
   */
  public static boolean behindNetworkByHeight(
      SelectView ourTipView, BestCandidateTip best, boolean followingNetwork) {
    return behindNetworkByHeight(ourTipView, best, followingNetwork, WeightedBoosts.INACTIVE);
  }

  /**
   * Peras Wave P2 weighted form: "behind" means the candidate's TOTAL WEIGHT is at least two above
   * ours (a shorter-but-heavier candidate counts; a longer-but-lighter one does not suppress
   * forging on our heavier chain). Inactive boosts delegate to legacy exactly.
   */
  public static boolean behindNetworkByHeight(
      SelectView ourTipView,
      BestCandidateTip best,
      boolean followingNetwork,
      WeightedBoosts boosts) {
    if (!followingNetwork) {
      return false; // no real network ⇒ our tip is the tip ⇒ never behind
    }
    if (best == null || ourTipView == null) {
      return false; // no validated candidate / no own tip ⇒ fail-open
    }
    if (boosts == null || !boosts.active()) {
      // Two or more ahead. Written against the candidate side so a huge own block number cannot
      // overflow (best is never Long.MIN_VALUE here — a null best fails open above).
      return best.view().blockNo() - 1 > ourTipView.blockNo();
    }
    long ourTotal = saturatingAdd(ourTipView.blockNo(), boosts.ourBoost());
    long candTotal = saturatingAdd(best.view().blockNo(), boosts.candBoost());
    return atLeastTwoHeavier(candTotal, ourTotal);
  }

  /**
   * leios-512 fix #1 (see {@code lode/plan/forge-veto-ahead-on-private-fork.md}): is bean
   * <b>strictly AHEAD of the network on a private fork</b>? This is the one case every other
   * forge/fork-choice gate fails open on — {@link #behindNetworkByHeight}, {@link
   * #onBestValidatedChain} and {@link #caughtUp} all pass when bean is ahead — so once bean pulls
   * ahead it forges its own chain deeper without limit (the ~512-block leios fork → genesis
   * resync). It fires only when bean is ahead, has itself forged since the last network delivery,
   * and the delivery drought is implausible for the network's density.
   *
   * <p><b>E53 (2026-11).</b> The drought alone was not evidence: a natural ≥160 s Poisson gap after
   * one of our own forges crossed the 7-expected-block bar (7 vetoes in 4.5 days, 0 real forks).
   * Two inputs changed. {@code selfForgedInDrought} is now the number of blocks bean itself
   * appended since the stamp ({@link MultiPeerFollower#selfForgedSince}), not tip minus stamp
   * height: the tip was read mid-adoption, before the delivery stamp was written, so the network's
   * own just-adopted block counted as a self-forge. And the bar now depends on what the peers show
   * ({@link #classifyDrought}): a competing chain, or peers frozen at or below the stamp height,
   * keep the 7-block bar ({@code strongEvidence}); peers that hold our own blocks with no competing
   * chain (the natural gap) need the blind tail ({@link
   * MultiPeerFollower#BLIND_RECOVERY_EXPECTED_BLOCKS}, 12).
   *
   * <p><b>Fail-open:</b> a {@code null} baseline (no delivery yet — fresh boot / devnet), bean not
   * ahead ({@code ourBlockNo < bestCandidateBlockNo}, which the existing behind/worse gates own),
   * or zero self-forges since the last delivery (bean is frozen, not deepening a fork) all return
   * false.
   *
   * @param delivered the last genuine peer-delivery stamp ({@link
   *     MultiPeerFollower#lastNetworkDeliveryStamp()}); {@code null} ⇒ fail open
   * @param selfForgedInDrought blocks bean appended itself since {@code delivered}
   * @param strongEvidence the peers show a competing chain or are frozen ({@link
   *     DroughtEvidence#strong()}): the 7-block bar, else the 12-block blind tail
   * @param nowMillis wall-clock now (ms)
   * @param activeSlotsPerSecond the net's active-slot density (0.05 on all live nets)
   * @return true iff bean is ahead-on-a-private-fork and should stop forging, so the network
   *     out-grows bean's frozen tip and the existing longest-chain reorg reclaims it
   */
  public static boolean aheadOnPrivateFork(
      long ourBlockNo,
      long bestCandidateBlockNo,
      MultiPeerFollower.NetworkDeliveryStamp delivered,
      long selfForgedInDrought,
      boolean strongEvidence,
      long nowMillis,
      double activeSlotsPerSecond) {
    if (delivered == null) {
      return false; // no delivery baseline yet ⇒ fail open
    }
    // AUDIT (P2): raw-blockNo "ahead" here is a drought-veto precondition, not fork choice. Under
    // --peras a shorter-but-heavier candidate makes us behind in WEIGHT, so returning false (the
    // weighted ON_WORSE_FORK / behind gates own the skip) stays correct; a longer-but-lighter
    // candidate leaves us ahead in weight and the veto may still fire on drought evidence —
    // conservative (stops forging), never a wrong adoption. Left legacy by design.
    if (ourBlockNo < bestCandidateBlockNo) {
      return false; // not ahead — the existing BEHIND_NETWORK / ON_WORSE_FORK gates own this
      // (exactly one behind is now a fair slot battle owned by no gate, by design — vetoge2)
    }
    return MultiPeerFollower.networkPartitionSuspected(
        nowMillis - delivered.atMillis(),
        selfForgedInDrought,
        activeSlotsPerSecond,
        strongEvidence);
  }

  /**
   * What the peers show about a delivery drought (E53), and which bar it sets.
   *
   * <ul>
   *   <li>{@link #COMPETING_CHAIN}: a validated peer chain off ours advanced during the drought —
   *       positive fork evidence. 7-block bar.
   *   <li>{@link #PEERS_FROZEN}: no peer tip is above the stamp height although bean forged — the
   *       follow is frozen, every peer is silent, or none is connected (the leios-512 trigger: the
   *       candidates froze at the partition-time height). 7-block bar.
   *   <li>{@link #PEERS_HOLD_OUR_BLOCKS}: a peer that is not one of our own relays holds a block of
   *       our chain above the stamp height, and no competing chain advanced — the network took our
   *       forged blocks, so the gap is the network's own (the E53 natural gap). 12-block blind
   *       tail.
   * </ul>
   */
  public enum DroughtEvidence {
    COMPETING_CHAIN,
    PEERS_FROZEN,
    PEERS_HOLD_OUR_BLOCKS;

    /** Whether this evidence keeps the 7-block bar (else the 12-block blind tail). */
    public boolean strong() {
      return this != PEERS_HOLD_OUR_BLOCKS;
    }
  }

  /**
   * One peer's validated candidate chain as the drought classifier reads it: its tip, how many of
   * its fragment's headers are after the drought's slot floor, and whether the peer is one of our
   * own relays (which echo our chain, so never show that the network holds our blocks).
   */
  record PeerChain(BestCandidateTip tip, int blocksAfterFloor, boolean ownRelay) {

    /** A peer that is not one of our relays. */
    PeerChain(BestCandidateTip tip, int blocksAfterFloor) {
      this(tip, blocksAfterFloor, false);
    }
  }

  /** The classification and, for {@link DroughtEvidence#COMPETING_CHAIN}, the competing tip. */
  public record ForkEvidence(DroughtEvidence kind, BestCandidateTip competing) {

    /** The evidence, in words, for the veto and PARTITION log lines. */
    public String describe() {
      return switch (kind) {
        case COMPETING_CHAIN -> {
          String hx = java.util.HexFormat.of().formatHex(competing.tipHash());
          yield String.format(
              Locale.ROOT,
              "a validated peer chain off ours advanced to block %d slot %d (%s…)",
              competing.view().blockNo(),
              competing.view().slot(),
              hx.substring(0, Math.min(16, hx.length())));
        }
        case PEERS_FROZEN -> "no peer tip above the last delivered height (follow frozen)";
        case PEERS_HOLD_OUR_BLOCKS ->
            String.format(
                Locale.ROOT,
                "peers hold our blocks, no competing chain: blind tail (>= %.0f expected network"
                    + " blocks)",
                MultiPeerFollower.BLIND_RECOVERY_EXPECTED_BLOCKS);
      };
    }
  }

  /**
   * E53: classify a delivery drought from the validated peer chains. {@code stampHeight} is the
   * drought stamp's tip height; {@code afterSlot} is the slot of our chain's block at that height.
   *
   * <p>A peer chain is <b>competing</b> when its tip is not on our selected chain ({@code
   * onOurChain} false: a sibling, or a chain forking below our tip), its tip is after {@code
   * afterSlot}, and it has at least two blocks after {@code afterSlot}: it has <em>advanced</em>
   * during the drought. One block is not enough: the loser of a normal height race (a sibling a
   * peer keeps until the next block) is exactly one block (F1). The highest competing chain wins.
   * Otherwise the peers are {@link DroughtEvidence#PEERS_HOLD_OUR_BLOCKS} when some peer that is
   * not one of our own relays has a tip above {@code stampHeight} <em>on our chain</em> (it took a
   * block of ours), else {@link DroughtEvidence#PEERS_FROZEN} (vacuously so with no peer). A tip
   * above the stamp that is off our chain but has not advanced (a one-block sibling) holds none of
   * our blocks; nor does our own relay echoing our private chain (the all-own-relay shape). Pure.
   */
  static ForkEvidence classifyDrought(
      java.util.Collection<PeerChain> peers,
      java.util.function.Predicate<byte[]> onOurChain,
      long stampHeight,
      long afterSlot) {
    BestCandidateTip competing = null;
    boolean anyAboveStamp = false;
    for (PeerChain p : peers) {
      BestCandidateTip t = p.tip();
      anyAboveStamp |=
          !p.ownRelay() && t.view().blockNo() > stampHeight && onOurChain.test(t.tipHash());
      if (p.blocksAfterFloor() < 2
          || t.view().slot() <= afterSlot
          || onOurChain.test(t.tipHash())) {
        continue;
      }
      // AUDIT (P2): picking the highest competing tip by raw blockNo only chooses WHICH tip is
      // reported; every competing chain sets the same 7-block bar, so the veto outcome is
      // weight-independent. Left legacy by design (evidence classification, not adoption).
      if (competing == null || t.view().blockNo() > competing.view().blockNo()) {
        competing = t;
      }
    }
    if (competing != null) {
      return new ForkEvidence(DroughtEvidence.COMPETING_CHAIN, competing);
    }
    return new ForkEvidence(
        anyAboveStamp ? DroughtEvidence.PEERS_HOLD_OUR_BLOCKS : DroughtEvidence.PEERS_FROZEN, null);
  }

  /**
   * What the producer's ahead-fork forge veto ({@link ForgeSyncGate#aheadForkVeto}) reads from the
   * follower ({@link MultiPeerFollower} implements it): the delivery stamp, bean's own forges since
   * it, and the drought's fork evidence. An interface so the veto is testable without a follower.
   */
  public interface DeliveryDroughtView {
    /** The last network-delivery stamp, or {@code null} before the first one. */
    MultiPeerFollower.NetworkDeliveryStamp lastNetworkDeliveryStamp();

    /**
     * F1: the delivery-anchored veto clock — reset ONLY on a genuine network delivery (a {@code
     * networkDeliveryEpoch} bump), never by a partition-watch fire or a stall-watchdog reconnect.
     * This is the input the bounded no-delivery veto ({@link #noDeliveryVetoDecision}) drives from;
     * {@link #lastNetworkDeliveryStamp} is the partition watch's working window and is rebased on
     * every fire/reconnect, so reading the veto from it silently re-arms the clock and the veto
     * never trips. Defaults to {@link #lastNetworkDeliveryStamp} so existing fakes — which never
     * rebase — keep their behaviour.
     */
    default MultiPeerFollower.NetworkDeliveryStamp vetoDeliveryAnchor() {
      return lastNetworkDeliveryStamp();
    }

    /**
     * F3: how many peers are connected RIGHT NOW. A negative value means "unknown" (a view that
     * does not track presence); the liveness rule treats unknown as absent. The follower reports
     * its live session count.
     */
    default int connectedPeerCount() {
      return -1;
    }

    /**
     * Whether ≥1 genuine network delivery was observed since process start (the PROBLEM-1 baseline:
     * "we WERE delivering, then it stopped"). Defaults to {@code false} (fail-open) so existing
     * fakes — which predate the baseline — never arm a gate they do not model.
     */
    default boolean deliveryBaselineSeen() {
      return false;
    }

    /** How many blocks bean appended itself (forged) since {@code since} was stamped. */
    long selfForgedSince(MultiPeerFollower.NetworkDeliveryStamp since);

    /** The drought's evidence since {@code since} ({@link ForgeSyncGate#classifyDrought}). */
    ForkEvidence forkEvidenceSince(MultiPeerFollower.NetworkDeliveryStamp since);
  }

  /**
   * What the ahead-fork veto decided to veto on, for its log line: the drought, bean's own forges
   * in it, the expected network blocks, and the peers' evidence.
   */
  public record AheadForkVeto(
      long droughtSeconds, long selfForged, double expectedNetworkBlocks, ForkEvidence evidence) {}

  /**
   * The forge-gate evaluation of {@link #aheadOnPrivateFork}: reads the stamp and bean's own forges
   * from {@code drought}, checks the cheap 7-block bar first, and only then asks for the evidence
   * (a registry scan plus chain lookups), so the per-slot cost stays one volatile read on a healthy
   * net. Returns the veto, or {@code null} for no veto. A {@code null} {@code drought} (no
   * multi-peer follower yet) fails open.
   */
  public static AheadForkVeto aheadForkVeto(
      long ourBlockNo,
      long bestCandidateBlockNo,
      DeliveryDroughtView drought,
      long nowMillis,
      double activeSlotsPerSecond) {
    if (drought == null) {
      return null;
    }
    MultiPeerFollower.NetworkDeliveryStamp delivered = drought.lastNetworkDeliveryStamp();
    if (delivered == null) {
      return null;
    }
    long selfForged = drought.selfForgedSince(delivered);
    // The 7-block bar is the lower one: failing it means no evidence could make this a veto.
    if (!aheadOnPrivateFork(
        ourBlockNo,
        bestCandidateBlockNo,
        delivered,
        selfForged,
        true,
        nowMillis,
        activeSlotsPerSecond)) {
      return null;
    }
    ForkEvidence evidence = drought.forkEvidenceSince(delivered);
    if (!evidence.kind().strong()
        && !aheadOnPrivateFork(
            ourBlockNo,
            bestCandidateBlockNo,
            delivered,
            selfForged,
            false,
            nowMillis,
            activeSlotsPerSecond)) {
      return null;
    }
    long droughtMillis = nowMillis - delivered.atMillis();
    return new AheadForkVeto(
        droughtMillis / 1000,
        selfForged,
        activeSlotsPerSecond * (droughtMillis / 1000.0) - selfForged,
        evidence);
  }

  /**
   * #142: whether the producer's <em>legacy chain-level skips</em> (the {@link #caughtUp} caught-up
   * gate and the {@link #onBestValidatedChain} #101 fork-choice gate) govern this slot for the
   * given veto mode.
   *
   * <p>They apply in <b>OFF</b> and <b>MONITOR</b>: OFF runs them as the sole forge-on-fork guard;
   * MONITOR runs them <em>and</em> additionally logs the event-driven veto decision as
   * enforce-calibration telemetry (never blocking on that log). Only <b>ENFORCE</b> hands the
   * stale-tip / fork-choice decision to the event-driven bounded spin ({@link LateForgeSpinner}),
   * so there the legacy chain-level skips step aside (this returns {@code false}). A prior bug
   * gated this on {@code mode == OFF}, so MONITOR — the live preview/preprod default — forged
   * born-orphans on stale/worse forks with the guard switched off. See {@code
   * Regression_142_forge_veto_monitor_keeps_guard}.
   *
   * @param mode the configured {@code --forge-veto} rollout mode
   * @return true if this slot is subject to the legacy caught-up + fork-choice skips (OFF/MONITOR)
   */
  public static boolean legacySkipsActive(NodeConfig.ForgeVetoMode mode) {
    return mode != NodeConfig.ForgeVetoMode.ENFORCE;
  }

  /**
   * #142: which legacy chain-level skip (if any) fires for a slot — see {@link #legacyForgeSkip}.
   */
  public enum LegacySkip {
    /**
     * Forge: not behind the network, on the best validated chain (or the mode defers this gate).
     */
    NONE,
    /** The caught-up gate fired: bean's tip lags the network tip / wall-clock. */
    BEHIND_NETWORK,
    /**
     * #177 (recalibrated to peer-ahead-by-height, vetoge2: peer ≥2 ahead) the network-height floor
     * fired: a validated cross-peer candidate chain is at least two blocks above bean's adopted tip
     * ({@link #behindNetworkByHeight}), so bean is provably behind the network and forging on its
     * lower tip builds a strictly shorter chain — a guaranteed born-orphan. Exactly one above is a
     * fair slot battle, never this skip. Distinct from {@link #ON_WORSE_FORK} (an
     * <em>equal-height</em> sibling that wins the Praos VRF tiebreak, or a peer two or more above
     * on the height-only path): this is the behind-by-height axis. The original #177 floor gated on
     * raw wall-clock slot lag, which mis-skipped legitimate forges on a low-density net (a current
     * head is normally far behind wall-clock); the peer-ahead-by-height signal fires only when a
     * peer actually is two or more blocks ahead.
     */
    TIP_TOO_STALE,
    /**
     * The #101 fork-choice gate fired: a validated peer chain is two or more blocks higher, or an
     * equal-height sibling that wins the Praos VRF tiebreak (a worse fork).
     */
    ON_WORSE_FORK
  }

  /**
   * #142: the producer's legacy chain-level forge gate, as one pure decision — the exact composite
   * {@code ProducerWiring.mayForge} evaluates each slot before any pool forges. When {@link
   * #legacySkipsActive} holds it clamps the announced network tip to wall-clock (a future-slot lie
   * cannot suppress us), applies the {@link #caughtUp} caught-up gate, then the {@link
   * #onBestValidatedChain} #101 validated-candidate height gate — returning the FIRST that fires,
   * or {@link LegacySkip#NONE} if bean is level with the network and on the best chain. Both
   * sub-gates <b>fail open</b> (an unknown network tip / no validated candidate never blocks),
   * preserving sole-producer / single-peer liveness. When the mode does not rely on this gate
   * (ENFORCE) it returns {@link LegacySkip#NONE} — the event-driven bounded spin owns the stale-tip
   * / fork-choice decision there instead.
   *
   * <p>Extracted so the mode-gating is unit-testable from the regression suite: a prior bug ran the
   * skips only in OFF, making {@code --forge-veto monitor} STRICTLY WEAKER than OFF (the live
   * preview/preprod producers forged born-orphans on stale/worse forks with the guard switched off,
   * exactly during the enforce-calibration window).
   *
   * @param mode the configured {@code --forge-veto} rollout mode
   * @param beanTipSlot bean's adopted ChainDb tip slot, or a negative value if no tip yet
   * @param networkTipSlot the best peer-announced tip slot (RAW — clamped to wall-clock here), or a
   *     negative value if no peer has announced a tip yet
   * @param wallClockSlot the current wall-clock slot
   * @param networkTipFresh whether a peer announcement was observed recently enough to trust
   * @param ourBlockNo bean's adopted ChainDb tip block number, or a negative value if no tip yet
   * @param bestCandidateBlockNo the highest validated cross-peer candidate block, or {@code
   *     Long.MIN_VALUE} if none is known
   */
  public static LegacySkip legacyForgeSkip(
      NodeConfig.ForgeVetoMode mode,
      long beanTipSlot,
      long networkTipSlot,
      long wallClockSlot,
      boolean networkTipFresh,
      long ourBlockNo,
      long bestCandidateBlockNo) {
    if (!legacySkipsActive(mode)) {
      // ENFORCE: the event-driven veto (LateForgeSpinner) owns the stale-tip / fork-choice
      // decision.
      return LegacySkip.NONE;
    }
    // Clamp the announced tip to wall-clock so a future-slot lie can't suppress forging.
    long netTip = Math.min(networkTipSlot, wallClockSlot);
    if (!caughtUp(
        beanTipSlot,
        netTip,
        wallClockSlot,
        networkTipFresh,
        MAX_SLOTS_BEHIND,
        MAX_SLOTS_BEHIND_WALLCLOCK)) {
      return LegacySkip.BEHIND_NETWORK;
    }
    if (!onBestValidatedChain(ourBlockNo, bestCandidateBlockNo)) {
      return LegacySkip.ON_WORSE_FORK;
    }
    return LegacySkip.NONE;
  }

  /**
   * #137: the producer's wall-clock floor — a tip more than {@code maxSlotsBehind} slots behind
   * wall-clock is provably NOT the real chain tip on an active network (the honest tip trails
   * wall-clock by ~1 block interval), so forging on it is a guaranteed orphan. Unlike {@link
   * #caughtUp}'s backstop this is <b>unconditional</b> — it never trusts a peer-announced "fresh"
   * signal, because peers announcing a stale tip is exactly the freeze failure mode
   * (forge-fragility-rca.md). <b>Fail-open</b> when {@code !followingNetwork}: a sole producer /
   * devnet IS the chain, so its own tip is the tip — never veto (protects M3.5 liveness).
   */
  public static boolean tipTooStaleToForge(
      long beanTipSlot, long wallClockSlot, long maxSlotsBehind, boolean followingNetwork) {
    if (!followingNetwork) {
      return false; // no real network ⇒ our tip is the tip ⇒ never too stale
    }
    if (beanTipSlot < 0) {
      return true; // no adopted tip but the network advanced ⇒ too stale (also avoids overflow)
    }
    return wallClockSlot - beanTipSlot > maxSlotsBehind; // both ≥ 0 ⇒ no overflow
  }

  /**
   * Partition forge-veto (feat/partition-forge-veto) rollout mode, from {@code
   * -Dcardano.bean.forge.partitionVeto}. A separate axis from {@code ForgeVetoMode}: it governs the
   * leader-only skip on a <b>CONFIRMED</b> network partition (peers connected but delivering
   * nothing — every solo block then lands on a stale private tip the reconnect-cure reorgs away, a
   * guaranteed orphan).
   *
   * <ul>
   *   <li><b>OFF</b> (default) — never veto; byte-identical to today.
   *   <li><b>MONITOR</b> — compute the confirm decision identically and LOG a would-veto line, but
   *       still forge (soak-then-enforce: verify the would-veto lines align 1:1 with the actual
   *       orphan/rollback episodes before enforcing a forge-path change).
   *   <li><b>ENFORCE</b> — skip the elected slot on a confirmed partition.
   * </ul>
   */
  public enum PartitionVetoMode {
    OFF,
    MONITOR,
    ENFORCE;

    /**
     * Parse {@code -Dcardano.bean.forge.partitionVeto}: {@code off|monitor|enforce}, plus the
     * legacy boolean grammar ({@code true→ENFORCE}, {@code false→OFF}) for back-compat. Unset /
     * blank / unknown ⇒ {@link #OFF} (the safe default — an un/mis-configured flag never changes
     * forging).
     */
    public static PartitionVetoMode parse(String raw) {
      if (raw == null || raw.isBlank()) {
        return OFF;
      }
      return switch (raw.trim().toLowerCase(Locale.ROOT)) {
        case "off", "false" -> OFF;
        case "monitor" -> MONITOR;
        case "enforce", "true" -> ENFORCE;
        default -> OFF;
      };
    }
  }

  /**
   * Partition forge-veto decision for one elected slot — the pure, mode-aware outcome (so the
   * rollout logic is unit-testable independent of the follower + the gate plumbing).
   */
  public enum PartitionVetoDecision {
    /** Forge normally — OFF, or the partition is not confirmed. */
    FORGE,
    /**
     * MONITOR + confirmed — log a would-veto line, then forge anyway (the block is still emitted).
     */
    MONITOR_LOG,
    /** ENFORCE + confirmed — skip the elected slot (no solo block to be orphaned). */
    VETO
  }

  /**
   * The mode-aware partition forge-veto decision. The confirm predicate — {@code
   * MultiPeerFollower.isNetworkPartitionConfirmed()} — is <b>stricter than the watchdog's reconnect
   * bar</b> (it requires the drought to have survived ≥1 failed force-reconnect, and the exact bar
   * is tunable via {@code -Dcardano.bean.forge.partitionVetoConfirmFires}), because a false
   * reconnect is cheap but a false forge veto misses a legitimate block. Not confirmed ⇒ always
   * {@link PartitionVetoDecision#FORGE} on every healthy / sole-producer / single-peer /
   * unconfigured-density / first-suspicion path (by construction of the predicate).
   *
   * @param mode the {@code -Dcardano.bean.forge.partitionVeto} rollout mode
   * @param partitionConfirmed whether a network partition is CONFIRMED
   */
  public static PartitionVetoDecision partitionVetoDecision(
      PartitionVetoMode mode, boolean partitionConfirmed) {
    if (mode == PartitionVetoMode.OFF || !partitionConfirmed) {
      return PartitionVetoDecision.FORGE;
    }
    return mode == PartitionVetoMode.ENFORCE
        ? PartitionVetoDecision.VETO
        : PartitionVetoDecision.MONITOR_LOG;
  }

  /**
   * Forge-on-partition guard (b): the default bounded no-delivery window (millis) past which a
   * leader slot is suppressed. Covers ~15 expected blocks at f=0.05 (5 min) — far past any
   * legitimate Poisson gap (P(gap &gt; 15 blocks) ≈ e⁻¹⁵), far below any partition that strands
   * forges (the darwin-2 02:54–04:01Z drought ran ~65 min). Retunable per net via {@code
   * --forge-no-delivery-window-ms}. Public so tests and operators share the exact default.
   */
  public static final long NO_DELIVERY_FORGE_VETO_WINDOW_MILLIS = 300_000;

  /**
   * No-delivery forge-veto decision for one leader slot — the pure, mode-aware outcome (so the
   * rollout logic is unit-testable independent of the follower + the gate plumbing).
   */
  public enum NoDeliveryVetoDecision {
    /** Forge normally — OFF, or the delivery clock is healthy. */
    FORGE,
    /**
     * MONITOR + past the window — log a would-veto line, then forge anyway (the block is still
     * emitted; the soak telemetry the owner flips to ENFORCE only after zero disagreements).
     */
    MONITOR_LOG,
    /** ENFORCE + past the window — skip the leader slot (no solo block to be orphaned). */
    VETO
  }

  /**
   * F1: the forge gate's no-delivery veto stamp for one slot — the delivery-ANCHORED clock ({@link
   * DeliveryDroughtView#vetoDeliveryAnchor}), never the follower's rebased working stamp ({@link
   * DeliveryDroughtView#lastNetworkDeliveryStamp}). A named seam so the choice is pinned by {@code
   * Regression_forge_partition_no_delivery_veto}: reading the veto from the working stamp re-arms
   * its clock on every partition-watch fire / stall reconnect and the 300 s veto never trips (the
   * d2 7-orphan shape).
   *
   * @param drought the delivery-drought view the producer is wired to ({@code null} ⇒ no follower
   *     yet ⇒ fail open)
   * @return the anchor stamp, or {@code null} for fail-open when there is none
   */
  public static MultiPeerFollower.NetworkDeliveryStamp noDeliveryVetoStamp(
      DeliveryDroughtView drought) {
    return drought == null ? null : drought.vetoDeliveryAnchor();
  }

  /**
   * The mode-aware no-delivery forge-veto decision: suppress a leader slot once NO
   * network-delivered block has landed for {@code windowMillis} or longer. Unlike the ahead-fork
   * veto (which needs bean ahead of every peer) and the partition veto (which needs a confirmed
   * reconnect failure), this is a pure delivery-clock bound — it fires wherever bean keeps leading
   * slots through a silent follow, including behind-or-level (the darwin-2 shape, where frozen peer
   * views kept every evidence-gated veto quiet). The delivery clock is the F1 anchor ({@link
   * DeliveryDroughtView#vetoDeliveryAnchor}) — reset only on a genuine network delivery — never the
   * rebased working stamp.
   *
   * <p><b>Fail-open on every uncertain path:</b> OFF ⇒ never; no delivery baseline yet (cold boot,
   * genesis, a single-producer devnet that never delivers) ⇒ never — "we WERE delivering, then it
   * stopped" is false; not LIVE (no peer connected right now AND no peer tip observed within the
   * window — our peers all disappeared, or a sole producer / single-peer) ⇒ never — a drought with
   * nobody to deliver is meaningless, and a vanished peer set must never veto forever; no stamp yet
   * ⇒ never; a non-positive window (misconfigured) ⇒ never; a stamp from the future (clock skew) ⇒
   * never. A healthy quiet stretch (a Poisson gap far below the window) forges normally.
   *
   * <p><b>Dominant-producer note.</b> Liveness is presence, not delivery share: a producer that
   * holds ~95% of stake with one small peer connected IS live, and the minority's gaps past the
   * window (P(gap &gt; 300 s) ≈ 47% at f=0.05 for a 5% peer) suppress its slots. That is the veto
   * working as designed (no network block for a full window is a real fork risk), but the window
   * must then cover ~15 expected MINORITY blocks — or the gate stays OFF/MONITOR on such a net.
   * Size it from MONITOR data; the default 300 s suits edge producers on dense nets.
   *
   * @param mode the {@code --forge-no-delivery-veto} rollout mode
   * @param baselineSeen whether ≥1 genuine network delivery was observed since process start
   *     ({@code MultiPeerFollower.networkDeliveryBaselineSeen})
   * @param connectedPeers how many peers are connected RIGHT NOW (F3 liveness: {@link
   *     DeliveryDroughtView#connectedPeerCount}); negative ⇒ unknown ⇒ treated as absent
   * @param networkTipObservedAtMillis wall-clock millis a peer tip was last observed (a live
   *     follow's announcement), or a negative value if never — covers the transient where the peer
   *     set momentarily drains during a reconnect while tips were recently seen
   * @param lastDeliveryAtMillis wall-clock millis of the last network-delivered adoption (the F1
   *     anchor), or a negative value if none was stamped yet
   * @param nowMillis wall-clock now (millis)
   * @param windowMillis the suppression window (millis); {@code <= 0} ⇒ never vetoes
   */
  public static NoDeliveryVetoDecision noDeliveryVetoDecision(
      NodeConfig.ForgeVetoMode mode,
      boolean baselineSeen,
      int connectedPeers,
      long networkTipObservedAtMillis,
      long lastDeliveryAtMillis,
      long nowMillis,
      long windowMillis) {
    if (mode == null
        || mode == NodeConfig.ForgeVetoMode.OFF
        || !baselineSeen
        || lastDeliveryAtMillis < 0
        || windowMillis <= 0) {
      return NoDeliveryVetoDecision.FORGE;
    }
    // F3 LIVE rule (never sticky): peers present NOW, or a peer tip observed within the window.
    // A sticky "a tip was EVER observed" vetoes forever once the peer set vanishes; presence +
    // recency do not.
    boolean live =
        connectedPeers > 0
            || (networkTipObservedAtMillis >= 0
                && nowMillis - networkTipObservedAtMillis < windowMillis);
    if (!live) {
      return NoDeliveryVetoDecision.FORGE;
    }
    long droughtMillis = nowMillis - lastDeliveryAtMillis;
    if (droughtMillis < 0 || droughtMillis < windowMillis) {
      return NoDeliveryVetoDecision.FORGE;
    }
    return mode == NodeConfig.ForgeVetoMode.ENFORCE
        ? NoDeliveryVetoDecision.VETO
        : NoDeliveryVetoDecision.MONITOR_LOG;
  }

  /**
   * #137: the late-spin decision for one leader slot — forge now, wait for a fresh tip, or skip.
   */
  public enum ForgeAction {
    /** The current tip is a fresh, best, valid parent — forge {@code S} on it now. */
    FORGE,
    /**
     * Not forgeable yet but within the late-spin window — await the next tip event and re-decide.
     */
    WAIT,
    /** The window expired (or the slot is already taken) — skip rather than forge a born-orphan. */
    SKIP
  }

  /**
   * #137: decide whether to forge leader slot {@code leaderSlot} on the current adopted tip, wait
   * briefly for a fresher one, or skip. Leadership for {@code leaderSlot} is already established by
   * the caller (VRF); this is the pure decision the event-driven {@code LateForgeSpinner} loops
   * over. See event-driven-forge-veto.md.
   *
   * <ul>
   *   <li><b>SKIP</b> if {@code tipSlot >= leaderSlot} — the chain already reached our slot, so we
   *       cannot build a valid parent (a parent must strictly precede the block) and the slot is
   *       gone.
   *   <li><b>FORGE</b> if the tip is a fresh, best, valid parent: not {@link #tipTooStaleToForge}
   *       AND {@link #onBestValidatedChain}.
   *   <li>otherwise <b>WAIT</b> while {@code nowMillis < deadlineMillis} (the late-spin window),
   *       else <b>SKIP</b>.
   * </ul>
   */
  public static ForgeAction forgeAction(
      long tipSlot,
      long tipBlockNo,
      long leaderSlot,
      long wallClockSlot,
      long nowMillis,
      long deadlineMillis,
      long maxSlotsBehind,
      long bestCandidateBlockNo,
      boolean followingNetwork) {
    return forgeAction(
        tipSlot,
        tipBlockNo,
        leaderSlot,
        wallClockSlot,
        nowMillis,
        deadlineMillis,
        maxSlotsBehind,
        bestCandidateBlockNo,
        followingNetwork,
        onBestValidatedChain(tipBlockNo, bestCandidateBlockNo));
  }

  /**
   * As {@link #forgeAction(long, long, long, long, long, long, long, long, boolean)} but with the
   * fork-choice verdict supplied by the caller: {@code forkChoiceOk} is the result of the VRF-aware
   * {@link #onBestValidatedChain(SelectView, BestCandidateTip, boolean, ChainOrder)}, so the
   * ENFORCE late spin applies the same equal-height Praos tiebreak as the OFF/MONITOR gate.
   */
  public static ForgeAction forgeAction(
      long tipSlot,
      long tipBlockNo,
      long leaderSlot,
      long wallClockSlot,
      long nowMillis,
      long deadlineMillis,
      long maxSlotsBehind,
      long bestCandidateBlockNo,
      boolean followingNetwork,
      boolean forkChoiceOk) {
    if (tipSlot >= leaderSlot) {
      return ForgeAction.SKIP; // can't forge slot S on a parent at/after S — the slot is taken
    }
    boolean forgeable =
        !tipTooStaleToForge(tipSlot, wallClockSlot, maxSlotsBehind, followingNetwork)
            && forkChoiceOk;
    if (forgeable) {
      return ForgeAction.FORGE;
    }
    return nowMillis < deadlineMillis ? ForgeAction.WAIT : ForgeAction.SKIP;
  }

  /**
   * Whether bean is synced enough to lead a slot, on two independent axes: not behind the best
   * announced network tip, and — when that announcement is stale — not behind wall-clock (the
   * blind-follow backstop, see the class doc).
   *
   * @param beanTipSlot bean's adopted ChainDb tip slot, or a negative value if there is no tip yet
   * @param networkTipSlot the best peer-announced tip slot (already clamped to wall-clock), or a
   *     negative value if no peer has announced a tip yet
   * @param wallClockSlot the current wall-clock slot, or a negative value if unknown
   * @param networkTipFresh whether a peer announcement was observed recently enough to trust the
   *     announced tip as live (false ⇒ the follow may be stalled/blind)
   * @param maxSlotsBehind the announced-tip tolerance (see {@link #MAX_SLOTS_BEHIND})
   * @param maxSlotsBehindWallClock the backstop tolerance (see {@link #MAX_SLOTS_BEHIND_WALLCLOCK})
   */
  static boolean caughtUp(
      long beanTipSlot,
      long networkTipSlot,
      long wallClockSlot,
      boolean networkTipFresh,
      long maxSlotsBehind,
      long maxSlotsBehindWallClock) {
    // The height-less form: the wall-clock backstop is UNCONDITIONALLY active (no validated
    // peer-height signal to gate it), preserving the pre-FORGE-3 behaviour for callers without a
    // candidate chain (the height-less legacyForgeSkip overload and the direct unit tests).
    return caughtUp(
        beanTipSlot,
        networkTipSlot,
        wallClockSlot,
        networkTipFresh,
        maxSlotsBehind,
        maxSlotsBehindWallClock,
        /* behindNetworkByHeight= */ true);
  }

  /**
   * FORGE-3: {@link #caughtUp} with the wall-clock backstop <b>gated on the validated
   * peer-ahead-by-height signal</b>. The announced-tip axis (a peer's tip slot &gt; {@code
   * maxSlotsBehind} ahead of ours) is unchanged — a peer that positively announces a higher slot is
   * always trusted evidence bean is behind. But the second, wall-clock axis (a stale signal + a tip
   * trailing wall-clock) now fires only when {@code behindNetworkByHeight} also holds.
   *
   * <p><b>Why.</b> On a low-density net (leios/magic-164: f=0.05, 1 s slots ⇒ 70-180 s block gaps)
   * the signal legitimately goes stale between blocks (peers sit silent in {@code await-reply}) and
   * a <em>current head</em> is legitimately far behind wall-clock — even when it IS the true tip.
   * So the wall-clock axis alone is not evidence of a blind/stalled follow: a stale signal with no
   * peer ahead is a normal inter-block gap, and bean MUST forge on the current head. The correct
   * "we are behind" signal is the network, not the clock — {@link #behindNetworkByHeight} (a
   * validated cross-peer candidate two or more blocks higher — one above is a fair slot battle, not
   * a stall — which a liar cannot inflate). This mirrors the exact #177 recalibration of the {@link
   * LegacySkip#TIP_TOO_STALE} floor, applied here to the backstop too.
   *
   * @param behindNetworkByHeight whether a validated cross-peer candidate chain is at least two
   *     blocks higher than bean's tip (gates the wall-clock backstop; false ⇒ backstop suppressed,
   *     so a normal low-density gap forges — one block above is a fair slot battle, not a stall)
   */
  static boolean caughtUp(
      long beanTipSlot,
      long networkTipSlot,
      long wallClockSlot,
      boolean networkTipFresh,
      long maxSlotsBehind,
      long maxSlotsBehindWallClock,
      boolean behindNetworkByHeight) {
    if (networkTipSlot < 0 && wallClockSlot < 0) {
      return true; // nothing known at all ⇒ no evidence we are behind (fail-open)
    }
    if (beanTipSlot < 0) {
      // No adopted tip yet. We are "behind" only if a network tip is actually KNOWN (a chain exists
      // to catch up to) — then wait. With NO known network tip (networkTipSlot < 0: the
      // sole-producer
      // / from-genesis bootstrap), bean IS the genesis producer; there is nothing to catch up to,
      // so
      // forge (fail-open). The old unconditional `false` deadlocked a snapshot-less devnet whose
      // systemStart is in the past (wall-clock > 0, so the all-unknown fail-open above does not
      // fire):
      // no tip ⇒ "behind" ⇒ never forge ⇒ no tip. Once bean forges, beanTipSlot ≥ 0 and this branch
      // no longer applies (the running-max/stale-tip backstops below take over).
      return networkTipSlot < 0;
    }
    if (networkTipSlot >= 0 && networkTipSlot - beanTipSlot > maxSlotsBehind) {
      return false; // behind the best announced network tip (both ≥ 0: no overflow)
    }
    if (behindNetworkByHeight
        && !networkTipFresh
        && wallClockSlot >= 0
        && wallClockSlot - beanTipSlot > maxSlotsBehindWallClock) {
      // FORGE-3: a stale signal + trailing wall-clock is a blind/stalled follow ONLY when a
      // validated peer is actually ahead by height. On a normal low-density gap (no peer ahead)
      // this
      // does not fire, so the current head forges rather than mis-skipping a winnable slot.
      return false;
    }
    return true;
  }
}
