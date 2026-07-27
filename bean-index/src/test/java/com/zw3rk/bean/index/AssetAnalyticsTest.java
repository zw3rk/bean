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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Native-asset analytics: supply, holders, distribution across mint/transfer/burn (rules 4/8). */
final class AssetAnalyticsTest {

  private final AssetId foo = Fixtures.asset(0x0F, "FOO");
  private final AssetId bar = Fixtures.asset(0x0B, "BAR");
  private final AssetId baz = Fixtures.asset(0x0C, "BAZ");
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

    assertEquals(
        BigInteger.valueOf(100), AssetAnalytics.totalSupply(idx, KalxasFixtures.asset(foo)));
    assertEquals(
        100L, AssetAnalytics.firstMintSlot(idx, KalxasFixtures.asset(foo)).orElseThrow());
    Map<String, BigInteger> h1 = AssetAnalytics.holders(idx, KalxasFixtures.asset(foo));
    assertEquals(2, h1.size());
    assertEquals(BigInteger.valueOf(60), h1.get(hex(addrA)));
    assertEquals(BigInteger.valueOf(40), h1.get(hex(addrB)));

    AssetAnalytics.AssetStats stats = AssetAnalytics.stats(idx, KalxasFixtures.asset(foo));
    assertEquals(AssetFingerprint.of(KalxasFixtures.asset(foo)), stats.fingerprint());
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
                        List.of(
                            Fixtures.assetOut(addrC, 1_000_000L, Fixtures.oneAsset(foo, 40))))))));

    assertEquals(
        BigInteger.valueOf(100), AssetAnalytics.totalSupply(idx, KalxasFixtures.asset(foo)));
    Map<String, BigInteger> h2 = AssetAnalytics.holders(idx, KalxasFixtures.asset(foo));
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

    assertEquals(
        BigInteger.valueOf(60),
        AssetAnalytics.totalSupply(idx, KalxasFixtures.asset(foo)),
        "burn reduces supply");
    Map<String, BigInteger> h3 = AssetAnalytics.holders(idx, KalxasFixtures.asset(foo));
    assertEquals(1, h3.size());
    assertEquals(BigInteger.valueOf(60), h3.get(hex(addrA)));
  }

  @Test
  void leaderboardRanksBySupplyHoldersAndRecency() {
    InMemoryIndex idx = new InMemoryIndex();
    // FOO @100: supply 100, 2 holders (A,B)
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
                            Fixtures.assetOut(addrA, 1_000_000L, Fixtures.oneAsset(foo, 70)),
                            Fixtures.assetOut(addrB, 1_000_000L, Fixtures.oneAsset(foo, 30))),
                        Fixtures.oneAsset(foo, 100))))));
    // BAR @200: supply 60, 3 holders (A,B,C)
    idx.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x20,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(addrA, 1_000_000L, Fixtures.oneAsset(bar, 20)),
                            Fixtures.assetOut(addrB, 1_000_000L, Fixtures.oneAsset(bar, 20)),
                            Fixtures.assetOut(addrC, 1_000_000L, Fixtures.oneAsset(bar, 20))),
                        Fixtures.oneAsset(bar, 60))))));
    // BAZ @300: supply 10, 1 holder (A)
    idx.apply(
        new IngestBlock(
            Fixtures.point(300, 0xC3),
            3,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x30,
                        List.of(),
                        List.of(Fixtures.assetOut(addrA, 1_000_000L, Fixtures.oneAsset(baz, 10))),
                        Fixtures.oneAsset(baz, 10))))));

    assertEquals(
        Set.of(
            KalxasFixtures.asset(foo),
            KalxasFixtures.asset(bar),
            KalxasFixtures.asset(baz)),
        Set.copyOf(idx.mintedAssets()),
        "minted-asset registry");

    assertEquals(
        List.of(
            KalxasFixtures.asset(foo),
            KalxasFixtures.asset(bar),
            KalxasFixtures.asset(baz)),
        AssetAnalytics.leaderboard(idx, AssetAnalytics.Ranking.TOP_SUPPLY, 10).stream()
            .map(AssetAnalytics.RankedToken::asset)
            .toList(),
        "by supply: FOO 100 > BAR 60 > BAZ 10");
    assertEquals(
        List.of(
            KalxasFixtures.asset(bar),
            KalxasFixtures.asset(foo),
            KalxasFixtures.asset(baz)),
        AssetAnalytics.leaderboard(idx, AssetAnalytics.Ranking.MOST_HOLDERS, 10).stream()
            .map(AssetAnalytics.RankedToken::asset)
            .toList(),
        "by holders: BAR 3 > FOO 2 > BAZ 1");
    assertEquals(
        List.of(
            KalxasFixtures.asset(baz),
            KalxasFixtures.asset(bar),
            KalxasFixtures.asset(foo)),
        AssetAnalytics.leaderboard(idx, AssetAnalytics.Ranking.NEWEST, 10).stream()
            .map(AssetAnalytics.RankedToken::asset)
            .toList(),
        "by recency: BAZ @300 > BAR @200 > FOO @100");

    List<AssetAnalytics.RankedToken> top1 =
        AssetAnalytics.leaderboard(idx, AssetAnalytics.Ranking.TOP_SUPPLY, 1);
    assertEquals(1, top1.size(), "limit respected");
    assertEquals(KalxasFixtures.asset(foo), top1.get(0).asset());
    assertEquals(BigInteger.valueOf(100), top1.get(0).supply());
    assertEquals(2, top1.get(0).holderCount(), "FOO has 2 holders");
    assertEquals(100L, top1.get(0).firstMintSlot().orElseThrow());
  }

  @Test
  void newestLeaderboardExcludesFullyBurnedAssets() {
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x10,
                        List.of(),
                        List.of(Fixtures.assetOut(addrA, 1_000_000L, Fixtures.oneAsset(foo, 5))),
                        Fixtures.oneAsset(foo, 5))))));
    idx.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x20,
                        List.of(),
                        List.of(Fixtures.assetOut(addrB, 1_000_000L, Fixtures.oneAsset(bar, 7))),
                        Fixtures.oneAsset(bar, 7))))));
    idx.apply(
        new IngestBlock(
            Fixtures.point(300, 0xC3),
            3,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x30,
                        List.of(Fixtures.input(0x20, 0)),
                        List.of(Fixtures.adaOut(addrB, 1_000_000L)),
                        Fixtures.oneAsset(bar, -7))))));

    assertEquals(
        BigInteger.ZERO, idx.assetSupply(KalxasFixtures.asset(bar)), "BAR is fully burned");
    assertEquals(
        List.of(KalxasFixtures.asset(foo)),
        AssetAnalytics.leaderboard(idx, AssetAnalytics.Ranking.NEWEST, 10).stream()
            .map(AssetAnalytics.RankedToken::asset)
            .toList());
  }

  @Test
  void holdersSumMultipleOutputsAtSameAddressInOneBlock() {
    InMemoryIndex idx = new InMemoryIndex();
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
                            Fixtures.assetOut(addrA, 1_000_000L, Fixtures.oneAsset(foo, 5)),
                            Fixtures.assetOut(addrA, 1_000_000L, Fixtures.oneAsset(foo, 7))),
                        Fixtures.oneAsset(foo, 12))))));

    assertEquals(
        Map.of(hex(addrA), BigInteger.valueOf(12)),
        AssetAnalytics.holders(idx, KalxasFixtures.asset(foo)));
    assertEquals(1, AssetAnalytics.holderCount(idx, KalxasFixtures.asset(foo)));
    assertEquals(
        1,
        AssetAnalytics.leaderboard(idx, AssetAnalytics.Ranking.MOST_HOLDERS, 1)
            .get(0)
            .holderCount());
  }

  @Test
  void leaderboardTieAtLimitUsesDeterministicAssetIdOrdering() {
    InMemoryIndex idx = new InMemoryIndex();
    AssetId low = Fixtures.asset(0x01, "TIE");
    AssetId mid = Fixtures.asset(0x02, "TIE");
    AssetId high = Fixtures.asset(0x03, "TIE");
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x10,
                        List.of(),
                        List.of(Fixtures.assetOut(addrA, 1_000_000L, Fixtures.oneAsset(low, 5))),
                        Fixtures.oneAsset(low, 5))),
                Fixtures.btx(
                    Fixtures.txMint(
                        0x11,
                        List.of(),
                        List.of(Fixtures.assetOut(addrB, 1_000_000L, Fixtures.oneAsset(mid, 5))),
                        Fixtures.oneAsset(mid, 5))),
                Fixtures.btx(
                    Fixtures.txMint(
                        0x12,
                        List.of(),
                        List.of(Fixtures.assetOut(addrC, 1_000_000L, Fixtures.oneAsset(high, 5))),
                        Fixtures.oneAsset(high, 5))))));

    assertEquals(
        List.of(KalxasFixtures.asset(high), KalxasFixtures.asset(mid)),
        AssetAnalytics.leaderboard(idx, AssetAnalytics.Ranking.TOP_SUPPLY, 2).stream()
            .map(AssetAnalytics.RankedToken::asset)
            .toList());
    assertEquals(
        List.of(KalxasFixtures.asset(high), KalxasFixtures.asset(mid)),
        AssetAnalytics.leaderboard(idx, AssetAnalytics.Ranking.NEWEST, 2).stream()
            .map(AssetAnalytics.RankedToken::asset)
            .toList());
    assertEquals(
        List.of(KalxasFixtures.asset(high), KalxasFixtures.asset(mid)),
        AssetAnalytics.leaderboard(idx, AssetAnalytics.Ranking.MOST_HOLDERS, 2).stream()
            .map(AssetAnalytics.RankedToken::asset)
            .toList());
  }

  @Test
  void genericLeaderboardMaterializesSortKeysOnce() {
    AssetId burned = Fixtures.asset(0x0D, "BURNED");
    InMemoryIndex idx = new InMemoryIndex();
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
                            Fixtures.assetOut(addrA, 1_000_000L, Fixtures.oneAsset(foo, 70)),
                            Fixtures.assetOut(addrB, 1_000_000L, Fixtures.oneAsset(foo, 30))),
                        Fixtures.oneAsset(foo, 100))))));
    idx.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x20,
                        List.of(),
                        List.of(Fixtures.assetOut(addrA, 1_000_000L, Fixtures.oneAsset(bar, 60))),
                        Fixtures.oneAsset(bar, 60))))));
    idx.apply(
        new IngestBlock(
            Fixtures.point(300, 0xC3),
            3,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x30,
                        List.of(),
                        List.of(Fixtures.assetOut(addrA, 1_000_000L, Fixtures.oneAsset(baz, 10))),
                        Fixtures.oneAsset(baz, 10))))));
    idx.apply(
        new IngestBlock(
            Fixtures.point(400, 0xD4),
            4,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x40,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(
                                addrC, 1_000_000L, Fixtures.oneAsset(burned, 5))),
                        Fixtures.oneAsset(burned, 5))))));
    idx.apply(
        new IngestBlock(
            Fixtures.point(500, 0xE5),
            5,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x50,
                        List.of(Fixtures.input(0x40, 0)),
                        List.of(Fixtures.adaOut(addrC, 1_000_000L)),
                        Fixtures.oneAsset(burned, -5))))));

    CountingQueryIndex counted = new CountingQueryIndex(idx);
    int mintedAssets = idx.mintedAssets().size();

    assertEquals(
        List.of(KalxasFixtures.asset(foo), KalxasFixtures.asset(bar)),
        AssetAnalytics.leaderboard(counted, AssetAnalytics.Ranking.TOP_SUPPLY, 2).stream()
            .map(AssetAnalytics.RankedToken::asset)
            .toList());
    assertEquals(mintedAssets, counted.assetSupplyReads());
    assertEquals(2, counted.firstMintReads());

    counted.reset();

    assertEquals(
        List.of(KalxasFixtures.asset(baz), KalxasFixtures.asset(bar)),
        AssetAnalytics.leaderboard(counted, AssetAnalytics.Ranking.NEWEST, 2).stream()
            .map(AssetAnalytics.RankedToken::asset)
            .toList());
    assertEquals(mintedAssets, counted.assetSupplyReads());
    assertEquals(mintedAssets, counted.firstMintReads());
  }

  @Test
  void leaderboardEdgeCases() {
    assertTrue(
        AssetAnalytics.leaderboard(new InMemoryIndex(), AssetAnalytics.Ranking.TOP_SUPPLY, 10)
            .isEmpty(),
        "empty index ⇒ empty leaderboard");
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x10,
                        List.of(),
                        List.of(Fixtures.assetOut(addrA, 1_000_000L, Fixtures.oneAsset(foo, 5))),
                        Fixtures.oneAsset(foo, 5))))));
    assertTrue(
        AssetAnalytics.leaderboard(idx, AssetAnalytics.Ranking.TOP_SUPPLY, 0).isEmpty(),
        "limit 0 ⇒ empty");
  }

  private static final class CountingQueryIndex implements QueryIndex {
    private final QueryIndex delegate;
    private int assetSupplyReads;
    private int firstMintReads;

    CountingQueryIndex(QueryIndex delegate) {
      this.delegate = delegate;
    }

    int assetSupplyReads() {
      return assetSupplyReads;
    }

    int firstMintReads() {
      return firstMintReads;
    }

    void reset() {
      assetSupplyReads = 0;
      firstMintReads = 0;
    }

    @Override
    public Optional<IndexPoint> tip() {
      return delegate.tip();
    }

    @Override
    public int matchCount() {
      return delegate.matchCount();
    }

    @Override
    public Optional<Match> getMatch(OutputRef ref) {
      return delegate.getMatch(ref);
    }

    @Override
    public List<Match> matchesByAddress(byte[] address) {
      return delegate.matchesByAddress(address);
    }

    @Override
    public List<Match> matchesByPaymentCredential(Credential cred) {
      return delegate.matchesByPaymentCredential(cred);
    }

    @Override
    public List<Match> matchesByStakeCredential(Credential cred) {
      return delegate.matchesByStakeCredential(cred);
    }

    @Override
    public List<Match> matchesByAsset(com.zw3rk.bean.kalxas.model.AssetId asset) {
      return delegate.matchesByAsset(asset);
    }

    @Override
    public List<Match> matchesByPolicy(byte[] policyId) {
      return delegate.matchesByPolicy(policyId);
    }

    @Override
    public List<Match> createdBy(byte[] txId) {
      return delegate.createdBy(txId);
    }

    @Override
    public List<Match> spentBy(byte[] txId) {
      return delegate.spentBy(txId);
    }

    @Override
    public Optional<byte[]> datum(byte[] hash) {
      return delegate.datum(hash);
    }

    @Override
    public Optional<ScriptEntry> script(byte[] hash) {
      return delegate.script(hash);
    }

    @Override
    public List<InMemoryIndex.MetadataEntry> metadata(long slot) {
      return delegate.metadata(slot);
    }

    @Override
    public Optional<TxRecord> tx(byte[] txId) {
      return delegate.tx(txId);
    }

    @Override
    public BigInteger assetSupply(com.zw3rk.bean.kalxas.model.AssetId asset) {
      assetSupplyReads++;
      return delegate.assetSupply(asset);
    }

    @Override
    public OptionalLong assetFirstMintSlot(com.zw3rk.bean.kalxas.model.AssetId asset) {
      firstMintReads++;
      return delegate.assetFirstMintSlot(asset);
    }

    @Override
    public List<com.zw3rk.bean.kalxas.model.AssetId> mintedAssets() {
      return delegate.mintedAssets();
    }

    @Override
    public List<Match> allMatches() {
      return delegate.allMatches();
    }
  }
}
