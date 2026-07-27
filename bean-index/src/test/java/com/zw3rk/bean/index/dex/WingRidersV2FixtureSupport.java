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

import com.zw3rk.bean.cbor.CborWriter;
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
import java.util.Optional;
import java.util.Properties;

public final class WingRidersV2FixtureSupport {

  private static final HexFormat HEX = HexFormat.of();

  private WingRidersV2FixtureSupport() {}

  public static Case adaWrt() {
    PoolFixture before =
        loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-8c09.properties");
    PoolFixture after =
        loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-8c09.properties");
    ScoopFixture scoop = loadScoop("/dex/wingriders-v2/scoops/ada-wrt-8c09.properties");
    return new Case(before, after, scoop);
  }

  public static Case adaWrtAdaToWrt() {
    PoolFixture before =
        loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-9ab50.properties");
    PoolFixture after =
        loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-8c09.properties");
    ScoopFixture scoop = loadScoop("/dex/wingriders-v2/scoops/ada-wrt-9ab50.properties");
    return new Case(before, after, scoop);
  }

  public static Case adaWrtAddLiquidity() {
    PoolFixture before =
        loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-61d6.properties");
    PoolFixture after =
        loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-61d6.properties");
    ScoopFixture scoop =
        loadScoop("/dex/wingriders-v2/scoops/add-liquidity-ada-wrt-61d6.properties");
    return new Case(before, after, scoop);
  }

  public static Case adaWrtWithdrawLiquidity() {
    PoolFixture before =
        loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-61d6.properties");
    PoolFixture after =
        loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-1e39.properties");
    ScoopFixture scoop =
        loadScoop("/dex/wingriders-v2/scoops/withdraw-liquidity-ada-wrt-1e39.properties");
    return new Case(before, after, scoop);
  }

  public static Case adaWrtTreasuryExtraction() {
    PoolFixture before =
        loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-8c09.properties");
    BigInteger treasuryA = BigInteger.valueOf(before.coin()).subtract(before.expectedReserveA());
    BigInteger treasuryB = before.assetBQuantity().subtract(before.expectedReserveB());
    BigInteger extractedAda = BigInteger.valueOf(1_000_000L);
    BigInteger extractedWrt = BigInteger.valueOf(50_000_000L);
    if (treasuryA.compareTo(extractedAda) <= 0 || treasuryB.compareTo(extractedWrt) <= 0) {
      throw new IllegalStateException(
          "WingRiders treasury fixture lacks synthetic extraction headroom");
    }
    PoolFixture after =
        new PoolFixture(
            before.txId() + "-treasury",
            BigInteger.valueOf(before.coin()).subtract(extractedAda).longValueExact(),
            compactPoolDatum(
                before.assetB(),
                treasuryA.subtract(extractedAda),
                treasuryB.subtract(extractedWrt)),
            before.blockNo() + 1,
            before.validityToken(),
            before.lpToken(),
            before.assetB(),
            before.assetBQuantity().subtract(extractedWrt),
            before.expectedReserveA(),
            before.expectedReserveB());
    ScoopFixture scoop =
        new ScoopFixture(
            before.txId() + "-treasury",
            before.blockNo() + 1,
            before.blockNo() + 1,
            BigInteger.ZERO,
            BigInteger.ZERO);
    return new Case(before, after, scoop);
  }

  public static Case adaWrtTreasuryRewardAccrual() {
    PoolFixture before =
        loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-8c09.properties");
    BigInteger treasuryA = BigInteger.valueOf(before.coin()).subtract(before.expectedReserveA());
    BigInteger treasuryB = before.assetBQuantity().subtract(before.expectedReserveB());
    BigInteger rewardedAda = BigInteger.valueOf(2_000_000L);
    BigInteger rewardedWrt = BigInteger.valueOf(75_000_000L);
    PoolFixture after =
        new PoolFixture(
            before.txId() + "-reward",
            BigInteger.valueOf(before.coin()).add(rewardedAda).longValueExact(),
            compactPoolDatum(
                before.assetB(), treasuryA.add(rewardedAda), treasuryB.add(rewardedWrt)),
            before.blockNo() + 1,
            before.validityToken(),
            before.lpToken(),
            before.assetB(),
            before.assetBQuantity().add(rewardedWrt),
            before.expectedReserveA(),
            before.expectedReserveB());
    ScoopFixture scoop =
        new ScoopFixture(
            before.txId() + "-reward",
            before.blockNo() + 1,
            before.blockNo() + 1,
            BigInteger.ZERO,
            BigInteger.ZERO);
    return new Case(before, after, scoop);
  }

