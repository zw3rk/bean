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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Native-asset analytics: supply, holders, distribution across mint/transfer/burn (rules 4/8). */
final class AssetAnalyticsTest {

  private final AssetId foo = Fixtures.asset(0x0F, "FOO");
  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final byte[] addrC = Fixtures.baseAddress(0x05, 0x06);

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  @Test
  void supplyHoldersAndDistributionTrackMintTransferBurn() {
    InMemoryIndex idx = new InMemoryIndex();

    // Block 1: mint 100 FOO, split 60 -> A, 40 -> B.
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x10,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(addrA, 1_000_000L, Fixtures.oneAsset(foo, 60)),
                            Fixtures.assetOut(addrB, 1_000_000L, Fixtures.oneAsset(foo, 40))),
                        Fixtures.oneAsset(foo, 100))))));

    assertEquals(BigInteger.valueOf(100), AssetAnalytics.totalSupply(idx, foo));
    assertEquals(100L, AssetAnalytics.firstMintSlot(idx, foo).orElseThrow());
    Map<String, BigInteger> h1 = AssetAnalytics.holders(idx, foo);
    assertEquals(2, h1.size());
    assertEquals(BigInteger.valueOf(60), h1.get(hex(addrA)));
    assertEquals(BigInteger.valueOf(40), h1.get(hex(addrB)));

    AssetAnalytics.AssetStats stats = AssetAnalytics.stats(idx, foo);
    assertEquals(AssetFingerprint.of(foo), stats.fingerprint());
    assertEquals(2, stats.holderCount());
    assertEquals(BigInteger.valueOf(100), stats.totalSupply());

    // Block 2: transfer B's 40 -> C (spends (tx10,1)). Supply unchanged; B drops out.
    idx.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x20,
                        List.of(Fixtures.input(0x10, 1)),
                        List.of(Fixtures.assetOut(addrC, 1_000_000L, Fixtures.oneAsset(foo, 40))))))));

    assertEquals(BigInteger.valueOf(100), AssetAnalytics.totalSupply(idx, foo));
    Map<String, BigInteger> h2 = AssetAnalytics.holders(idx, foo);
    assertEquals(2, h2.size());
    assertEquals(BigInteger.valueOf(60), h2.get(hex(addrA)));
    assertEquals(BigInteger.valueOf(40), h2.get(hex(addrC)));
    assertFalse(h2.containsKey(hex(addrB)), "B's holding was spent");

    // Block 3: burn 40 (spends (tx20,0), mint -40, output holds no FOO).
    idx.apply(
        new IngestBlock(
            Fixtures.point(300, 0xC3),
            3,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x30,
                        List.of(Fixtures.input(0x20, 0)),
                        List.of(Fixtures.adaOut(addrC, 900_000L)),
                        Fixtures.oneAsset(foo, -40))))));

    assertEquals(BigInteger.valueOf(60), AssetAnalytics.totalSupply(idx, foo), "burn reduces supply");
    Map<String, BigInteger> h3 = AssetAnalytics.holders(idx, foo);
    assertEquals(1, h3.size());
    assertEquals(BigInteger.valueOf(60), h3.get(hex(addrA)));
  }
}
