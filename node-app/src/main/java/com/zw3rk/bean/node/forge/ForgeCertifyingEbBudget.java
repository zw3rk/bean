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
package com.zw3rk.bean.node.forge;

/**
 * The wall-time budget of the EB build of a CERTIFYING RB, a safety net for the one-shot
 * certificate. That build runs synchronously before the RB is signed. A build that finds the budget
 * spent at one of its checkpoints gives up its EB, and the RB forges cert-only (nil announcement),
 * exactly as when the certified closure is not held.
 *
 * <p>The budget runs from the START OF THE SLOT (wall clock), less the time the pending-block and
 * mempool-reconcile gates waited in that slot ({@link ForgeSlotWait}), so it covers the forge's own
 * work before the build: the certify decision ({@code certFor}), the closure lookup and decode, and
 * a TIP_MOVED re-forge of the same slot (which does not restart it). The gate waits are left out
 * because they are bounded on their own ({@code reconcileWait=600}, {@code pendingWait=400} on
 * darwin-2): counted, a 400 ms budget would cut every certifying EB that followed a long wait. On
 * darwin-2 neither gate waited on any led slot in 12 h (r25/r26) and a certifying parent is at
 * least 14 slots old, so the exclusion is normally 0. The checks sit at the build's phase
 * boundaries: after the snapshot, the rebase, {@code forgeState}, {@code rulesForSlot}, the
 * descendant withholding, the EB share, the EB reference-script walk and the EB composition cut.
 * The bound is therefore: the EB work ends at most one check segment past the budget (the longest
 * is the EB reference-script walk, 92-209 ms on darwin-2 on 2026-11-03), plus the unbudgeted tail
 * after the last check: the EB reservation and forge in {@code reserveOverflowAnnouncement} (the
 * {@code forge-eb-phases} line, 1-32 ms live), then signing and append. It is not a hard deadline.
 *
 * <p>{@code -Dcardano.bean.forge.certifyingEbBudgetMs=<ms>}, default {@value #DEFAULT_MS}; {@code
 * 0} turns it off; larger values saturate at {@link #MAX_MS}. The default sits above every
 * certifying build predicted for darwin-2 after the linear rebase (done 189-301 ms after the slot
 * start over the 32 certifying slots of 2026-11-03), so it does not fire in normal operation. Read
 * at each use so a test can set it.
 */
public final class ForgeCertifyingEbBudget {

  /** System property: the budget in milliseconds; {@code 0} (or less) disables it. */
  public static final String PROPERTY = "cardano.bean.forge.certifyingEbBudgetMs";

  /** The default budget (ms). */
  public static final long DEFAULT_MS = 400L;

  /**
   * The largest budget (ms): its nanoseconds stay far below {@code Long.MAX_VALUE}, so a deadline
   * computed from it never wraps into the past (which would cut every certifying EB).
   */
  public static final long MAX_MS = Long.MAX_VALUE / 4 / 1_000_000L;

  private ForgeCertifyingEbBudget() {}

  /**
   * The configured budget in milliseconds: {@code 0} when off, at most {@link #MAX_MS}, the default
   * when unparsable.
   */
  public static long configuredMs() {
    try {
      return saturate(Long.parseLong(System.getProperty(PROPERTY, Long.toString(DEFAULT_MS))));
    } catch (NumberFormatException e) {
      return DEFAULT_MS;
    }
  }

  /** {@code ms} clamped to {@code [0, MAX_MS]}. */
  public static long saturate(long ms) {
    return Math.max(0L, Math.min(MAX_MS, ms));
  }
}
