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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.kalxas.model.AssetId;
import java.math.BigInteger;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** CNT ClickHouse row rendering for {@code sentry.cnt_asset_metadata}. */
final class CntAssetMetadataRowsTest {

  private final AssetId bean = KalxasFixtures.asset(0x0A, "BEAN");

  @Test
  void rendersNullableMetadataFieldsWithExplicitSources() {
    TokenMetadata metadata =
        new TokenMetadata(
            "Reference Bean",
            "cip68",
            null,
            "",
            null,
            "",
            null,
            "",
            null,
            "",
            null,
            "",
            "ipfs://QmRef",
            "cip68",
            "image/png",
            "cip68",
            "cip68",
            Set.of("cip68"),
            100L,
            null,
            "",
            "2121212121212121212121212121212121212121212121212121212121212121",
            0L);

    String row = CntAssetMetadataRows.row("mainnet", bean, metadata);

    assertTrue(row.contains("\"network\":\"mainnet\""), row);
    assertTrue(row.contains("\"source\":\"cip68\""), row);
    assertTrue(row.contains("\"name\":\"Reference Bean\""), row);
    assertTrue(row.contains("\"name_source\":\"cip68\""), row);
    assertTrue(row.contains("\"decimals\":null"), row);
    assertTrue(row.contains("\"decimals_source\":\"\""), row);
    assertTrue(row.contains("\"image\":\"ipfs://QmRef\""), row);
    assertTrue(row.contains("\"image_source\":\"cip68\""), row);
    assertTrue(row.contains("\"media_type\":\"image/png\""), row);
    assertTrue(row.contains("\"media_type_source\":\"cip68\""), row);
    assertTrue(row.contains("\"properties_sources\":\"cip68\""), row);
    assertTrue(row.contains("\"slot_no\":100"), row);
    assertTrue(row.contains("\"block_no\":null"), row);
    assertTrue(
        row.contains(
            "\"reference_tx_id\":\"2121212121212121212121212121212121212121212121212121212121212121\""),
        row);
    assertTrue(row.contains("\"reference_index\":0"), row);
  }

  @Test
  void rendersCip26DecimalsWithoutClaimingCip68Decimals() {
    TokenMetadata metadata =
        new TokenMetadata(
            "Reference Bean",
            "cip68",
            "registry description",
            "cip26",
            "REG",
            "cip26",
            BigInteger.valueOf(6),
            "cip26",
            "https://bean.example",
            "cip26",
            "iVBORw0",
            "cip26",
            "ipfs://QmRef",
            "cip68",
            null,
            "",
            "cip68+cip26",
            Set.of("cip68"),
            100L,
            null,
            "",
            "2121212121212121212121212121212121212121212121212121212121212121",
            0L);

    String row = CntAssetMetadataRows.row("mainnet", bean, metadata);

    assertTrue(row.contains("\"source\":\"cip68+cip26\""), row);
    assertTrue(row.contains("\"decimals\":6"), row);
    assertTrue(row.contains("\"decimals_source\":\"cip26\""), row);
    assertTrue(!row.contains("\"decimals_source\":\"cip68\""), row);
    assertTrue(row.contains("\"logo\":\"iVBORw0\""), row);
    assertTrue(row.contains("\"logo_source\":\"cip26\""), row);
  }

  @Test
  void missingMetadataEmitsNoRow() {
    assertTrue(CntAssetMetadataRows.row("mainnet", bean, Optional.empty()).isEmpty());
  }
}
