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
 * The switch for per-transaction forge facts (forge-precompute plan, item 1): the reference-script
 * measure and the EB closure entry are computed once per held transaction and reused by every body
 * and EB build, instead of being re-derived on each. Default on since 2026-11-04 (a 12 h live A/B
 * on magic-164: certifying-path forge median 305 to 199 ms, no lost forge); {@code
 * -Dcardano.bean.forge.txFacts=false} restores the old path unchanged. The facts live in {@link
 * com.zw3rk.bean.ledger.conway.TxForgeFacts}, one per held transaction.
 *
 * <p>The property is read at each use so a test can toggle it; production sets it once on the
 * command line.
 */
public final class ForgeTxFacts {

  /** System property that switches per-transaction forge facts off ({@code false}). */
  public static final String PROPERTY = "cardano.bean.forge.txFacts";

  private ForgeTxFacts() {}

  /**
   * Whether per-transaction forge facts are on: true unless {@link #PROPERTY} is {@code false}
   * (case-insensitive). Unset, empty or any other value means on.
   */
  public static boolean enabled() {
    return !"false".equalsIgnoreCase(System.getProperty(PROPERTY, "true").trim());
  }

  /**
   * The boot-line verdict: {@code on}, or {@code off(<reason>)}. A mempool-less producer has no
   * held transaction to carry a fact, so the flag cannot take effect there.
   */
  public static String describe(boolean mempoolPresent) {
    if (!enabled()) {
      return "off(txFacts=false)";
    }
    return mempoolPresent ? "on" : "off(no mempool)";
  }
}
