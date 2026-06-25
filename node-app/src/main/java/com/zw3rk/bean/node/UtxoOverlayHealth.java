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

import java.util.OptionalLong;

/**
 * A cheap startup/on-demand health check for the no-gap invariant between the two persisted views
 * of the chain position: the UTxO overlay (what {@code query utxo} serves) and the durable
 * chain-store tip (#74, #75). It compares only the two slot numbers — no scan — so it is safe to
 * run at startup and on demand.
 *
 * <p>The invariant: <b>the overlay point must never exceed the durable chain-store tip.</b> When it
 * does, a restart lost the chain store's volatile (&lt;k) blocks above its durable tip while the
 * overlay checkpoint persisted further; the follow then re-fetches the window the overlay raced
 * past but {@link com.zw3rk.bean.node.localclient.SnapshotUtxoLsm#apply}'s idempotency guard
 * would silently SKIP re-applying it — a permanent gap in {@code query utxo} (a real 10,000-ADA
 * funding UTxO vanished this way, root-caused live on magic-164, 2026-06-25). {@link Verdict#AHEAD}
 * flags exactly that.
 *
 * <p>It also reports {@link Verdict#FAR_BEHIND} when the overlay lags the chain store by more than
 * {@code behindThresholdSlots} — not the invariant violation, but a large lag worth surfacing (a
 * long re-follow ahead, possibly a divergent restart). {@link Verdict#OK} is the healthy case
 * (overlay at, or sanely behind, the chain-store tip).
 */
public record UtxoOverlayHealth(
    Verdict verdict, OptionalLong overlaySlot, OptionalLong chainStoreSlot, long divergenceSlots) {

  /** The health verdict over the overlay-point vs chain-store-tip comparison. */
  public enum Verdict {
    /** Overlay at, or sanely behind, the chain-store tip — the invariant holds. */
    OK,
    /**
     * The overlay point is AHEAD of the durable chain-store tip — the no-gap invariant is violated;
     * {@code query utxo} may be gapped until the overlay is realigned + the window re-followed.
     */
    AHEAD,
    /** The overlay lags the chain-store tip by more than the sane threshold (a long re-follow). */
    FAR_BEHIND
  }

  /** A behind-lag of more than this many slots is reported as {@link Verdict#FAR_BEHIND}. */
  public static final long DEFAULT_BEHIND_THRESHOLD_SLOTS = 50_000L;

  /**
   * Compare the overlay point against the durable chain-store tip. Either may be absent (a cold
   * start with no overlay, or an empty chain store) — absence is healthy (no divergence to judge).
   *
   * @param overlaySlot the overlay's applied/resume slot, or empty
   * @param chainStoreSlot the durable chain-store tip slot, or empty
   * @param behindThresholdSlots a behind-lag larger than this is {@link Verdict#FAR_BEHIND}
   */
  public static UtxoOverlayHealth check(
      OptionalLong overlaySlot, OptionalLong chainStoreSlot, long behindThresholdSlots) {
    if (overlaySlot.isEmpty() || chainStoreSlot.isEmpty()) {
      return new UtxoOverlayHealth(Verdict.OK, overlaySlot, chainStoreSlot, 0);
    }
    long over = overlaySlot.getAsLong();
    long store = chainStoreSlot.getAsLong();
    if (over > store) {
      // The invariant violation: the overlay raced ahead of the durable chain-store tip.
      return new UtxoOverlayHealth(Verdict.AHEAD, overlaySlot, chainStoreSlot, over - store);
    }
    long behind = store - over;
    if (behind > behindThresholdSlots) {
      return new UtxoOverlayHealth(Verdict.FAR_BEHIND, overlaySlot, chainStoreSlot, behind);
    }
    return new UtxoOverlayHealth(Verdict.OK, overlaySlot, chainStoreSlot, behind);
  }

  /** {@link #check} with the {@link #DEFAULT_BEHIND_THRESHOLD_SLOTS}. */
  public static UtxoOverlayHealth check(OptionalLong overlaySlot, OptionalLong chainStoreSlot) {
    return check(overlaySlot, chainStoreSlot, DEFAULT_BEHIND_THRESHOLD_SLOTS);
  }

  /** Whether the no-gap invariant is violated (the overlay is ahead of the chain store). */
  public boolean isInvariantViolated() {
    return verdict == Verdict.AHEAD;
  }

  /**
   * A LOUD, operator-facing one-line message — the warning a startup banner / health query prints.
   * {@link Verdict#OK} returns a quiet confirmation; the divergent verdicts lead with {@code ⚠}.
   */
  public String message() {
    return switch (verdict) {
      case AHEAD ->
          String.format(
              "⚠ UTxO overlay point (slot %d) is AHEAD of the chain-store tip (slot %d) by %d"
                  + " slot(s) — query utxo may be gapped; a clean re-sync is recommended (or let"
                  + " the follower realign + re-apply the window, #74/#75).",
              overlaySlot.orElse(-1), chainStoreSlot.orElse(-1), divergenceSlots);
      case FAR_BEHIND ->
          String.format(
              "⚠ UTxO overlay point (slot %d) lags the chain-store tip (slot %d) by %d slot(s) — a"
                  + " long re-follow lies ahead (possibly a divergent restart).",
              overlaySlot.orElse(-1), chainStoreSlot.orElse(-1), divergenceSlots);
      case OK ->
          String.format(
              "✓ UTxO overlay (slot %s) ≤ chain-store tip (slot %s) — no-gap invariant holds.",
              overlaySlot.isPresent() ? overlaySlot.getAsLong() : "—",
              chainStoreSlot.isPresent() ? chainStoreSlot.getAsLong() : "—");
    };
  }
}
