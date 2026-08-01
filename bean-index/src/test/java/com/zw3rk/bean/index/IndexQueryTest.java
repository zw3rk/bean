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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.kalxas.adapter.LedgerAddressAdapter;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Query layer: pattern resolution + spentness/range filters + ordering (ADR-0011; rules 4/8). */
final class IndexQueryTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");

  private final OutputRef refA0 =
      new OutputRef(Fixtures.txId(0x10), 0); // addrA, created 100, spent 200
  private final OutputRef refB =
      new OutputRef(Fixtures.txId(0x10), 1); // addrB, BEAN, created 100, unspent
  private final OutputRef refA1 =
      new OutputRef(Fixtures.txId(0x20), 0); // addrA, created 200, unspent

  private IndexQuery q;

  @BeforeEach
  void setUp() {
    InMemoryIndex idx = new InMemoryIndex();
    MultiAsset beanBundle = Fixtures.oneAsset(bean, 7);
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x10,
                        List.of(),
                        List.of(
                            Fixtures.adaOut(addrA, 1_000_000L),
                            Fixtures.assetOut(addrB, 2_000_000L, beanBundle)))))));
    idx.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x20,
                        List.of(Fixtures.input(0x10, 0)),
                        List.of(Fixtures.adaOut(addrA, 900_000L)))))));
    q = new IndexQuery(idx);
  }

  private static List<OutputRef> refs(List<Match> ms) {
    return ms.stream().map(Match::ref).toList();
  }

  @Test
  void anyReturnsEverythingOldestFirst() {
    assertEquals(3, q.query(Pattern.any()).size());
  }

  @Test
  void addressPatternWithSpentness() {
    assertEquals(
        List.of(refA0, refA1), refs(q.query(new Pattern.Address(addrA)))); // created 100 then 200
    assertEquals(List.of(refA1), refs(q.query(new Pattern.Address(addrA), MatchFilter.unspent())));
    assertEquals(List.of(refA0), refs(q.query(new Pattern.Address(addrA), MatchFilter.spent())));
  }

  @Test
  void credentialPatterns() {
    assertEquals(
        2, q.query(new Pattern.Payment(LedgerAddressAdapter.paymentCredentialOf(addrA))).size());
    assertEquals(
        2, q.query(new Pattern.Stake(LedgerAddressAdapter.stakeCredentialOf(addrA))).size());
  }

  @Test
  void assetPatternsWholePolicyAndSpecific() {
    assertEquals(
        List.of(refB), refs(q.query(new Pattern.Asset(bean.policyId(), bean.assetName()))));
    assertEquals(
        List.of(refB), refs(q.query(new Pattern.Asset(bean.policyId(), null)))); // whole policy
  }

  @Test
  void outputReferencePattern() {
    assertEquals(List.of(refA1), refs(q.query(new Pattern.OutputReference(refA1))));
    assertTrue(
        q.query(new Pattern.OutputReference(new OutputRef(Fixtures.txId(0x99), 0))).isEmpty());
  }

  @Test
  void mostRecentFirstOrdering() {
    assertEquals(
        List.of(refA1, refA0),
        refs(
            q.query(
                new Pattern.Address(addrA),
                MatchFilter.ALL.withOrder(MatchFilter.Order.MOST_RECENT_FIRST))));
  }

  @Test
  void createdSlotRange() {
    assertEquals(1, q.query(Pattern.any(), MatchFilter.ALL.withCreatedAfter(200)).size());
    assertEquals(2, q.query(Pattern.any(), MatchFilter.ALL.withCreatedBefore(100)).size());
  }

  @Test
  void spentSlotRangeExcludesUnspent() {
    assertEquals(
        List.of(refA0),
        refs(q.query(new Pattern.Address(addrA), MatchFilter.ALL.withSpentAfter(200))));
    assertTrue(q.query(new Pattern.Address(addrA), MatchFilter.ALL.withSpentBefore(199)).isEmpty());
  }
}
