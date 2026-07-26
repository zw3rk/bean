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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Local GeniusYield config decoding for future order-book execution checks. */
final class GeniusYieldConfigDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final GeniusYieldConfigDecoder DECODER = new GeniusYieldConfigDecoder();

  @Test
  void decodesPinnedV1AndV11ConfigDatums() {
    for (String resource :
        List.of(
            "/dex/geniusyield/config/config-v1-1872.properties",
            "/dex/geniusyield/config/config-v1_1-c8ad.properties")) {
      ConfigFixture fixture = loadConfig(resource);

      GeniusYieldConfigDecoder.Config config =
          DECODER.decode(fixture.inlineDatum()).orElseThrow();

      assertEquals(fixture.expectedSignatoryCount(), config.signatories().size(), resource);
      for (int i = 0; i < fixture.signatories().size(); i++) {
        assertArrayEquals(fixture.signatories().get(i), config.signatories().get(i), resource);
      }
      assertEquals(
          BigInteger.valueOf(fixture.expectedRequiredSignatories()),
          config.requiredSignatories(),
          resource);
      assertArrayEquals(fixture.expectedNftSymbol(), config.nftSymbol(), resource);
      assertArrayEquals(
          fixture.expectedFeeAddressPaymentCredential(),
          config.feeAddress().paymentCredential(),
          resource);
      assertEquals(
          fixture.expectedFeeAddressStakingConstructor(),
          config.feeAddress().stakingConstructor(),
          resource);
      assertEquals(BigInteger.valueOf(fixture.expectedMakerFlatFee()), config.makerFlatFee());
      assertEquals(
          BigInteger.valueOf(fixture.expectedMakerFeeNumerator()),
          config.makerFeeRatio().numerator());
      assertEquals(
          BigInteger.valueOf(fixture.expectedMakerFeeDenominator()),
          config.makerFeeRatio().denominator());
      assertEquals(BigInteger.valueOf(fixture.expectedTakerFee()), config.takerFee());
      assertEquals(BigInteger.valueOf(fixture.expectedMinDeposit()), config.minDeposit());
    }
  }

  @Test
  void validatesPinnedConfigRefNftValueWhenRequested() {
    ConfigFixture fixture = loadConfig("/dex/geniusyield/config/config-v1-1872.properties");
    AssetId expected = fixture.refNft();

    assertTrue(
        DECODER.decode(fixture.inlineDatum(), new MultiAsset(Map.of(expected, BigInteger.ONE)), expected)
            .isPresent());
    assertTrue(DECODER.decode(fixture.inlineDatum(), MultiAsset.EMPTY, expected).isEmpty());
    assertTrue(
        DECODER
            .decode(
                fixture.inlineDatum(),
                new MultiAsset(Map.of(expected, BigInteger.TWO)),
                expected)
            .isEmpty());
    assertTrue(
        DECODER
            .decode(
                fixture.inlineDatum(),
                new MultiAsset(
                    Map.of(expected, BigInteger.ONE, wrongAsset(0x44), BigInteger.ONE)),
                expected)
            .isEmpty());

    AssetId wrongName = new AssetId(expected.policyId(), mutated(expected.assetName()));
    assertTrue(
        DECODER
            .decode(fixture.inlineDatum(), new MultiAsset(Map.of(wrongName, BigInteger.ONE)), expected)
            .isEmpty());
  }

  @Test
  void rejectsMalformedConfigDatums() {
    byte[] signer = repeated(0x11, 28);
    byte[] nft = repeated(0x22, 28);
    byte[] feePayment = repeated(0x33, 28);

    assertTrue(DECODER.decode(new byte[] {0x01, 0x02}).isEmpty());
    assertTrue(
        DECODER
            .decode(
                configDatum(
                    1,
                    8,
                    List.of(signer),
                    1,
                    nft,
                    feePayment,
                    1,
                    1,
                    3,
                    1000,
                    1,
                    2))
            .isEmpty());
    assertTrue(
        DECODER
            .decode(
                configDatum(
                    0,
                    7,
                    List.of(signer),
                    1,
                    nft,
                    feePayment,
                    1,
                    1,
                    3,
                    1000,
                    1,
                    2))
            .isEmpty());
    assertTrue(
        DECODER
            .decode(
                configDatum(
                    0,
                    8,
                    List.of(repeated(0x11, 27)),
                    1,
                    nft,
                    feePayment,
                    1,
                    1,
                    3,
                    1000,
                    1,
                    2))
            .isEmpty());
    assertTrue(
        DECODER
            .decode(
                configDatum(
                    0,
                    8,
                    List.of(signer),
                    2,
                    nft,
                    feePayment,
                    1,
                    1,
                    3,
                    1000,
                    1,
                    2))
            .isEmpty());
    assertTrue(
        DECODER
            .decode(
                configDatum(
                    0,
                    8,
                    List.of(signer),
                    1,
                    repeated(0x22, 27),
                    feePayment,
                    1,
                    1,
                    3,
                    1000,
                    1,
                    2))
            .isEmpty());
    assertTrue(
        DECODER
            .decode(
                configDatum(
                    0,
                    8,
                    List.of(signer),
                    1,
                    nft,
                    repeated(0x33, 27),
                    1,
                    1,
                    3,
                    1000,
                    1,
                    2))
            .isEmpty());
    assertTrue(
        DECODER
            .decode(
                configDatum(
                    0,
                    8,
                    List.of(signer),
                    1,
                    nft,
                    feePayment,
                    -1,
                    1,
                    3,
                    1000,
                    1,
                    2))
            .isEmpty());
    assertTrue(
        DECODER
            .decode(
                configDatum(
                    0,
                    8,
                    List.of(signer),
                    1,
                    nft,
                    feePayment,
                    1,
                    1,
                    3,
                    0,
                    1,
                    2))
            .isEmpty());
    assertTrue(
        DECODER
            .decode(
                configDatum(
                    0,
                    8,
                    List.of(signer),
                    1,
                    nft,
                    feePayment,
                    1,
                    1,
                    3,
                    1000,
                    1,
                    0))
            .isEmpty());
  }

  @Test
  void configParsingDoesNotEnablePublicGeniusYieldCoverage() {
    assertFalse(
        DexRegistry.mainnet().defs().stream().anyMatch(def -> def.dex() == Dex.GENIUSYIELD));
    assertTrue(DexTransactionContextOrderBookFillDecoders.none().isEmpty());
  }

  private static byte[] configDatum(
      long topAlternative,
      long topFields,
      List<byte[]> signatories,
      long requiredSignatories,
      byte[] nftSymbol,
      byte[] feePaymentCredential,
      long feeStakeAlternative,
      long makerFlatFee,
      long makerFeeNumerator,
      long makerFeeDenominator,
      long takerFee,
      long minDeposit) {
    CborWriter w = new CborWriter();
    writeConstr(w, topAlternative, topFields);
    if (topFields >= 1) {
      w.writeArrayHeader(signatories.size());
      for (byte[] signatory : signatories) {
        w.writeBytes(signatory);
      }
    }
    if (topFields >= 2) {
      w.writeInt(requiredSignatories);
    }
    if (topFields >= 3) {
      w.writeBytes(nftSymbol);
    }
    if (topFields >= 4) {
      writeConstr(w, 0, 2);
      writeConstr(w, 0, 1);
      w.writeBytes(feePaymentCredential);
      writeConstr(w, feeStakeAlternative, 0);
    }
    if (topFields >= 5) {
      w.writeInt(makerFlatFee);
    }
    if (topFields >= 6) {
      writeConstr(w, 0, 2);
      w.writeInt(makerFeeNumerator);
      w.writeInt(makerFeeDenominator);
    }
    if (topFields >= 7) {
      w.writeInt(takerFee);
    }
    if (topFields >= 8) {
      w.writeInt(minDeposit);
    }
    return w.toByteArray();
  }

  private static void writeConstr(CborWriter w, long alternative, long fields) {
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(fields);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(fields);
    }
  }

  private static ConfigFixture loadConfig(String resource) {
    Properties p = new Properties();
    try (InputStream in = GeniusYieldConfigDecoderTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return new ConfigFixture(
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
        new AssetId(hex(p, "ref_nft_policy"), hex(p, "ref_nft_name")));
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

  private static byte[] repeated(int value, int count) {
    byte[] bytes = new byte[count];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static AssetId wrongAsset(int value) {
    return new AssetId(repeated(value, 28), new byte[] {(byte) value});
  }

  private static byte[] mutated(byte[] bytes) {
    byte[] out = bytes.clone();
    out[0] ^= 1;
    return out;
  }

  private record ConfigFixture(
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
      AssetId refNft) {}
}
