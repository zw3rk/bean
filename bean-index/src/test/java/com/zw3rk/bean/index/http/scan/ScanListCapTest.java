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
package com.zw3rk.bean.index.http.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * INDEX-5 (finding C5): the cardanoscan-compat list routes ({@code utxoList}, {@code address}, and
 * {@code holdersByAsset}) folded an address/asset's <b>entire</b> match set into one in-heap JSON
 * response. A whale address (10^5–10^6 UTxOs) or a widely-held token then allocates hundreds of MB
 * per request. Each list is now hard-capped at {@code MAX_LIST_ITEMS}, and the response carries a
 * {@code "truncated"} flag so a client knows the page is partial.
 */
final class ScanListCapTest {

  /**
   * Mirrors ScanAddressApi/ScanAssetApi MAX_LIST_ITEMS (private) — kept equal to Page.MAX_LIMIT.
   */
  private static final int CAP = 1000;

  private final byte[] whale = Fixtures.baseAddress(0x11, 0x22);
  private final AssetId popular = Fixtures.asset(0x0B, "POP");

  /** One block: {@code count} distinct ada outputs, all to the {@code whale} address. */
  private InMemoryIndex whaleUtxoIndex(int count) {
    List<Transaction.Output> outs = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      outs.add(Fixtures.adaOut(whale, 1_000_000L + i));
    }
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        new IngestBlock(
            Fixtures.point(100, 0xB1),
            1,
            List.of(Fixtures.btx(Fixtures.tx(0x10, List.of(), outs)))));
    return index;
  }

  /**
   * One minting block: {@code count} outputs each carrying 1 {@code popular}, to distinct holders.
   */
  private InMemoryIndex manyHoldersIndex(int count) {
    List<Transaction.Output> outs = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      // (i%200, i/200) is injective over [0, 1200) → distinct base addresses (distinct holders).
      byte[] holder = Fixtures.baseAddress(i % 200, i / 200);
      outs.add(Fixtures.assetOut(holder, 2_000_000L, Fixtures.oneAsset(popular, 1)));
    }
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        new IngestBlock(
            Fixtures.point(200, 0xC2),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(0x20, List.of(), outs, Fixtures.oneAsset(popular, count))))));
    return index;
  }

  private static int count(String json, String needle) {
    int n = 0;
    for (int i = json.indexOf(needle); i >= 0; i = json.indexOf(needle, i + needle.length())) {
      n++;
    }
    return n;
  }

  @Test
  void utxoListCapsAWhaleAddress() {
    ScanAddressApi api = new ScanAddressApi(whaleUtxoIndex(CAP + 5));
    String json = api.utxoList(whale);
    assertEquals(CAP, count(json, "\"txId\":"), "utxos must be capped at MAX_LIST_ITEMS");
    assertTrue(
        json.contains("\"truncated\":true"), json.substring(0, Math.min(200, json.length())));
  }

  @Test
  void utxoListBelowCapIsNotTruncated() {
    ScanAddressApi api = new ScanAddressApi(whaleUtxoIndex(3));
    String json = api.utxoList(whale);
    assertEquals(3, count(json, "\"txId\":"));
    assertTrue(json.contains("\"truncated\":false"), json);
  }

  @Test
  void addressRouteCapsAWhale() {
    ScanAddressApi api = new ScanAddressApi(whaleUtxoIndex(CAP + 5));
    String json = api.address(whale);
    assertTrue(count(json, "\"txId\":") <= CAP, "utxo rows must be bounded");
    assertTrue(
        json.contains("\"truncated\":true"), json.substring(0, Math.min(200, json.length())));
  }

  @Test
  void holdersByAssetCapsAPopularToken() {
    ScanAssetApi api = new ScanAssetApi(manyHoldersIndex(CAP + 5));
    String json = api.holdersByAsset(KalxasFixtures.asset(popular));
    assertEquals(CAP, count(json, "\"quantity\":"), "holders must be capped at MAX_LIST_ITEMS");
    assertTrue(
        json.contains("\"holderCount\":" + (CAP + 5)),
        "true holder count preserved: " + json.substring(0, Math.min(120, json.length())));
    assertTrue(
        json.contains("\"truncated\":true"), json.substring(0, Math.min(200, json.length())));
  }
}
