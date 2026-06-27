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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.cnt.PlutusData;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Durable WingRiders V2 live datum seeds for the future decoder cycle. */
final class WingRidersV2FixtureSeedTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void livePoolAndRequestDatumSeedsDecodeAndHashToRecordedDatumHash() {
    for (String resource :
        List.of(
            "/dex/wingriders-v2/pools/constant-product-ada-wrt-8c09.properties",
            "/dex/wingriders-v2/pools/constant-product-ada-wrt-before-8c09.properties",
            "/dex/wingriders-v2/pools/stableswap-djed-usdm-b648.properties",
            "/dex/wingriders-v2/requests/constant-product-djed-d849.properties",
            "/dex/wingriders-v2/requests/swap-wrt-ada-d9c4.properties",
            "/dex/wingriders-v2/requests/stableswap-djed-iusd-676f.properties")) {
      Fixture fixture = load(resource);

      assertTrue(fixture.ref().contains("#"), resource);
      assertTrue(fixture.address().startsWith("addr1"), resource);
      assertEquals(28, fixture.paymentCredential().length, resource);
      assertTrue(fixture.coin() > 0, resource);
      assertArrayEquals(fixture.datumHash(), Blake2b.hash256(fixture.inlineDatum()), resource);

      PlutusData data = PlutusData.decode(fixture.inlineDatum());
      assertTrue(data instanceof PlutusData.Constr, resource);
      PlutusData.Constr c = (PlutusData.Constr) data;
      assertEquals(fixture.expectedTopConstructor(), c.alternative(), resource);
      assertEquals(fixture.expectedTopFields(), c.fields().size(), resource);
    }
  }

  @Test
  void liveAdaWrtPoolUpdatePinsOldNewPoolDeltaAndConsumedRequest() {
    Fixture before = load("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-8c09.properties");
    Fixture after = load("/dex/wingriders-v2/pools/constant-product-ada-wrt-8c09.properties");
    Fixture request = load("/dex/wingriders-v2/requests/swap-wrt-ada-d9c4.properties");
    ScoopFixture scoop = loadScoop("/dex/wingriders-v2/scoops/ada-wrt-8c09.properties");

    assertEquals(scoop.oldPoolRef(), before.ref());
    assertEquals(scoop.newPoolRef(), after.ref());
    assertEquals(scoop.consumedRequestRef(), request.ref());
    assertEquals(scoop.expectedDeltaCoin(), after.coin() - before.coin());
    assertEquals(
        scoop.expectedDeltaAssetB(),
        after.assetBQuantity().orElseThrow().subtract(before.assetBQuantity().orElseThrow()));
    assertEquals(
        scoop.requestOfferQuantity(), request.offerQuantity().orElseThrow());
    assertEquals(scoop.expectedDeltaAssetB(), request.offerQuantity().orElseThrow());
    assertEquals(
        scoop.requestMinimumReceiveQuantity(), request.minimumReceiveQuantity().orElseThrow());
    assertTrue(
        BigInteger.valueOf(scoop.observedPayoutCoin()).compareTo(scoop.requestMinimumReceiveQuantity())
            >= 0,
        "observed ADA payout satisfies the request minimum");
  }

  private static Fixture load(String resource) {
    Properties p = new Properties();
    try (InputStream in = WingRidersV2FixtureSeedTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    String txId = required(p, "tx_id");
    long outputIndex = Long.parseLong(required(p, "output_index"));
    return new Fixture(
        txId + "#" + outputIndex,
        required(p, "address"),
        hex(p, "payment_credential"),
        Long.parseLong(required(p, "coin")),
        hex(p, "datum_hash"),
        Integer.parseInt(required(p, "expected_top_constructor")),
        Integer.parseInt(required(p, "expected_top_fields")),
        hex(p, "inline_datum"),
        optionalBigInt(p, "asset_b_quantity"),
        optionalBigInt(p, "offer_quantity"),
        optionalBigInt(p, "minimum_receive_quantity"));
  }

  private static ScoopFixture loadScoop(String resource) {
    Properties p = new Properties();
    try (InputStream in = WingRidersV2FixtureSeedTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return new ScoopFixture(
        required(p, "old_pool_ref"),
        required(p, "new_pool_ref"),
        required(p, "consumed_request_ref"),
        Long.parseLong(required(p, "expected_delta_coin")),
        new BigInteger(required(p, "expected_delta_asset_b")),
        new BigInteger(required(p, "request_offer_quantity")),
        new BigInteger(required(p, "request_minimum_receive_quantity")),
        Long.parseLong(required(p, "observed_payout_coin")));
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

  private static Optional<BigInteger> optionalBigInt(Properties p, String key) {
    String value = p.getProperty(key, "").trim();
    return value.isEmpty() ? Optional.empty() : Optional.of(new BigInteger(value));
  }

  private record Fixture(
      String ref,
      String address,
      byte[] paymentCredential,
      long coin,
      byte[] datumHash,
      int expectedTopConstructor,
      int expectedTopFields,
      byte[] inlineDatum,
      Optional<BigInteger> assetBQuantity,
      Optional<BigInteger> offerQuantity,
      Optional<BigInteger> minimumReceiveQuantity) {}

  private record ScoopFixture(
      String oldPoolRef,
      String newPoolRef,
      String consumedRequestRef,
      long expectedDeltaCoin,
      BigInteger expectedDeltaAssetB,
      BigInteger requestOfferQuantity,
      BigInteger requestMinimumReceiveQuantity,
      long observedPayoutCoin) {}
}
