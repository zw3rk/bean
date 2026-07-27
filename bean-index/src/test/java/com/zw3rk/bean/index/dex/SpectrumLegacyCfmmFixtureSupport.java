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
package com.zw3rk.bean.index.dex;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Shared Spectrum/Splash live pool fixtures for local decoder-readiness tests. */
public final class SpectrumLegacyCfmmFixtureSupport {

  private static final HexFormat HEX = HexFormat.of();

  private SpectrumLegacyCfmmFixtureSupport() {}

  public static PoolFixture legacyCfmmV1() {
    return loadPool("/dex/splash-spectrum/cfmm-v1/pool-e022.properties");
  }

  public static PoolFixture cfmmV5() {
    return loadPool("/dex/splash-spectrum/cfmm-v5/pool-a866.properties");
  }

  public static PoolFixture cfmmV6() {
    return loadPool("/dex/splash-spectrum/cfmm-v6/pool-89bb.properties");
  }

  public static PoolFixture weightedV2() {
    return loadPool("/dex/splash-spectrum/weighted-v2/pool-2435.properties");
  }

  public static DexRegistry localRegistry() {
    return new DexRegistry(List.of(new SpectrumLegacyCfmm()));
  }

  public static DexRegistry splashCurrentLocalRegistry() {
    return new DexRegistry(List.of(new SplashCurrentCfmm()));
  }

  public static DexRegistry splashWeightedLocalRegistry() {
    return new DexRegistry(List.of(new SplashWeightedV2()));
  }

  private static PoolFixture loadPool(String resource) {
    Properties p = loadProperties(resource);
    return new PoolFixture(
        required(p, "surface"),
        required(p, "tx_id"),
        longValue(p, "output_index"),
        required(p, "address"),
        longValue(p, "coin"),
        longValue(p, "block_no"),
        hex(p, "inline_datum"),
        required(p, "api_pool_id"),
        asset(p, "pool_nft"),
        bigInt(p, "pool_nft_quantity"),
        asset(p, "asset_y"),
        bigInt(p, "asset_y_quantity"),
        asset(p, "lq_token"),
        bigInt(p, "lq_token_quantity"),
        longValue(p, "api_pool_fee_num_x"));
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = SpectrumLegacyCfmmFixtureSupport.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static AssetId asset(Properties p, String prefix) {
    return new AssetId(
        HEX.parseHex(required(p, prefix + "_policy")), HEX.parseHex(required(p, prefix + "_name")));
  }

  private static byte[] hex(Properties p, String key) {
    return HEX.parseHex(required(p, key));
  }

  private static long longValue(Properties p, String key) {
    return Long.parseLong(required(p, key));
  }

  private static BigInteger bigInt(Properties p, String key) {
    return new BigInteger(required(p, key));
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  public record PoolFixture(
      String surface,
      String txId,
      long outputIndex,
      String address,
      long coin,
      long blockNo,
      byte[] inlineDatum,
      String poolId,
      AssetId poolNft,
      BigInteger poolNftQuantity,
      AssetId assetY,
      BigInteger assetYQuantity,
      AssetId lqToken,
      BigInteger lqTokenQuantity,
      long apiPoolFeeNumX) {
    public PoolFixture {
      inlineDatum = inlineDatum.clone();
    }

    @Override
    public byte[] inlineDatum() {
      return inlineDatum.clone();
    }

    public byte[] addressBytes() {
      return Bech32.decode(address).data();
    }

    public MultiAsset value() {
      Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
      quantities.put(poolNft, poolNftQuantity);
      quantities.put(assetY, assetYQuantity);
      quantities.put(lqToken, lqTokenQuantity);
      return new MultiAsset(quantities);
    }

    public PoolFixture withBalances(long coin, BigInteger assetYQuantity) {
      return new PoolFixture(
          surface,
          txId,
          outputIndex,
          address,
          coin,
          blockNo,
          inlineDatum,
          poolId,
          poolNft,
          poolNftQuantity,
          assetY,
          assetYQuantity,
          lqToken,
          lqTokenQuantity,
          apiPoolFeeNumX);
    }

    public IngestBlock block(int hashFill, int txIdFill) {
      Transaction.Output out =
          new Transaction.Output(
              addressBytes(),
              new Transaction.Value(coin, KalxasFixtures.toLedger(value())),
              0,
              0,
              null,
              new Transaction.Output.OutputDatum(null, inlineDatum()));
      return new IngestBlock(
          Fixtures.point(blockNo, hashFill),
          blockNo,
          List.of(Fixtures.btx(Fixtures.tx(txIdFill, List.of(), List.of(out)))));
    }
  }
}
