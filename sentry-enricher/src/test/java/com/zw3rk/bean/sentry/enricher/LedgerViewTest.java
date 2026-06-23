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
  void resolvesSpendsAndCatchesDoubleSpendsWithContender() {
    LedgerView v = new LedgerView();

    // txA (block blkA) creates two outputs; no inputs → accepted.
    assertEquals(Verdict.ACCEPTED, v.classify("blkA", "aa", List.of(), 2).verdict());

    // txB (blkB) spends aa#0 — resolvable + unspent → accepted; aa#0 becomes spent-by blkB.
    assertEquals(Verdict.ACCEPTED, v.classify("blkB", "bb", List.of("aa#0"), 1).verdict());

    // txC (blkC) double-spends aa#0 → DOUBLE_SPENT, naming blkB as the contender.
    LedgerView.Result c = v.classify("blkC", "cc", List.of("aa#0"), 1);
    assertEquals(Verdict.DOUBLE_SPENT, c.verdict());
    assertEquals("blkB", c.contendingBlock());

    // txD spends an outref never seen in our window → unresolved, no contender.
    LedgerView.Result d = v.classify("blkD", "dd", List.of("99#0"), 1);
    assertEquals(Verdict.UNRESOLVED, d.verdict());
    assertEquals("", d.contendingBlock());

    // txE spends aa#1 (still unspent) AND bb#0 (created by txB) → both resolvable → accepted.
    assertEquals(Verdict.ACCEPTED, v.classify("blkE", "ee", List.of("aa#1", "bb#0"), 1).verdict());
  }

  @Test
  void doubleSpendNamesTheFirstSpenderNotTheLatest() {
    LedgerView v = new LedgerView();
    v.classify("blkA", "aa", List.of(), 1); // creates aa#0
    assertEquals(Verdict.ACCEPTED, v.classify("blkB", "bb", List.of("aa#0"), 0).verdict());
    // A third spender still names the FIRST spender (blkB) as the contender, not blkB-the-second.
    LedgerView.Result c = v.classify("blkC", "cc", List.of("aa#0"), 0);
    assertEquals(Verdict.DOUBLE_SPENT, c.verdict());
    assertEquals("blkB", c.contendingBlock());
    LedgerView.Result d = v.classify("blkD", "dd", List.of("aa#0"), 0);
    assertEquals("blkB", d.contendingBlock());
  }

  @Test
  void stateRoundTripsThroughSerialization() throws Exception {
    LedgerView a = new LedgerView();
    a.classify("blkA", "aa", List.of(), 2); // aa#0, aa#1 unspent
    a.classify("blkB", "bb", List.of("aa#0"), 1); // aa#0 spent-by blkB; bb#0 unspent
    java.io.StringWriter sw = new java.io.StringWriter();
    try (java.io.BufferedWriter w = new java.io.BufferedWriter(sw)) {
      a.writeState(w);
    }
    LedgerView b = new LedgerView();
    for (String line : sw.toString().split("\n")) {
      b.readStateLine(line);
    }
    // The restored view knows aa#0 is spent (contender blkB) and aa#1/bb#0 are still spendable.
    LedgerView.Result ds = b.classify("blkC", "cc", List.of("aa#0"), 0);
    assertEquals(Verdict.DOUBLE_SPENT, ds.verdict());
    assertEquals("blkB", ds.contendingBlock());
    assertEquals(Verdict.ACCEPTED, b.classify("blkD", "dd", List.of("aa#1", "bb#0"), 0).verdict());
  }

  @Test
  void staysBoundedUnderAnUnboundedOutputStream() {
    LedgerView v = new LedgerView(16); // tiny cap to force eviction
    for (int i = 0; i < 1000; i++) {
      v.classify("blk" + i, "tx" + i, List.of(), 4); // 4 outputs each → far exceeds the cap
    }
    // The tracked set never exceeds the cap (the OOM lesson): old outrefs are evicted.
    org.junit.jupiter.api.Assertions.assertEquals(true, v.trackedCount() <= 16);
  }
}
