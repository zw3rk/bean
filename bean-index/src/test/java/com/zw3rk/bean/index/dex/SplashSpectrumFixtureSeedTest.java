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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Durable Splash/Spectrum live pool seeds for the future decoder cycle. */
final class SplashSpectrumFixtureSeedTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String CFMM_V1_POOL =
      "/dex/splash-spectrum/cfmm-v1/pool-e022.properties";

  @Test
  void liveCfmmV1PoolSeedPinsKoiosOutputShape() {
    PoolFixture fixture = loadPool(CFMM_V1_POOL);

    assertEquals("mainnet", required(fixture.properties(), "network"));
    assertEquals("cfmm_v1_pool", required(fixture.properties(), "surface"));
    assertEquals(
        "spectrum-finance/cardano-dex-contracts",
        required(fixture.properties(), "source_repo"));
    assertEquals(
        "c25c8ab7daf52871d29efd00d3dac236cc9d6a36",
        required(fixture.properties(), "source_revision"));
    assertEquals(
        "aa0873d0bfefbc869a108d84198a397a5df5984e",
        required(fixture.properties(), "source_blob_constants"));
    assertEquals(
        "cardano-dex-contracts-onchain/ErgoDex/PConstants.hs",
        required(fixture.properties(), "source_path_constants"));

    assertEquals(
        "e022c85728cad2c448c8f4d20b7bc31149ebeee951fa28f5ffa8598ec2584e24#0",
        fixture.ref());
    assertTrue(fixture.address().startsWith("addr1x"));
    assertTrue(fixture.stakeAddress().startsWith("stake1"));
    assertEquals(28, fixture.paymentCredential().length);
    assertEquals(
        fixture.paymentCredentialHex(),
        CardanoAddress.paymentCredentialHex(Bech32.decode(fixture.address()).data()).orElseThrow());
    assertEquals(5_401_940_807L, fixture.coin());
    assertEquals(635, fixture.epochNo());
    assertEquals(13_508_995, fixture.blockNo());
    assertEquals(1_780_625_536, fixture.txTimestamp());
    assertTrue(fixture.datumInfoAvailable());
    assertFalse(fixture.referenceScriptPresent());
    assertFalse(fixture.isSpent());
    assertArrayEquals(fixture.datumHash(), Blake2b.hash256(fixture.inlineDatum()));

    PlutusData.Constr top =
        assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(fixture.inlineDatum()));
    assertEquals(fixture.expectedTopConstructor(), top.alternative());
    assertEquals(fixture.expectedTopFields(), top.fields().size());
  }

  @Test
  void liveCfmmV1PoolSeedPinsDatumAndApiPoolModel() {
    PoolFixture fixture = loadPool(CFMM_V1_POOL);
    PlutusData.Constr top =
        assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(fixture.inlineDatum()));

    assertEquals(new AssetKey(fixture.poolNftPolicy(), fixture.poolNftName()), assetAt(top, 0));
    assertEquals(new AssetKey(fixture.assetXPolicy(), fixture.assetXName()), assetAt(top, 1));
    assertEquals(new AssetKey(fixture.assetYPolicy(), fixture.assetYName()), assetAt(top, 2));
    assertEquals(new AssetKey(fixture.lqTokenPolicy(), fixture.lqTokenName()), assetAt(top, 3));
    assertEquals(BigInteger.valueOf(fixture.apiPoolFeeNumX()), dataInt(top.fields().get(4)));
    assertEquals(fixture.apiPoolFeeNumX(), fixture.apiPoolFeeNumY());

    PlutusData.DataList stakeAdminPolicies =
        assertInstanceOf(PlutusData.DataList.class, top.fields().get(5));
    assertEquals(1, stakeAdminPolicies.items().size());
    assertArrayEquals(
        fixture.stakeAdminPolicy(),
        assertInstanceOf(PlutusData.DataBytes.class, stakeAdminPolicies.items().getFirst()).bytes());
    assertEquals(fixture.apiPoolLqBound(), dataInt(top.fields().get(6)));

    assertEquals("cfmm", fixture.apiPoolType());
    assertEquals("v1", fixture.apiVersion());
    assertTrue(fixture.apiVerified());
    assertEquals(assetKey(fixture.poolNftPolicy(), fixture.poolNftName()), fixture.apiPoolId());
    assertEquals(".", fixture.apiXAsset());
    assertEquals(BigInteger.valueOf(fixture.coin()), fixture.apiXAmount());
    assertEquals(assetKey(fixture.assetYPolicy(), fixture.assetYName()), fixture.apiYAsset());
    assertEquals(fixture.assetYQuantity(), fixture.apiYAmount());
    assertEquals(assetKey(fixture.lqTokenPolicy(), fixture.lqTokenName()), fixture.apiLqAsset());
    assertEquals(fixture.lqTokenQuantity(), fixture.apiLqAmount());
    assertEquals(BigInteger.ONE, fixture.poolNftQuantity());
    assertEquals("asset1r82thw2lgw9hnk88j2suy6l4c994w93j5hgkp5", fixture.poolNftFingerprint());
    assertEquals("asset17v9z2sf7v05z6mne4qk0kzlmue5aqxtfxq8jyk", fixture.assetYFingerprint());
    assertEquals("asset17qstx3nj79dgg9tjnp5e7wagps5x7ckv5a4l3a", fixture.lqTokenFingerprint());
    assertEquals(0, fixture.apiTreasuryFee());
    assertEquals(0, fixture.apiTreasuryX());
    assertEquals(0, fixture.apiTreasuryY());
  }

  @Test
  void cfmmV1SeedDoesNotImplyPublicSplashSpectrumCoverage() {
    PoolFixture fixture = loadPool(CFMM_V1_POOL);

    assertFalse(fixture.decoderRegistered());
    assertFalse(fixture.publicCoverageVerified());
    assertFalse(
        Arrays.stream(Dex.values())
            .anyMatch(d -> d.name().contains("SPLASH") || d.name().contains("SPECTRUM")));
    assertFalse(
        DexRegistry.mainnet().defs().stream()
            .anyMatch(
                d -> {
                  String name = d.displayName().toLowerCase();
                  return name.contains("splash") || name.contains("spectrum");
                }));
  }

  private static AssetKey assetAt(PlutusData.Constr top, int fieldIndex) {
    PlutusData.Constr asset = assertInstanceOf(PlutusData.Constr.class, top.fields().get(fieldIndex));
    assertEquals(0, asset.alternative());
    assertEquals(2, asset.fields().size());
    return new AssetKey(
        HEX.formatHex(assertInstanceOf(PlutusData.DataBytes.class, asset.fields().get(0)).bytes()),
        HEX.formatHex(assertInstanceOf(PlutusData.DataBytes.class, asset.fields().get(1)).bytes()));
  }

  private static BigInteger dataInt(PlutusData data) {
    return assertInstanceOf(PlutusData.DataInt.class, data).value();
  }

  private static String assetKey(String policy, String name) {
    return policy.isEmpty() && name.isEmpty() ? "." : policy + "." + name;
  }

  private static PoolFixture loadPool(String resource) {
    Properties p = loadProperties(resource);
    String txId = required(p, "tx_id");
    long outputIndex = Long.parseLong(required(p, "output_index"));
    return new PoolFixture(
        txId + "#" + outputIndex,
        required(p, "address"),
        required(p, "stake_address"),
        hex(p, "payment_credential"),
        Long.parseLong(required(p, "coin")),
        hex(p, "datum_hash"),
        Boolean.parseBoolean(required(p, "datum_info_available")),
        Boolean.parseBoolean(required(p, "reference_script_present")),
        Boolean.parseBoolean(required(p, "is_spent")),
        Long.parseLong(required(p, "epoch_no")),
        Long.parseLong(required(p, "block_no")),
        Long.parseLong(required(p, "tx_timestamp")),
        Integer.parseInt(required(p, "expected_top_constructor")),
        Integer.parseInt(required(p, "expected_top_fields")),
        hex(p, "inline_datum"),
        required(p, "api_pool_type"),
        required(p, "api_version"),
        Boolean.parseBoolean(required(p, "api_verified")),
        required(p, "api_pool_id"),
        required(p, "api_x_asset"),
        bigInt(p, "api_x_amount"),
        required(p, "api_y_asset"),
        bigInt(p, "api_y_amount"),
        required(p, "api_lq_asset"),
        bigInt(p, "api_lq_amount"),
        Long.parseLong(required(p, "api_pool_fee_num_x")),
        Long.parseLong(required(p, "api_pool_fee_num_y")),
        Long.parseLong(required(p, "api_treasury_fee")),
        Long.parseLong(required(p, "api_treasury_x")),
        Long.parseLong(required(p, "api_treasury_y")),
        bigInt(p, "api_pool_lq_bound"),
        required(p, "pool_nft_policy"),
        required(p, "pool_nft_name"),
        bigInt(p, "pool_nft_quantity"),
        required(p, "pool_nft_fingerprint"),
        p.getProperty("asset_x_policy", "").trim(),
        p.getProperty("asset_x_name", "").trim(),
        required(p, "asset_y_policy"),
        required(p, "asset_y_name"),
        bigInt(p, "asset_y_quantity"),
        required(p, "asset_y_fingerprint"),
        required(p, "lq_token_policy"),
        required(p, "lq_token_name"),
        bigInt(p, "lq_token_quantity"),
        required(p, "lq_token_fingerprint"),
        hex(p, "stake_admin_policy"),
        Boolean.parseBoolean(required(p, "public_coverage_verified")),
        Boolean.parseBoolean(required(p, "decoder_registered")),
        p);
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = SplashSpectrumFixtureSeedTest.class.getResourceAsStream(resource)) {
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

  private record AssetKey(String policy, String name) {}

  private record PoolFixture(
      String ref,
      String address,
      String stakeAddress,
      byte[] paymentCredential,
      long coin,
      byte[] datumHash,
      boolean datumInfoAvailable,
      boolean referenceScriptPresent,
      boolean isSpent,
      long epochNo,
      long blockNo,
      long txTimestamp,
      int expectedTopConstructor,
      int expectedTopFields,
      byte[] inlineDatum,
      String apiPoolType,
      String apiVersion,
      boolean apiVerified,
      String apiPoolId,
      String apiXAsset,
      BigInteger apiXAmount,
      String apiYAsset,
      BigInteger apiYAmount,
      String apiLqAsset,
      BigInteger apiLqAmount,
      long apiPoolFeeNumX,
      long apiPoolFeeNumY,
      long apiTreasuryFee,
      long apiTreasuryX,
      long apiTreasuryY,
      BigInteger apiPoolLqBound,
      String poolNftPolicy,
      String poolNftName,
      BigInteger poolNftQuantity,
      String poolNftFingerprint,
      String assetXPolicy,
      String assetXName,
      String assetYPolicy,
      String assetYName,
      BigInteger assetYQuantity,
      String assetYFingerprint,
      String lqTokenPolicy,
      String lqTokenName,
      BigInteger lqTokenQuantity,
      String lqTokenFingerprint,
      byte[] stakeAdminPolicy,
      boolean publicCoverageVerified,
      boolean decoderRegistered,
      Properties properties) {
    PoolFixture {
      paymentCredential = paymentCredential.clone();
      datumHash = datumHash.clone();
      inlineDatum = inlineDatum.clone();
      stakeAdminPolicy = stakeAdminPolicy.clone();
    }

    @Override
    public byte[] paymentCredential() {
      return paymentCredential.clone();
    }

    @Override
    public byte[] datumHash() {
      return datumHash.clone();
    }

    @Override
    public byte[] inlineDatum() {
      return inlineDatum.clone();
    }

    @Override
    public byte[] stakeAdminPolicy() {
      return stakeAdminPolicy.clone();
    }

    String paymentCredentialHex() {
      return HEX.formatHex(paymentCredential);
    }
  }
}
