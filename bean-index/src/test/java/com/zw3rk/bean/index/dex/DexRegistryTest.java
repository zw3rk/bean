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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** DEX registry identification: pools (by identity NFT) + orders (by script cred); rules 4/8. */
final class DexRegistryTest {

  private final DexRegistry registry = DexRegistry.mainnet();
  private static final byte[] TOKEN_POLICY = nonDexPolicy();

  private static byte[] nonDexPolicy() {
    byte[] p = new byte[28];
    p[0] = (byte) 0xAB;
    return p;
  }

  private static AssetId asset(byte[] policy, byte[] name) {
    return new AssetId(policy, name);
  }

  private static AssetId asset(byte[] policy, String name) {
    return new AssetId(policy, name.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void identifiesMinswapV1PoolByNftAndReadsPoolId() {
    byte[] poolId = "poolid1".getBytes(StandardCharsets.UTF_8);
    MultiAsset value =
        new MultiAsset(
            Map.of(
                asset(MinswapV1.POOL_NFT_POLICY, poolId),
                BigInteger.ONE,
                asset(TOKEN_POLICY, "TOKEN"),
                BigInteger.valueOf(1000)));
    DexDef def = registry.poolDexOf(value).orElseThrow();
    assertEquals(Dex.MINSWAP_V1, def.dex());
    assertEquals(HexFormat.of().formatHex(poolId), def.poolIdOf(value).orElseThrow());
  }

  @Test
  void identifiesMinswapV2PoolAndPoolIdIsTheLpToken() {
    byte[] lpName = HexFormat.of().parseHex("aabbccdd"); // stand-in for the SHA256^2 pool hash
    MultiAsset value =
        new MultiAsset(
            Map.of(
                asset(MinswapV2.AUTHEN_POLICY, MinswapV2.MSP), BigInteger.ONE,
                asset(MinswapV2.AUTHEN_POLICY, lpName), BigInteger.valueOf(500),
                asset(TOKEN_POLICY, "TOKEN"), BigInteger.valueOf(1000)));
    DexDef def = registry.poolDexOf(value).orElseThrow();
    assertEquals(Dex.MINSWAP_V2, def.dex());
    assertEquals("aabbccdd", def.poolIdOf(value).orElseThrow(), "pool id = the LP token name");
  }

  @Test
  void nonPoolValueMatchesNoDex() {
    MultiAsset value = new MultiAsset(Map.of(asset(TOKEN_POLICY, "TOKEN"), BigInteger.valueOf(5)));
    assertTrue(registry.poolDexOf(value).isEmpty());
  }

  @Test
  void zeroQuantityNftIsNotALivePool() {
    MultiAsset value =
        new MultiAsset(Map.of(asset(MinswapV1.POOL_NFT_POLICY, "x"), BigInteger.ZERO));
    assertTrue(registry.poolDexOf(value).isEmpty(), "a burned/zero pool NFT is not a live pool");
  }

  @Test
  void identifiesMinswapV2OrderAddress() {
    byte[] cred = HexFormat.of().parseHex(MinswapV2.ORDER_CRED_HEX);
    byte[] addr = new byte[29];
    addr[0] = 0x71; // mainnet enterprise script address
    System.arraycopy(cred, 0, addr, 1, 28);
    assertEquals(Dex.MINSWAP_V2, registry.orderDexOf(addr).orElseThrow().dex());
  }

  @Test
  void identifiesMinswapV1OrderAddressByPaymentCredential() {
    byte[] cred = HexFormat.of().parseHex(MinswapV1.ORDER_CRED_HEX);
    byte[] addr = new byte[29];
    addr[0] = 0x71; // mainnet enterprise script address with the same payment credential
    System.arraycopy(cred, 0, addr, 1, 28);
    assertEquals(Dex.MINSWAP_V1, registry.orderDexOf(addr).orElseThrow().dex());
  }

  @Test
  void nonOrderAddressMatchesNoDex() {
    byte[] addr = new byte[29];
    addr[0] = 0x71;
    addr[1] = 0x42; // a different payment credential
    assertTrue(registry.orderDexOf(addr).isEmpty());
  }

  @Test
  void mainnetHasKnownDexDefinitions() {
    assertFalse(DexRegistry.forNetwork("mainnet").defs().isEmpty());
    assertTrue(
        DexRegistry.forNetwork("MAINNET").defs().stream().anyMatch(d -> d.dex() == Dex.MINSWAP_V2));
    assertTrue(
        DexRegistry.mainnet().defs().stream().anyMatch(d -> d.dex() == Dex.SUNDAESWAP_V3));
    assertTrue(
        DexRegistry.mainnet().defs().stream().anyMatch(d -> d.dex() == Dex.WINGRIDERS_V2));
    assertTrue(
        DexRegistry.forNetwork("mainnet").defs().stream()
            .anyMatch(d -> d.dex() == Dex.SUNDAESWAP_V3));
    assertTrue(
        DexRegistry.forNetwork("mainnet").defs().stream()
            .anyMatch(d -> d.dex() == Dex.WINGRIDERS_V2));
  }

  @Test
  void mainnetDetectsSundaeOrdersAfterRegistrationGateCompletes() {
    byte[] cred = HexFormat.of().parseHex(SundaeSwapV3.ORDER_CRED_HEX);
    byte[] addr = new byte[29];
    addr[0] = 0x71;
    System.arraycopy(cred, 0, addr, 1, 28);

    assertEquals(Dex.SUNDAESWAP_V3, registry.orderDexOf(addr).orElseThrow().dex());
  }

  @Test
  void mainnetDetectsWingRidersConstantProductPoolAndOrderAfterRegistration() {
    byte[] lpName = HexFormat.of().parseHex("dec347c549f618e80d97682b5b4c6985256503bbb3f3955831f5679cdb8de72f");
    MultiAsset value =
        new MultiAsset(
            Map.of(
                asset(WingRidersV2.LIQUIDITY_POLICY, WingRidersV2.VALIDITY_TOKEN_NAME),
                    BigInteger.ONE,
                asset(WingRidersV2.LIQUIDITY_POLICY, lpName), BigInteger.ONE,
                asset(TOKEN_POLICY, "WRT"), BigInteger.valueOf(1000)));
    DexDef poolDef = registry.poolDexOf(value).orElseThrow();
    assertEquals(Dex.WINGRIDERS_V2, poolDef.dex());
    assertEquals(HexFormat.of().formatHex(lpName), poolDef.poolIdOf(value).orElseThrow());

    byte[] cred = HexFormat.of().parseHex(WingRidersV2.REQUEST_CRED_HEX);
    byte[] addr = new byte[29];
    addr[0] = 0x71;
    System.arraycopy(cred, 0, addr, 1, 28);
    assertEquals(Dex.WINGRIDERS_V2, registry.orderDexOf(addr).orElseThrow().dex());
  }

  @Test
  void testnetRegistriesStayEmptyUntilIdentifiersAreResearched() {
    assertEquals(0, DexRegistry.forNetwork("preview").defs().size());
    assertEquals(0, DexRegistry.forNetwork("preprod").defs().size());
  }
}
