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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.kalxas.model.AssetId;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** CNT ClickHouse row rendering for {@code sentry.cnt_asset}. */
final class CntAssetRowsTest {

  @Test
  void rendersCntAssetJsonEachRowWithRegistryMetadata() {
    AssetId bean = KalxasFixtures.asset(0x0A, "BEAN");
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x10,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(
                                Fixtures.baseAddress(0x01, 0x02),
                                2_000_000L,
                                KalxasFixtures.toLedger(KalxasFixtures.oneAsset(bean, 7)))),
                        KalxasFixtures.toLedger(KalxasFixtures.oneAsset(bean, 7)))))));

    Cip26Registry cip26 =
        new Cip26Registry()
            .register(
                new Cip26Entry(
                    Cip26Registry.subjectOf(bean),
                    "Bean \"Token\"",
                    "BEAN",
                    6,
                    null,
                    null,
                    null));

    String row = CntAssetRows.row("mainnet", index, bean, cip26);
    assertTrue(row.contains("\"network\":\"mainnet\""), row);
    assertTrue(row.contains("\"policy_id\":\"" + HexFormat.of().formatHex(bean.policyId())));
    assertTrue(row.contains("\"asset_name\":\"" + HexFormat.of().formatHex(bean.assetName())));
    assertTrue(row.contains("\"fingerprint\":\"" + AssetFingerprint.of(bean) + "\""), row);
    assertTrue(row.contains("\"supply\":7"), row);
    assertTrue(row.contains("\"holder_count\":1"), row);
    assertTrue(row.contains("\"first_mint_slot\":100"), row);
    assertTrue(row.contains("\"ticker\":\"BEAN\""), row);
    assertTrue(row.contains("\"decimals\":6"), row);
    assertTrue(row.contains("\"name\":\"Bean \\\"Token\\\"\""), row);
  }

  @Test
  void doesNotOverloadCntAssetWithUnmodeledMetadataPayloads() {
    AssetId bean = KalxasFixtures.asset(0x0A, "BEAN");
    Cip26Registry cip26 =
        new Cip26Registry()
            .register(
                new Cip26Entry(
                    Cip26Registry.subjectOf(bean),
                    "Bean Token",
                    "BEAN",
                    6,
                    "ignored description",
                    "https://bean.example",
                    "iVBORw0KGgo="));

    String row = CntAssetRows.row("mainnet", bean, BigInteger.ONE, 1, OptionalLong.of(1), cip26);

    assertTrue(row.contains("\"ticker\":\"BEAN\""), row);
    assertTrue(row.contains("\"decimals\":6"), row);
    assertTrue(row.contains("\"name\":\"Bean Token\""), row);
    for (String unsupported :
        List.of("description", "url", "logo", "metadata_source", "cip25", "cip68")) {
      assertFalse(row.contains("\"" + unsupported + "\""), row);
    }
  }

  @Test
  void rendersClickHouseSafeDefaultsWhenRegistryMetadataIsMissing() {
    AssetId bean = KalxasFixtures.asset(0x0A, "BEAN");
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x10,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(
                                Fixtures.baseAddress(0x01, 0x02),
                                2_000_000L,
                                KalxasFixtures.toLedger(KalxasFixtures.oneAsset(bean, 7)))),
                        KalxasFixtures.toLedger(KalxasFixtures.oneAsset(bean, 7)))))));

    String row = CntAssetRows.row("mainnet", index, bean, new Cip26Registry());
    assertTrue(row.contains("\"first_mint_slot\":100"), row);
    assertTrue(row.contains("\"ticker\":\"\""), row);
    assertTrue(row.contains("\"decimals\":0"), row);
    assertTrue(row.contains("\"name\":\"\""), row);
    assertTrue(!row.contains(":null"), row);
  }
}
