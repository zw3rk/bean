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
import com.zw3rk.bean.node.ForgeSyncGate.ForgeAction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * #137 (T5): the event-driven bounded late-spin. At a leader slot whose adopted tip is momentarily
 * <em>stale</em> (the follow froze), rather than forge a guaranteed orphan or hard-skip, wait up to
 * {@code W} for the follow to deliver a fresh tip — woken the instant it lands via {@link
 * TipEvents} (no polling) — and forge on it (the block is still stamped the leader slot, a small
 * propagation handicap beats a certain orphan). See event-driven-forge-veto.md.
 *
 * <p><b>Authoritative tip from chainDb, wake from the bus.</b> The tip the decision reads comes
 * from a single {@link TipView} supplier (bean's {@code ChainDb} tip — which always exists, even
 * the snapshot tip before any adoption — read ONCE per iteration, #133); the bus is used only to
 * <em>wake</em> the spin when an adoption advances that tip. Capturing the bus generation before
 * each {@link ForgeSyncGate#forgeAction} closes the publish⇄await race.
 */
final class LateForgeSpinner {

  private LateForgeSpinner() {}

  /** The outcome of one leader slot's late-spin. */
  record Result(boolean shouldForge, long waitedMillis) {}

  /**
   * #133: a single adopted-tip snapshot — the {@code slotNo}/{@code blockNo} pair the spin decision
   * needs. Read ONCE per iteration via one {@link Supplier} call (the producer's supplier does one
   * {@code chainDb.tip()}), so the spin no longer reads the tip twice (once for the slot, once for
   * the block number) per iteration. {@link #NONE} is the no-tip sentinel (both {@code MIN_VALUE}),
   * matching the old {@code orElse(Long.MIN_VALUE)} on an empty tip.
   */
  record TipView(long slotNo, long blockNo, byte[] tipHash) {
    TipView {
      tipHash = tipHash == null ? null : tipHash.clone();
    }

    TipView(long slotNo, long blockNo) {
      this(slotNo, blockNo, null);
    }

    @Override
    public byte[] tipHash() {
      return tipHash == null ? null : tipHash.clone();
    }

    static final TipView NONE = new TipView(Long.MIN_VALUE, Long.MIN_VALUE, null);
  }

  /**
   * Decide whether to forge {@code leaderSlot} now, after a brief event-driven wait, or not at all.
   *
   * @param leaderSlot the slot bean was elected to lead (the block will be stamped this)
   * @param maxSlotsBehind {@code K} — beyond this many slots behind wall-clock the tip is too stale
   * @param windowMillis {@code W} — how long past the slot to wait for a fresh tip before skipping
   * @param wallClockSlot current wall-clock slot
   * @param nowMillis current wall-clock millis (e.g. {@code System::currentTimeMillis})
   * @param tip bean's adopted ChainDb tip snapshot (slot + block number), read ONCE per iteration
   * @param bestCandidateBlockNo the highest validated cross-peer candidate, or {@code MIN_VALUE}
   * @param followingNetwork false ⇒ sole producer / devnet ⇒ the wall-clock veto is disabled
   * @param tipEvents the bus the follow publishes adoptions on (the wake signal)
   * @return {@code shouldForge} plus how long the spin waited (for the forge-latency metric)
   */
  static Result awaitForgeableTip(
      long leaderSlot,
      long maxSlotsBehind,
      long windowMillis,
      LongSupplier wallClockSlot,
      LongSupplier nowMillis,
      Supplier<TipView> tip,
      LongSupplier bestCandidateBlockNo,
      boolean followingNetwork,
      TipEvents tipEvents) {
    return awaitForgeableTip(
        leaderSlot,
        maxSlotsBehind,
        windowMillis,
        wallClockSlot,
        nowMillis,
        tip,
        bestCandidateBlockNo,
        followingNetwork,
        tipEvents,
        null,
        null,
        false,
        null);
  }

  /**
   * Peras Wave P2: as the overload above, plus the follower-published normalized boosts. When
   * active, fork choice is the WEIGHTED gate (a shorter-but-heavier candidate skips; a
   * longer-but-lighter one no longer blocks via the height-only pre-check) — the AUDIT of this
   * class's raw-{@code blockNo} {@code onBestValidatedChain(t.blockNo(), bestBlockNo)} shortcut.
   * Null/inactive boosts ⇒ the legacy overload behaviour bit-for-bit.
   */
  static Result awaitForgeableTip(
      long leaderSlot,
      long maxSlotsBehind,
      long windowMillis,
      LongSupplier wallClockSlot,
      LongSupplier nowMillis,
      Supplier<TipView> tip,
      LongSupplier bestCandidateBlockNo,
      boolean followingNetwork,
      TipEvents tipEvents,
      Supplier<SelectView> ourTipView,
      Supplier<ForgeSyncGate.BestCandidateTip> bestCandidate,
      boolean abandonOwnForkAtEqualHeight,
      ChainOrder order,
      Supplier<ForgeSyncGate.WeightedBoosts> weightedBoosts) {
    // Legacy separate-supplier seam (tests): adapt to ONE snapshot read per iteration. The
    // production path uses the ForgeGateSnapshot overload below so (best, boosts) is atomic.
    return awaitForgeableTip(
        leaderSlot,
        maxSlotsBehind,
        windowMillis,
        wallClockSlot,
        nowMillis,
        tip,
        bestCandidateBlockNo,
        followingNetwork,
        tipEvents,
        ourTipView,
        () -> {
          ForgeSyncGate.WeightedBoosts b = weightedBoosts == null ? null : weightedBoosts.get();
          return new ForgeSyncGate.ForgeGateSnapshot(
              bestCandidate == null ? null : bestCandidate.get(),
              b == null ? ForgeSyncGate.WeightedBoosts.INACTIVE : b,
              null);
        },
        abandonOwnForkAtEqualHeight,
        order);
  }

  /**
   * Peras Wave P2 BLOCKER-3: as the weighted overload, but the best candidate AND its boosts come
   * from ONE atomic {@link ForgeSyncGate.ForgeGateSnapshot} read per iteration — never two
   * separate volatile reads that can tear (candidate A paired with candidate B's boosts while our
   * tip hash is unchanged). Null snapshot supplier / null snapshot ⇒ legacy height-only.
   */
  static Result awaitForgeableTip(
      long leaderSlot,
      long maxSlotsBehind,
      long windowMillis,
      LongSupplier wallClockSlot,
      LongSupplier nowMillis,
      Supplier<TipView> tip,
      LongSupplier bestCandidateBlockNo,
      boolean followingNetwork,
      TipEvents tipEvents,
      Supplier<SelectView> ourTipView,
      Supplier<ForgeSyncGate.ForgeGateSnapshot> forgeGateSnapshot,
      boolean abandonOwnForkAtEqualHeight,
      ChainOrder order) {
    long start = nowMillis.getAsLong();
    long deadline = start + windowMillis;
    while (true) {
      long generation =
          tipEvents.generation(); // capture BEFORE inspecting the tip (no lost wakeup)
      // #133: read the adopted tip ONCE per iteration (one chainDb.tip() via the supplier), then
      // use
      // both the slot and the block number from that single snapshot.
      TipView t = tip.get();
      long bestBlockNo = bestCandidateBlockNo.getAsLong();
      // BLOCKER-3: read the atomic snapshot ONCE — best + boosts from the same publication.
      ForgeSyncGate.ForgeGateSnapshot snap =
          forgeGateSnapshot == null ? null : forgeGateSnapshot.get();
      ForgeSyncGate.BestCandidateTip best = snap == null ? null : snap.best();
      ForgeSyncGate.WeightedBoosts boosts =
          snap == null ? null : snap.boostsForCurrentTip(t.tipHash());
      boolean forkChoiceOk;
      if (boosts != null
          && boosts.active()
          && ourTipView != null
          && snap != null
          && order != null) {
        SelectView ours = ourTipView.get();
        forkChoiceOk =
            (best == null || ours == null)
                ? ForgeSyncGate.onBestValidatedChain(t.blockNo(), bestBlockNo)
                : ForgeSyncGate.onBestValidatedChain(
                    ours, best, abandonOwnForkAtEqualHeight, order, boosts);
      } else {
        forkChoiceOk = ForgeSyncGate.onBestValidatedChain(t.blockNo(), bestBlockNo);
        if (forkChoiceOk
            && abandonOwnForkAtEqualHeight
            && ourTipView != null
            && snap != null
            && order != null) {
          if (best != null && best.view().blockNo() == t.blockNo()) {
            forkChoiceOk = ForgeSyncGate.onBestValidatedChain(ourTipView.get(), best, true, order);
          }
        }
      }
      ForgeAction action =
          ForgeSyncGate.forgeAction(
              t.slotNo(),
              t.blockNo(),
              leaderSlot,
              wallClockSlot.getAsLong(),
              nowMillis.getAsLong(),
              deadline,
              maxSlotsBehind,
              bestBlockNo,
              followingNetwork,
              forkChoiceOk);
      switch (action) {
        case FORGE -> {
          return new Result(true, nowMillis.getAsLong() - start);
        }
        case SKIP -> {
          return new Result(false, nowMillis.getAsLong() - start);
        }
        case WAIT -> {
          long remaining = deadline - nowMillis.getAsLong();
          if (remaining <= 0) {
            return new Result(false, nowMillis.getAsLong() - start); // window expired
          }
          tipEvents.awaitNext(generation, remaining); // woken on a fresh adoption or the deadline
        }
      }
    }
  }
}
