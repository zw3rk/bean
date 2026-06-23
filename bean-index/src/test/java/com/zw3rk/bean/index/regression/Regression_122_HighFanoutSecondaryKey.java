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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for #122 (ADR-0021). A high-fan-out secondary key — many UTxOs at <em>one</em> address
 * (a faucet / exchange / script address) or under one policy — must not degrade. The first
 * compact-multimap stored the value as an {@code OutputRef[]} grown by one per add: O(n) per add,
 * so O(n²) over a from-genesis fold for such a key, which <b>OOM'd the fold</b> (caught by the
 * re-profile, not a unit test — the baseline's per-key HashSet was O(1)-amortized and finished).
 * The fix promotes a key past {@code ARRAY_TO_SET_THRESHOLD} refs to a HashSet. This asserts a key
 * far past the threshold resolves every ref and unwinds cleanly on rollback (the promoted set is
 * mutated in place, so the rollback must remove the refs, not restore a stale reference).
 */
final class Regression_122_HighFanoutSecondaryKey {

  @Test
  void manyOutputsAtOneAddressResolveAndRollBackCleanly() {
    InMemoryIndex idx = new InMemoryIndex();
    byte[] addr = Fixtures.baseAddress(0x11, 0x22);

    int n = 100; // well past ARRAY_TO_SET_THRESHOLD (32) — forces the array→HashSet promotion
    List<Transaction.Output> outs = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      outs.add(Fixtures.adaOut(addr, 1_000_000L + i));
    }
    // One dummy input (spends nothing — the referenced output does not exist, so it is skipped)
    // keeps
    // the tx well-formed; the n outputs all land at the same address.
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(Fixtures.btx(Fixtures.tx(0x10, List.of(Fixtures.input(0x99, 0)), outs)))));

    assertEquals(
        n, idx.matchesByAddress(addr).size(), "every UTxO at the high-fan-out address resolves");

    idx.rollbackToOrigin();
    assertEquals(
        0,
        idx.matchesByAddress(addr).size(),
        "the high-fan-out key unwinds completely on rollback");
    assertTrue(idx.tip().isEmpty());
  }
}
