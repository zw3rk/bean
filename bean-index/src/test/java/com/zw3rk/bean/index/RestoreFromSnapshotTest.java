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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link InMemoryIndex#restoreFromSnapshot} loads a settled node-snapshot prefix — matches + tip +
 * the reference scripts / inline datums the outputs carry — and serves it like any other prefix
 * (rules 4/8). It must rebuild every secondary key (address / asset / policy) and make {@code
 * script}/{@code datum} resolvable, while leaving asset supply unknown (a UTxO snapshot has no mint
 * history).
 */
final class RestoreFromSnapshotTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void restoresMatchesSecondaryKeysScriptsDatumsAndTip() {
    byte[] addrA = Fixtures.baseAddress(0x11, 0x22);
    byte[] addrB = Fixtures.baseAddress(0x33, 0x44);
    AssetId bean = KalxasFixtures.asset(0x55, "BEAN");
    byte[] scriptHash = Fixtures.hash28(0x66);
    byte[] datumHash = Fixtures.hash32(0x77);
    byte[] datumBytes = Fixtures.bytes(12, 0x88);
    byte[] scriptBytes = Fixtures.bytes(20, 0x99);
    IndexPoint tip = Fixtures.point(5_000, 0xEE);

    Match adaOnly =
        Match.created(
            new OutputRef(Fixtures.txId(0xA1), 0),
            0,
            addrA,
            1_000,
            MultiAsset.EMPTY,
            Match.DatumRef.NONE,
            null,
            Fixtures.point(4_900, 0x01));
    Match richer =
        Match.created(
            new OutputRef(Fixtures.txId(0xB2), 1),
            0,
            addrB,
            2_000,
            KalxasFixtures.oneAsset(bean, 7),
            Match.DatumRef.ofInline(datumHash, datumBytes),
            scriptHash,
            Fixtures.point(4_950, 0x02));

    Map<String, ScriptEntry> scripts =
        Map.of(HEX.formatHex(scriptHash), new ScriptEntry(ScriptEntry.PLUTUS_V2, scriptBytes));
    Map<String, byte[]> datums = new HashMap<>();
    datums.put(HEX.formatHex(datumHash), datumBytes);

    // Asset supply seeded from the snapshot UTxO holdings (the `richer` output holds 7 BEAN).
    Map<AssetId, java.math.BigInteger> supplies = Map.of(bean, java.math.BigInteger.valueOf(7));

    InMemoryIndex index = new InMemoryIndex();
    index.restoreFromSnapshot(List.of(adaOnly, richer), tip, scripts, datums, supplies);

    // Matches + tip.
    assertEquals(2, index.matchCount());
    assertEquals(tip, index.tip().orElseThrow());
    assertEquals(adaOnly, index.getMatch(adaOnly.ref()).orElseThrow());

    // Every secondary key rebuilt from the match set.
    assertEquals(List.of(adaOnly), index.matchesByAddress(addrA));
    assertEquals(List.of(richer), index.matchesByAddress(addrB));
    assertEquals(List.of(richer), index.matchesByAsset(bean));
    assertEquals(List.of(richer), index.matchesByPolicy(Fixtures.hash28(0x55)));
    assertEquals(List.of(richer), index.createdBy(Fixtures.txId(0xB2)));

    // Reference script + inline datum resolvable for a pre-snapshot output.
    assertEquals(
        new ScriptEntry(ScriptEntry.PLUTUS_V2, scriptBytes),
        index.script(scriptHash).orElseThrow());
    assertArrayEquals(datumBytes, index.datum(datumHash).orElseThrow());

    // Supply is seeded exactly from the snapshot holdings (= Σmints−Σburns); only the first-mint
    // SLOT is unknowable from a UTxO snapshot, so it stays empty until a live mint arrives.
    assertEquals(java.math.BigInteger.valueOf(7), index.assetSupply(bean));
    assertTrue(index.assetFirstMintSlot(bean).isEmpty());
  }
}
