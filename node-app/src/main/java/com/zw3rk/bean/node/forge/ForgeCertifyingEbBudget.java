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
 * certificate. That build runs synchronously before the RB is signed; a build still running when
 * the budget is spent gives up its EB at the next phase checkpoint, and the RB forges cert-only
 * (nil announcement), exactly as when the certified closure is not held. The certificate is never
 * delayed past the budget plus one phase: the checks sit between phases, so the overshoot is
 * bounded by the longest single phase (the EB reference-script walk, 92-209 ms on darwin-2 on
 * 2026-11-03).
 *
 * <p>{@code -Dcardano.bean.forge.certifyingEbBudgetMs=<ms>}, default {@value #DEFAULT_MS}; {@code
 * 0} turns it off. The default sits above every certifying build predicted for darwin-2 after the
 * linear rebase (154-283 ms over the 32 certifying slots of 2026-11-03), so it does not fire in
 * normal operation. Read at each use so a test can set it.
 */
public final class ForgeCertifyingEbBudget {

  /** System property: the budget in milliseconds; {@code 0} (or less) disables it. */
  public static final String PROPERTY = "cardano.bean.forge.certifyingEbBudgetMs";

  /** The default budget (ms). */
  public static final long DEFAULT_MS = 400L;

  private ForgeCertifyingEbBudget() {}

  /** The configured budget in milliseconds; {@code 0} when off, the default when unparsable. */
  public static long configuredMs() {
    try {
      return Math.max(0L, Long.parseLong(System.getProperty(PROPERTY, Long.toString(DEFAULT_MS))));
    } catch (NumberFormatException e) {
      return DEFAULT_MS;
    }
  }
}
