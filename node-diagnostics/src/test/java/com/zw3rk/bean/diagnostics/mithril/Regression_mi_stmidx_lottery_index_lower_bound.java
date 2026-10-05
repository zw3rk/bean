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
package com.zw3rk.bean.diagnostics.mithril;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * MI-STMIDX — the STM lottery index bound was upper-only ({@code index > m}), leaving every index
 * {@code <= 0} legal.
 *
 * <p><b>Severity.</b> Each index is an independent lottery draw and distinct indices each count
 * once toward the quorum {@code k} (mainnet: {@code k = 1944}, {@code m = 16948}). With no lower
 * bound a party has ~2^63 extra draws instead of {@code m}. A single genuinely registered signer —
 * committed under the epoch's AVK, holding a real BLS key — could grind indices {@code 0, -1, -2,
 * …} offline, keep {@code k} winners, and pass every remaining check unchanged: the indices are
 * distinct, the count reaches {@code k}, the Merkle batch membership holds (they really are in the
 * commitment) and the aggregate BLS verifies (it really is their signature). The result is a
 * standard certificate for a protocol message the committee never certified.
 *
 * <p>That matters because {@code MithrilSnapshotVerification} → {@code
 * MithrilCertificateChain.verifyChain} → {@code MithrilStmVerifier.verify} is the trust root for
 * the Mithril snapshot bean bootstraps from. {@code linksTo} pins each AVK back to the
 * genesis-signed certificate, so an attacker cannot invent an AVK — but they do not need to, only
 * to be one of the registered signers already inside it.
 *
 * <p><b>Why this tests the predicate and not {@code verify(cert)} end-to-end.</b> Reaching the
 * bound through the public entry point needs a certificate carrying a real BLS {@code sigma} and a
 * real AVK, because {@code verify} is fail-closed: it catches every {@code RuntimeException} and
 * returns {@code false}. A synthetic certificate with a junk {@code sigma} therefore returns {@code
 * false} both before and after the fix — the bug is invisible through that door. Forging material
 * that makes an out-of-range index observably WIN would mean reproducing the very attack described
 * above. So the bound is verified directly, at the smallest seam that can distinguish the two
 * behaviours, and the reasoning above records what the end-to-end case would cost.
 */
final class Regression_mi_stmidx_lottery_index_lower_bound {

  /** Mainnet signer-registration parameters (aggregator {@code /epoch-settings}). */
  private static final long M = 16_948;

  @Test
  @DisplayName("negative indices are refused — they are not lottery draws at all")
  void negativeIndicesAreOutOfRange() {
    assertFalse(MithrilStmVerifier.indexInRange(-1, M), "-1 is not a legal lottery index");
    assertFalse(
        MithrilStmVerifier.indexInRange(Long.MIN_VALUE, M),
        "the whole negative range is out of bounds — it is the bulk of the forged-quorum draws");
  }

  @Test
  @DisplayName("the legal 0..m range verifies, both boundaries included")
  void theLegalRangeIncludesZero() {
    assertTrue(
        MithrilStmVerifier.indexInRange(0, M),
        "0 is a legal draw: upstream signers draw 0..m (mithril-stm signer.rs:82)");
    assertTrue(MithrilStmVerifier.indexInRange(1, M), "1 is a legal index");
    assertTrue(MithrilStmVerifier.indexInRange(M / 2, M), "an interior index is legal");
    assertTrue(MithrilStmVerifier.indexInRange(M, M), "m itself is legal (the bound is inclusive)");
  }

  @Test
  @DisplayName("indices above m are still refused — the original upper bound is preserved")
  void aboveMIsStillOutOfRange() {
    assertFalse(MithrilStmVerifier.indexInRange(M + 1, M), "m+1 exceeds the party's draws");
    assertFalse(MithrilStmVerifier.indexInRange(Long.MAX_VALUE, M), "and so does the far end");
  }
}
