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
package com.zw3rk.bean.dex.pending;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Neutral pending-order registry behavior, independent of pool/index definitions. */
final class DexOrderRegistryTest {

  @Test
  void mainnetContainsExactlyTheAcceptedPendingOrderProtocols() {
    assertEquals(
        List.of(Dex.MINSWAP_V1, Dex.MINSWAP_V2, Dex.SUNDAESWAP_V3, Dex.WINGRIDERS_V2),
        DexOrderRegistry.mainnet().defs().stream().map(DexOrderDef::dex).toList());
  }

  @Test
  void matchesPaymentCredentialsAndLeavesUnresearchedNetworksEmpty() {
    byte[] address =
        scriptAddress(
            HexFormat.of().parseHex("c3e28c36c3447315ba5a56f33da6a6ddc1770a876a8d9f0cb3a97c4c"));

    assertEquals(Dex.MINSWAP_V2, DexOrderRegistry.mainnet().findOrder(address).orElseThrow().dex());
    assertTrue(DexOrderRegistry.forNetwork("preview").findOrder(address).isEmpty());
    assertTrue(DexOrderRegistry.forNetwork("preprod").defs().isEmpty());
  }

  @Test
  void definitionsAndInputListAreImmutable() {
    var source = new java.util.ArrayList<DexOrderDef>();
    source.add(new MinswapV1OrderDef());
    DexOrderRegistry registry = new DexOrderRegistry(source);
    source.clear();

    assertEquals(List.of(Dex.MINSWAP_V1), registry.defs().stream().map(DexOrderDef::dex).toList());
    org.junit.jupiter.api.Assertions.assertThrows(
        UnsupportedOperationException.class,
        () -> registry.defs().add(new MinswapV2OrderDef(MinswapV2PoolPairResolver.none())));
  }

  private static byte[] scriptAddress(byte[] credential) {
    byte[] address = new byte[29];
    address[0] = 0x71;
    System.arraycopy(credential, 0, address, 1, credential.length);
    return address;
  }
}