  private static PoolFixture loadPool(String resource) {
    Properties p = loadProperties(resource);
    Optional<AssetId> assetB = assetRef(p, "asset_b");
    return new PoolFixture(
        required(p, "tx_id"),
        longValue(p, "coin"),
        hex(p, "inline_datum"),
        longValue(p, "block_no"),
        asset(p, "validity_token"),
        asset(p, "lp_token"),
        assetB.orElseThrow(),
        bigInt(p, "asset_b_quantity"),
        bigInt(p, "expected_reserve_a"),
        bigInt(p, "expected_reserve_b"));
  }

  private static ScoopFixture loadScoop(String resource) {
    Properties p = loadProperties(resource);
    return new ScoopFixture(
        required(p, "tx_id"),
        longValue(p, "slot"),
        longValue(p, "block_no"),
        bigInt(p, "expected_delta_reserve_a"),
        bigInt(p, "expected_delta_reserve_b"));
  }

  private static IngestBlock block(
      PoolFixture pool, long slot, int hashFill, long blockNo, int txidFill) {
    Transaction.Output out =
        new Transaction.Output(
            poolAddress(),
            new Transaction.Value(pool.coin(), KalxasFixtures.toLedger(pool.value())),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, pool.inlineDatum()));
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(txidFill, List.of(), List.of(out)))));
  }

  private static byte[] poolAddress() {
    byte[] paymentCredential = HEX.parseHex(WingRidersV2.POOL_CRED_HEX);
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    for (int i = 29; i < address.length; i++) {
      address[i] = 0x07;
    }
    return address;
  }

  private static byte[] compactPoolDatum(
      AssetId assetB, BigInteger treasuryA, BigInteger treasuryB) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(2);
    w.writeBytes(HEX.parseHex(WingRidersV2.REQUEST_CRED_HEX));
    w.writeTag(121).writeArrayHeader(4);
    writeAssetPair(w, Optional.empty(), Optional.of(assetB));
    w.writeUInt(1);
    w.writeInteger(treasuryA);
    w.writeInteger(treasuryB);
    return w.toByteArray();
  }

  private static void writeAssetPair(
      CborWriter w, Optional<AssetId> assetA, Optional<AssetId> assetB) {
    w.writeTag(121).writeArrayHeader(2);
    writeAsset(w, assetA);
    writeAsset(w, assetB);
  }

  private static void writeAsset(CborWriter w, Optional<AssetId> asset) {
    w.writeTag(121).writeArrayHeader(2);
    if (asset.isEmpty()) {
      w.writeBytes(new byte[0]).writeBytes(new byte[0]);
    } else {
      w.writeBytes(asset.get().policyId()).writeBytes(asset.get().assetName());
    }
  }

  private static Optional<AssetId> assetRef(Properties p, String prefix) {
    String policy = p.getProperty(prefix + "_policy", "").trim();
    String name = p.getProperty(prefix + "_name", "").trim();
    if (policy.isEmpty() && name.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(asset(policy, name));
  }

  private static AssetId asset(Properties p, String prefix) {
    return asset(required(p, prefix + "_policy"), required(p, prefix + "_name"));
  }

  private static AssetId asset(String policyHex, String nameHex) {
    return new AssetId(HEX.parseHex(policyHex), HEX.parseHex(nameHex));
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = WingRidersV2FixtureSupport.class.getResourceAsStream(resource)) {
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

  public record Case(PoolFixture before, PoolFixture after, ScoopFixture scoop) {
    public IngestBlock beforeBlock() {
      return block(before, scoop.slot() - 1, 0x71, scoop.blockNo() - 1, 0x71);
    }

    public IngestBlock afterBlock() {
      return block(after, scoop.slot(), 0x72, scoop.blockNo(), 0x72);
    }
  }

  public record PoolFixture(
      String txId,
      long coin,
      byte[] inlineDatum,
      long blockNo,
      AssetId validityToken,
      AssetId lpToken,
      AssetId assetB,
      BigInteger assetBQuantity,
      BigInteger expectedReserveA,
      BigInteger expectedReserveB) {
    String poolId() {
      return HEX.formatHex(lpToken.assetName());
    }

    MultiAsset value() {
      Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
      quantities.put(validityToken, BigInteger.ONE);
      quantities.put(lpToken, BigInteger.ONE);
      quantities.put(assetB, assetBQuantity);
      return new MultiAsset(quantities);
    }
  }

  public record ScoopFixture(
      String txId,
      long slot,
      long blockNo,
      BigInteger expectedDeltaReserveA,
      BigInteger expectedDeltaReserveB) {}
}
