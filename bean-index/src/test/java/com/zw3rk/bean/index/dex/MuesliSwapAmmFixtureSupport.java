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

public final class MuesliSwapAmmFixtureSupport {

  private static final HexFormat HEX = HexFormat.of();

  private MuesliSwapAmmFixtureSupport() {}

  public static Case testPoolSwap() {
    PoolFixture before =
        loadPool("/dex/muesliswap/amm/pool-muesliswaptestpool-before-6cba.properties");
    PoolFixture after = loadPool("/dex/muesliswap/amm/pool-muesliswaptestpool-6cba.properties");
    SwapFixture swap = loadSwap("/dex/muesliswap/amm/swap-muesliswaptestpool-6cba.properties");
    return new Case(before, after, swap);
  }

  public static NonSwapCase worldMobileWithdraw() {
    PoolFixture before =
        loadPool("/dex/muesliswap/amm/pool-worldmobile-withdraw-before-1750.properties");
    PoolFixture after =
        loadPool("/dex/muesliswap/amm/pool-worldmobile-withdraw-after-1750.properties");
    NonSwapFixture nonSwap = loadNonSwap("/dex/muesliswap/amm/withdraw-worldmobile-1750.properties");
    return new NonSwapCase(before, after, nonSwap);
  }

  public static NonSwapCase sundaeDeposit() {
    PoolFixture before = loadPool("/dex/muesliswap/amm/pool-sundae-deposit-before-7169.properties");
    PoolFixture after = loadPool("/dex/muesliswap/amm/pool-sundae-deposit-after-7169.properties");
    NonSwapFixture nonSwap = loadNonSwap("/dex/muesliswap/amm/deposit-sundae-7169.properties");
    return new NonSwapCase(before, after, nonSwap);
  }

  private static PoolFixture loadPool(String resource) {
    Properties p = loadProperties(resource);
    return new PoolFixture(
        required(p, "tx_id"),
        longValue(p, "coin"),
        hex(p, "inline_datum"),
        longValue(p, "block_no"),
        asset(p, "pool_nft"),
        asset(p, "pool_token"),
        bigInt(p, "pool_token_quantity"),
        asset(p, "factory"));
  }

  private static SwapFixture loadSwap(String resource) {
    Properties p = loadProperties(resource);
    return new SwapFixture(
        required(p, "tx_id"),
        longValue(p, "slot"),
        longValue(p, "block_no"),
        required(p, "pool_nft_name"),
        asset(p, "asset_out"),
        bigInt(p, "expected_delta_reserve_a"),
        bigInt(p, "expected_delta_reserve_b"),
        bigInt(p, "expected_amount_in"),
        bigInt(p, "expected_amount_out"));
  }

  private static NonSwapFixture loadNonSwap(String resource) {
    Properties p = loadProperties(resource);
    return new NonSwapFixture(
        required(p, "tx_id"),
        longValue(p, "slot"),
        longValue(p, "block_no"),
        required(p, "pool_nft_name"),
        asset(p, "pool_token"),
        bigInt(p, "expected_delta_reserve_a"),
        bigInt(p, "expected_delta_reserve_b"));
  }

  private static IngestBlock block(PoolFixture pool, long slot) {
    Transaction.Output out =
        new Transaction.Output(
            poolAddress(),
            new Transaction.Value(
                pool.coin(), KalxasFixtures.toLedger(pool.value())),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, pool.inlineDatum()));
    Transaction tx = new Transaction(HEX.parseHex(pool.txId()), List.of(), List.of(out), 0L);
    return new IngestBlock(
        Fixtures.point(slot, (int) (slot & 0xff)), pool.blockNo(), List.of(Fixtures.btx(tx)));
  }

  private static byte[] poolAddress() {
    byte[] paymentCredential = HEX.parseHex(MuesliSwapAmm.POOL_CRED_HEX);
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    for (int i = 29; i < address.length; i++) {
      address[i] = 0x07;
    }
    return address;
  }

  private static AssetId asset(Properties p, String prefix) {
    return asset(required(p, prefix + "_policy"), required(p, prefix + "_name"));
  }

  private static AssetId asset(String policyHex, String nameHex) {
    return new AssetId(HEX.parseHex(policyHex), HEX.parseHex(nameHex));
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = MuesliSwapAmmFixtureSupport.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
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

  public record Case(PoolFixture before, PoolFixture after, SwapFixture swap) {
    public IngestBlock beforeBlock() {
      return block(before, swap.slot() - 1);
    }

    public IngestBlock afterBlock() {
      return block(after, swap.slot());
    }
  }

  public record NonSwapCase(PoolFixture before, PoolFixture after, NonSwapFixture nonSwap) {
    public IngestBlock beforeBlock() {
      return block(before, nonSwap.slot() - 1);
    }

    public IngestBlock afterBlock() {
      return block(after, nonSwap.slot());
    }
  }

  public record PoolFixture(
      String txId,
      long coin,
      byte[] inlineDatum,
      long blockNo,
      AssetId poolNft,
      AssetId poolToken,
      BigInteger poolTokenQuantity,
      AssetId factory) {
    public String poolId() {
      return HEX.formatHex(poolNft.assetName());
    }

    public MultiAsset value() {
      Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
      quantities.put(poolNft, BigInteger.ONE);
      quantities.put(poolToken, poolTokenQuantity);
      quantities.put(factory, BigInteger.ONE);
      return new MultiAsset(quantities);
    }
  }

  public record SwapFixture(
      String txId,
      long slot,
      long blockNo,
      String poolId,
      AssetId assetOut,
      BigInteger expectedDeltaReserveA,
      BigInteger expectedDeltaReserveB,
      BigInteger expectedAmountIn,
      BigInteger expectedAmountOut) {}

  public record NonSwapFixture(
      String txId,
      long slot,
      long blockNo,
      String poolId,
      AssetId poolToken,
      BigInteger expectedDeltaReserveA,
      BigInteger expectedDeltaReserveB) {}
}
