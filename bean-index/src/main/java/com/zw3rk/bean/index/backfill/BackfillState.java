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
package com.zw3rk.bean.index.backfill;

/**
 * The lifecycle of a {@link BackfillJob}. A backfill runs entirely against a <em>shadow</em>
 * output, so the live index sees exactly two transitions from a reader's perspective: nothing (the
 * job is {@link #RUNNING}/{@link #SWAPPING}) until the atomic swap makes it {@link #DONE}, or
 * nothing at all if it ends {@link #ABORTED}/{@link #FAILED} (live untouched).
 */
public enum BackfillState {
  /** Constructed but not yet started. */
  PENDING,
  /** Folding the settled block store into the shadow output. */
  RUNNING,
  /** Fold complete; performing the atomic swap (EXCHANGE TABLES / pointer flip). */
  SWAPPING,
  /** Swapped in successfully — the shadow is now live. */
  DONE,
  /**
   * Aborted before the swap (operator abort, or an empty fold under the empty-guard). Live
   * untouched.
   */
  ABORTED,
  /** Failed with an error before the swap. The shadow is discarded; live untouched. */
  FAILED
}
