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
package com.zw3rk.bean.ledger.conway;

import java.util.Locale;

/**
 * How the {@link Mempool} disposes of a submitted transaction.
 *
 * <p>The mode is <em>orthogonal</em> to how much ledger state is loaded (relaxed witness-only vs
 * full Conway phase-1 — see {@link Mempool}) and to phase-2 enforcement. In every mode the mempool
 * runs the same validation and the forge/diffuse set holds only fully-valid transactions — no mode
 * can make the node forge a fundamentally invalid one. The mode only governs what happens to a
 * transaction the node judges invalid: discard it, or surface it to a {@link TxObserver}.
 */
public enum AdmissionMode {
  /**
   * Reject (and drop) any transaction that fails validation. The default, and the hardening target:
   * a strict mempool must never admit a fundamentally invalid transaction, and it is the only
   * stance a forging/relaying node should run.
   */
  STRICT,

  /**
   * Decode and classify every transaction and surface it — including invalid ones — to the {@link
   * TxObserver} instead of discarding it silently. The substrate for a later passive listener /
   * sentry that captures whatever crosses the network. It still never admits an invalid transaction
   * to the forge/diffuse set; it only changes whether a rejected transaction is recorded rather
   * than dropped.
   */
  LENIENT;

  /**
   * Parse a mode name (case-insensitive, surrounding whitespace ignored), defaulting to {@link
   * #STRICT} when {@code value} is {@code null} or blank. Throws {@link IllegalArgumentException}
   * on an unknown name — so a typo in a {@code --admission-mode} flag or {@code
   * BEAN_ADMISSION_MODE} env fails loudly rather than silently running the wrong policy.
   */
  public static AdmissionMode parse(String value) {
    if (value == null || value.isBlank()) {
      return STRICT;
    }
    return valueOf(value.trim().toUpperCase(Locale.ROOT));
  }
}
