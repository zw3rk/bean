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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.WitnessSet.Redeemer;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Spend-redeemer attribution by the canonical (sorted) input order (ADR-0011; rules 4/8). */
final class SpendRedeemerTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);

  private static WitnessSet withSpendRedeemer(int index, byte[] datum) {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(new Redeemer(Redeemer.Tag.SPEND, index, datum, new byte[] {0x00}, 0L, 0L)));
  }

  @Test
  void attributesRedeemerToSpentInput() {
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(Fixtures.btx(Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L)))))));

    byte[] datum = {(byte) 0xd8, 0x79, (byte) 0x80};
    Transaction spend = Fixtures.tx(0x20, List.of(Fixtures.input(0x10, 0)), List.of(Fixtures.adaOut(addrB, 900_000L)));
    idx.apply(new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btx(spend, withSpendRedeemer(0, datum), null, true))));

    Match.Spend s = idx.getMatch(new OutputRef(Fixtures.txId(0x10), 0)).orElseThrow().spent().orElseThrow();
    assertEquals(0, s.inputIndex());
    assertArrayEquals(datum, s.redeemer());
  }

  @Test
  void attributionFollowsSortedInputOrder() {
    InMemoryIndex idx = new InMemoryIndex();
    // Two creating txs so inputs (tx01#0) and (tx02#0) both exist; sorted order is [01, 02].
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(Fixtures.tx(0x01, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L)))),
                Fixtures.btx(Fixtures.tx(0x02, List.of(), List.of(Fixtures.adaOut(addrB, 1_000_000L)))))));

    byte[] datum = {0x01};
    // Spend both; the single redeemer is at sorted index 1 (the tx02 input).
    Transaction spend =
        Fixtures.tx(
            0x20,
            List.of(Fixtures.input(0x02, 0), Fixtures.input(0x01, 0)), // decode order reversed on purpose
            List.of(Fixtures.adaOut(addrA, 1_900_000L)));
    idx.apply(new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btx(spend, withSpendRedeemer(1, datum), null, true))));

    Match.Spend low = idx.getMatch(new OutputRef(Fixtures.txId(0x01), 0)).orElseThrow().spent().orElseThrow();
    assertEquals(0, low.inputIndex(), "tx01 sorts first");
    assertFalse(low.hasRedeemer(), "no redeemer at sorted index 0");

    Match.Spend high = idx.getMatch(new OutputRef(Fixtures.txId(0x02), 0)).orElseThrow().spent().orElseThrow();
    assertEquals(1, high.inputIndex(), "tx02 sorts second");
    assertArrayEquals(datum, high.redeemer(), "redeemer at sorted index 1 -> tx02 input");
  }
}
