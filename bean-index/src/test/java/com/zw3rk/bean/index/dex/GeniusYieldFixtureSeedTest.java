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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Durable GeniusYield config/reference seeds for the future order-book decoder cycle. */
final class GeniusYieldFixtureSeedTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String REF_NFT_POLICY =
      "fae686ea8f21d567841d703dea4d4221c2af071a6f2b433ff07c0af2";

  @Test
  void liveConfigDatumSeedsDecodeAndHashToRecordedDatumHash() {
    for (String resource :
        List.of(
            "/dex/geniusyield/config/config-v1-1872.properties",
            "/dex/geniusyield/config/config-v1_1-c8ad.properties")) {
      ConfigFixture fixture = loadConfig(resource);

      assertEquals("mainnet", required(fixture.properties(), "network"), resource);
      assertTrue(fixture.ref().contains("#"), resource);
      assertTrue(fixture.address().startsWith("addr1w"), resource);
      assertEquals(28, fixture.paymentCredential().length, resource);
      assertEquals(
          HEX.formatHex(fixture.paymentCredential()),
          CardanoAddress.paymentCredentialHex(Bech32.decode(fixture.address()).data())
              .orElseThrow(),
          resource);
      assertTrue(fixture.coin() > 0, resource);
      assertTrue(fixture.blockNo() > 0, resource);
      assertTrue(fixture.slot() > 0, resource);
      assertTrue(fixture.txTimestamp() > 0, resource);
      assertTrue(fixture.datumInfoAvailable(), resource);
      assertArrayEquals(fixture.datumHash(), Blake2b.hash256(fixture.inlineDatum()), resource);

      PlutusData.Constr top =
          assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(fixture.inlineDatum()));
      assertEquals(fixture.expectedTopConstructor(), top.alternative(), resource);
      assertEquals(fixture.expectedTopFields(), top.fields().size(), resource);
    }
  }

  @Test
  void liveConfigDatumSeedsPinSourceDocumentedConfigShape() {
    for (String resource :
        List.of(
            "/dex/geniusyield/config/config-v1-1872.properties",
            "/dex/geniusyield/config/config-v1_1-c8ad.properties")) {
      ConfigFixture fixture = loadConfig(resource);
      PlutusData.Constr top =
          assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(fixture.inlineDatum()));

      PlutusData.DataList signatories =
          assertInstanceOf(PlutusData.DataList.class, top.fields().get(0));
      assertEquals(fixture.expectedSignatoryCount(), signatories.items().size(), resource);
      for (int i = 0; i < signatories.items().size(); i++) {
        byte[] actual =
            assertInstanceOf(PlutusData.DataBytes.class, signatories.items().get(i)).bytes();
        assertEquals(28, actual.length);
        assertArrayEquals(fixture.signatories().get(i), actual, resource + " signatory_" + i);
      }

      assertEquals(
          BigInteger.valueOf(fixture.expectedRequiredSignatories()),
          assertInstanceOf(PlutusData.DataInt.class, top.fields().get(1)).value(),
          resource);
      assertArrayEquals(
          fixture.expectedNftSymbol(),
          assertInstanceOf(PlutusData.DataBytes.class, top.fields().get(2)).bytes(),
          resource);

      PlutusData.Constr feeAddress = assertInstanceOf(PlutusData.Constr.class, top.fields().get(3));
      assertEquals(0, feeAddress.alternative(), resource);
      assertEquals(2, feeAddress.fields().size(), resource);
      PlutusData.Constr feePayment =
          assertInstanceOf(PlutusData.Constr.class, feeAddress.fields().get(0));
      assertEquals(0, feePayment.alternative(), resource);
      assertEquals(1, feePayment.fields().size(), resource);
      assertArrayEquals(
          fixture.expectedFeeAddressPaymentCredential(),
          assertInstanceOf(PlutusData.DataBytes.class, feePayment.fields().get(0)).bytes(),
          resource);
      PlutusData.Constr feeStake =
          assertInstanceOf(PlutusData.Constr.class, feeAddress.fields().get(1));
      assertEquals(
          fixture.expectedFeeAddressStakingConstructor(), feeStake.alternative(), resource);
      assertEquals(0, feeStake.fields().size(), resource);

      assertEquals(
          BigInteger.valueOf(fixture.expectedMakerFlatFee()),
          assertInstanceOf(PlutusData.DataInt.class, top.fields().get(4)).value(),
          resource);

      PlutusData.Constr makerFeeRatio =
          assertInstanceOf(PlutusData.Constr.class, top.fields().get(5));
      assertEquals(0, makerFeeRatio.alternative(), resource);
      assertEquals(2, makerFeeRatio.fields().size(), resource);
      assertEquals(
          BigInteger.valueOf(fixture.expectedMakerFeeNumerator()),
          assertInstanceOf(PlutusData.DataInt.class, makerFeeRatio.fields().get(0)).value(),
          resource);
      assertEquals(
          BigInteger.valueOf(fixture.expectedMakerFeeDenominator()),
          assertInstanceOf(PlutusData.DataInt.class, makerFeeRatio.fields().get(1)).value(),
          resource);

      assertEquals(
          BigInteger.valueOf(fixture.expectedTakerFee()),
          assertInstanceOf(PlutusData.DataInt.class, top.fields().get(6)).value(),
          resource);
      assertEquals(
          BigInteger.valueOf(fixture.expectedMinDeposit()),
          assertInstanceOf(PlutusData.DataInt.class, top.fields().get(7)).value(),
          resource);
    }
  }

  @Test
  void liveConfigDatumSeedsPinVersionSpecificRefNftsAndRefs() {
    ConfigFixture v1 = loadConfig("/dex/geniusyield/config/config-v1-1872.properties");
    ConfigFixture v11 = loadConfig("/dex/geniusyield/config/config-v1_1-c8ad.properties");

    assertEquals("orderbook_config_v1", v1.surface());
    assertEquals("orderbook_config_v1_1", v11.surface());
    assertEquals(REF_NFT_POLICY, v1.refNftPolicy());
    assertEquals(REF_NFT_POLICY, v11.refNftPolicy());
    assertEquals(1, v1.refNftQuantity());
    assertEquals(1, v11.refNftQuantity());
    assertNotEquals(v1.refNftName(), v11.refNftName());
    assertNotEquals(HEX.formatHex(v1.expectedNftSymbol()), HEX.formatHex(v11.expectedNftSymbol()));
    assertEquals(
        "062f97b0e64130bc18b4a227299a62d6d59a4ea852a4c90db3de2204a2cd19ea#1", v1.mintRef());
    assertEquals(
        "062f97b0e64130bc18b4a227299a62d6d59a4ea852a4c90db3de2204a2cd19ea#2", v1.validatorRef());
    assertEquals(
        "c8adf3262d769f5692847501791c0245068ed5b6746e7699d23152e94858ada7#1", v11.mintRef());
    assertEquals(
        "c8adf3262d769f5692847501791c0245068ed5b6746e7699d23152e94858ada7#2", v11.validatorRef());
  }

  @Test
  void liveReferenceSeedsPinKoiosReportedShape() {
    for (String resource :
        List.of(
            "/dex/geniusyield/references/mint-v1-19ea.properties",
            "/dex/geniusyield/references/validator-v1-19ea.properties",
            "/dex/geniusyield/references/mint-v1_1-ada7.properties",
            "/dex/geniusyield/references/validator-v1_1-ada7.properties")) {
      ReferenceFixture fixture = loadReference(resource);

      assertEquals("mainnet", required(fixture.properties(), "network"), resource);
      assertTrue(fixture.ref().contains("#"), resource);
      assertTrue(fixture.address().startsWith("addr1w"), resource);
      assertEquals(28, fixture.paymentCredential().length, resource);
      assertEquals(
          HEX.formatHex(fixture.paymentCredential()),
          CardanoAddress.paymentCredentialHex(Bech32.decode(fixture.address()).data())
              .orElseThrow(),
          resource);
      assertTrue(fixture.coin() > 0, resource);
      assertTrue(fixture.blockNo() > 0, resource);
      assertTrue(fixture.slot() > 0, resource);
      assertTrue(fixture.txTimestamp() > 0, resource);
      assertFalse(fixture.datumHashPresent(), resource);
      assertFalse(fixture.inlineDatumPresent(), resource);
      assertFalse(fixture.referenceScriptPresent(), resource);
      assertEquals(0, fixture.assetCount(), resource);
      assertTrue(List.of("mint", "validator").contains(fixture.referenceKind()), resource);
    }
  }

  @Test
  void liveReferenceSeedsMatchConfigFixtureRefs() {
    ConfigFixture v1 = loadConfig("/dex/geniusyield/config/config-v1-1872.properties");
    ConfigFixture v11 = loadConfig("/dex/geniusyield/config/config-v1_1-c8ad.properties");
    ReferenceFixture v1Mint = loadReference("/dex/geniusyield/references/mint-v1-19ea.properties");
    ReferenceFixture v1Validator =
        loadReference("/dex/geniusyield/references/validator-v1-19ea.properties");
    ReferenceFixture v11Mint =
        loadReference("/dex/geniusyield/references/mint-v1_1-ada7.properties");
    ReferenceFixture v11Validator =
        loadReference("/dex/geniusyield/references/validator-v1_1-ada7.properties");

    assertEquals(v1.mintRef(), v1Mint.ref());
    assertEquals(v1.validatorRef(), v1Validator.ref());
    assertEquals(v11.mintRef(), v11Mint.ref());
    assertEquals(v11.validatorRef(), v11Validator.ref());
    assertEquals("mint", v1Mint.referenceKind());
    assertEquals("validator", v1Validator.referenceKind());
    assertEquals("mint", v11Mint.referenceKind());
    assertEquals("validator", v11Validator.referenceKind());
    assertEquals(v1Mint.address(), v1Validator.address());
    assertEquals(v1Mint.address(), v11Mint.address());
    assertEquals(v1Mint.paymentCredentialHex(), v11Validator.paymentCredentialHex());
  }

  @Test
  void v2PlutusManifestSeedPinsScriptHashesWithoutDeploymentClaim() {
    V2ManifestFixture fixture =
        loadV2Manifest("/dex/geniusyield/v2/plutus-script-hashes.properties");

    assertEquals("mainnet", required(fixture.properties(), "network"));
    assertEquals(
        "421b673bab0d0b3970aa1f30d475384416b87b74",
        required(fixture.properties(), "source_revision"));
    assertEquals(
        "51d236189d9f66f3d0f7ca09a2b944cd47ff8122",
        required(fixture.properties(), "source_blob"));
    assertEquals("dex-v2-contracts/plutus.json", required(fixture.properties(), "manifest_path"));
    assertEquals(10, fixture.validatorEntryCount());
    assertEquals(4, fixture.uniqueScriptHashCount());

    List<String> hashes =
        List.of(
            fixture.orderMintHash(),
            fixture.orderSpendHash(),
            fixture.stakeCancelHash(),
            fixture.stakeFillHash());
    assertEquals(fixture.uniqueScriptHashCount(), hashes.stream().distinct().count());
    for (String hash : hashes) {
      assertEquals(28, HEX.parseHex(hash).length);
    }

    assertEquals(
        List.of("order.order_validator_mint.mint", "order.order_validator_mint.else"),
        fixture.orderMintTitles());
    assertEquals(
        List.of("order.order_validator_spend.spend", "order.order_validator_spend.else"),
        fixture.orderSpendTitles());
    assertEquals(
        List.of(
            "order.order_validator_stake_cancel.withdraw",
            "order.order_validator_stake_cancel.publish",
            "order.order_validator_stake_cancel.else"),
        fixture.stakeCancelTitles());
    assertEquals(
        List.of(
            "order.order_validator_stake_fill.withdraw",
            "order.order_validator_stake_fill.publish",
            "order.order_validator_stake_fill.else"),
        fixture.stakeFillTitles());

    assertFalse(fixture.mainnetDeploymentRefsVerified());
    assertFalse(fixture.mainnetConfigRefVerified());
    assertFalse(fixture.mainnetRefNftVerified());
  }

  @Test
  void configSeedsDoNotImplyPublicGeniusYieldCoverage() {
    assertFalse(
        DexRegistry.mainnet().defs().stream().anyMatch(def -> def.dex() == Dex.GENIUSYIELD),
        "GeniusYield config seeds are not enough to register public coverage");
  }

  private static ConfigFixture loadConfig(String resource) {
    Properties p = loadProperties(resource);
    String txId = required(p, "tx_id");
    long outputIndex = Long.parseLong(required(p, "output_index"));
    return new ConfigFixture(
        txId + "#" + outputIndex,
        required(p, "surface"),
        required(p, "address"),
        hex(p, "payment_credential"),
        Long.parseLong(required(p, "coin")),
        Long.parseLong(required(p, "block_no")),
        Long.parseLong(required(p, "slot")),
        Long.parseLong(required(p, "tx_timestamp")),
        hex(p, "datum_hash"),
        Boolean.parseBoolean(required(p, "datum_info_available")),
        Integer.parseInt(required(p, "expected_top_constructor")),
        Integer.parseInt(required(p, "expected_top_fields")),
        Integer.parseInt(required(p, "expected_signatory_count")),
        List.of(
            hex(p, "signatory_0"),
            hex(p, "signatory_1"),
            hex(p, "signatory_2"),
            hex(p, "signatory_3")),
        Integer.parseInt(required(p, "expected_required_signatories")),
        hex(p, "expected_nft_symbol"),
        hex(p, "expected_fee_address_payment_credential"),
        Integer.parseInt(required(p, "expected_fee_address_staking_constructor")),
        Long.parseLong(required(p, "expected_maker_flat_fee")),
        Long.parseLong(required(p, "expected_maker_fee_numerator")),
        Long.parseLong(required(p, "expected_maker_fee_denominator")),
        Long.parseLong(required(p, "expected_taker_fee")),
        Long.parseLong(required(p, "expected_min_deposit")),
        hex(p, "inline_datum"),
        required(p, "ref_nft_policy"),
        required(p, "ref_nft_name"),
        Long.parseLong(required(p, "ref_nft_quantity")),
        required(p, "mint_ref"),
        required(p, "validator_ref"),
        p);
  }

  private static V2ManifestFixture loadV2Manifest(String resource) {
    Properties p = loadProperties(resource);
    return new V2ManifestFixture(
        Integer.parseInt(required(p, "validator_entry_count")),
        Integer.parseInt(required(p, "unique_script_hash_count")),
        required(p, "order_mint_hash"),
        csv(p, "order_mint_titles"),
        required(p, "order_spend_hash"),
        csv(p, "order_spend_titles"),
        required(p, "stake_cancel_hash"),
        csv(p, "stake_cancel_titles"),
        required(p, "stake_fill_hash"),
        csv(p, "stake_fill_titles"),
        Boolean.parseBoolean(required(p, "mainnet_deployment_refs_verified")),
        Boolean.parseBoolean(required(p, "mainnet_config_ref_verified")),
        Boolean.parseBoolean(required(p, "mainnet_ref_nft_verified")),
        p);
  }

  private static ReferenceFixture loadReference(String resource) {
    Properties p = loadProperties(resource);
    String txId = required(p, "tx_id");
    long outputIndex = Long.parseLong(required(p, "output_index"));
    return new ReferenceFixture(
        txId + "#" + outputIndex,
        required(p, "surface"),
        required(p, "reference_kind"),
        required(p, "address"),
        hex(p, "payment_credential"),
        Long.parseLong(required(p, "coin")),
        Long.parseLong(required(p, "block_no")),
        Long.parseLong(required(p, "slot")),
        Long.parseLong(required(p, "tx_timestamp")),
        !p.getProperty("datum_hash", "").trim().isEmpty(),
        Boolean.parseBoolean(required(p, "inline_datum_present")),
        Boolean.parseBoolean(required(p, "reference_script_present")),
        Integer.parseInt(required(p, "asset_count")),
        p);
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = GeniusYieldFixtureSeedTest.class.getResourceAsStream(resource)) {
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

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private static List<String> csv(Properties p, String key) {
    return List.of(required(p, key).split(","));
  }

  private record ConfigFixture(
      String ref,
      String surface,
      String address,
      byte[] paymentCredential,
      long coin,
      long blockNo,
      long slot,
      long txTimestamp,
      byte[] datumHash,
      boolean datumInfoAvailable,
      int expectedTopConstructor,
      int expectedTopFields,
      int expectedSignatoryCount,
      List<byte[]> signatories,
      int expectedRequiredSignatories,
      byte[] expectedNftSymbol,
      byte[] expectedFeeAddressPaymentCredential,
      int expectedFeeAddressStakingConstructor,
      long expectedMakerFlatFee,
      long expectedMakerFeeNumerator,
      long expectedMakerFeeDenominator,
      long expectedTakerFee,
      long expectedMinDeposit,
      byte[] inlineDatum,
      String refNftPolicy,
      String refNftName,
      long refNftQuantity,
      String mintRef,
      String validatorRef,
      Properties properties) {}

  private record ReferenceFixture(
      String ref,
      String surface,
      String referenceKind,
      String address,
      byte[] paymentCredential,
      long coin,
      long blockNo,
      long slot,
      long txTimestamp,
      boolean datumHashPresent,
      boolean inlineDatumPresent,
      boolean referenceScriptPresent,
      int assetCount,
      Properties properties) {
    String paymentCredentialHex() {
      return HEX.formatHex(paymentCredential);
    }
  }

  private record V2ManifestFixture(
      int validatorEntryCount,
      int uniqueScriptHashCount,
      String orderMintHash,
      List<String> orderMintTitles,
      String orderSpendHash,
      List<String> orderSpendTitles,
      String stakeCancelHash,
      List<String> stakeCancelTitles,
      String stakeFillHash,
      List<String> stakeFillTitles,
      boolean mainnetDeploymentRefsVerified,
      boolean mainnetConfigRefVerified,
      boolean mainnetRefNftVerified,
      Properties properties) {}
}
