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
package com.zw3rk.bean.sentry.enricher;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.sentry.enricher.LedgerView.Verdict;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The quarantined UTXO-rule view: input-existence + double-spend, over a self-accumulated UTxO. */
final class LedgerViewTest {

  @Test
  void resolvesSpendsAndCatchesDoubleSpends() {
    LedgerView v = new LedgerView();

    // txA has no resolvable parents in our window but creates two outputs (txA#0, txA#1). With no
    // inputs to resolve it is trivially accepted, and its outputs enter the unspent set.
    assertEquals(Verdict.ACCEPTED, v.classify("aa", List.of(), 2));

    // txB spends txA#0 — resolvable + unspent → accepted; txA#0 becomes spent.
    assertEquals(Verdict.ACCEPTED, v.classify("bb", List.of("aa#0"), 1));

    // txC tries to spend txA#0 again — already spent → a double-spend (the headline adversarial
    // signal).
    assertEquals(Verdict.DOUBLE_SPENT, v.classify("cc", List.of("aa#0"), 1));

    // txD spends an outref never seen in our window (created before capture) → unresolved, not
    // invalid.
    assertEquals(Verdict.UNRESOLVED, v.classify("dd", List.of("99#0"), 1));

    // txE spends txA#1 (still unspent) AND bb#0 (created by txB) → both resolvable → accepted.
    assertEquals(Verdict.ACCEPTED, v.classify("ee", List.of("aa#1", "bb#0"), 1));
  }

  @Test
  void doubleSpendWithinASingleClassifyChainIsCaught() {
    LedgerView v = new LedgerView();
    v.classify("aa", List.of(), 1); // creates aa#0
    assertEquals(Verdict.ACCEPTED, v.classify("bb", List.of("aa#0"), 0)); // spends aa#0
    // A second spender of aa#0, even immediately after, is a double-spend.
    assertEquals(Verdict.DOUBLE_SPENT, v.classify("cc", List.of("aa#0"), 0));
  }

  @Test
  void staysBoundedUnderAnUnboundedOutputStream() {
    LedgerView v = new LedgerView(16); // tiny cap to force eviction
    for (int i = 0; i < 1000; i++) {
      v.classify("tx" + i, List.of(), 4); // 4 outputs each → far exceeds the cap
    }
    // The tracked set never exceeds the cap (the OOM lesson): old outrefs are evicted.
    org.junit.jupiter.api.Assertions.assertEquals(true, v.trackedCount() <= 16);
  }
}
