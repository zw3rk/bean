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
package com.zw3rk.bean.index.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexTrade;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.dex.PoolState;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ProjectionBundleStoreTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String DEX_POOLS_V1_HASH =
      "93cbb676273ad4c89246c054fcba1b83f8422d1cb36eb464195be39bc1bb420b";
  private static final String DEX_POOLS_V1_HEX =
      "85756265616e2d696e6465782d70726f6a656374696f6e01696465782d706f6f6c738218645820"
          + "a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1"
          + "828218645820a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1"
          + "a1a1a1a1a1a1a16c4d494e535741505f56313a708f6a4d494e535741505f56316170"
          + "f61a000f424082581caaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          + "45544f4b454e1927101903e51903e81903e31903e81903e51903e8186401627478";
  private static final String DEX_TRADES_V1_HASH =
      "f4d3327510f66d7a7026440d124558c30a718c57da7de429e3ed2fbe0bb0d656";
  private static final String DEX_TRADES_V1_HEX =
      "85756265616e2d696e6465782d70726f6a656374696f6e016a6465782d7472616465738218645820"
          + "a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1"
          + "848218645820a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1"
          + "a1a1a1a1a1a1a16c4d494e535741505f56313a708f6a4d494e535741505f56316170"
          + "f61a000f424082581caaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          + "45544f4b454e1927101903e51903e81903e31903e81903e51903e8186401627478"
          + "a1696164617c746f6b656e82186401a1696164617c746f6b656e818a6a4d494e535741"
          + "505f56316170f6186482581caaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          + "aaaaaaaa45544f4b454e0a186401627478f6";
  private static final String LEDGER_V1_HASH =
      "cd007f0175952db3ab45d00b2d6f7dce2a29887b25cf20ffa647ff0700005b7e";
  private static final String LEDGER_V1_FILENAME =
      "ledger-cd007f0175952db3ab45d00b2d6f7dce2a29887b25cf20ffa647ff0700005b7e.cbor";
  private static final String LEDGER_V1_HEX =
      "85756265616e2d696e6465782d70726f6a656374696f6e01666c65646765728218645820a1a1a1a1a1a1a1a1"
          + "a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a18b8218645820a1a1a1a1a1a1a1a1a1a1a1a1a1a1"
          + "a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a178383062306230623062306230623062306230623062306230"
          + "62306230623062306230623062306230623062306230623062306230623062306258200c0c0c0c0c0c0c0c0c"
          + "0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0ca17838306230623062306230623062306230623062"
          + "3062306230623062306230623062306230623062306230623062306230623062306230623062827468747470"
          + "733a2f2f706f6f6c2e6578616d706c6558200f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f"
          + "0f0f0f0f0f0fa178383062306230623062306230623062306230623062306230623062306230623062306230"
          + "623062306230623062306230623062306230623062871a000f4240190154743078312e656238353165623835"
          + "31656238702d36581d444444444444444444444444444444444444444444444444444444444481581c777777"
          + "77777777777777777777777777777777777777777777777777816d72656c61792e6578616d706c6519012ca1"
          + "82f4581c0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e581c0b0b0b0b0b0b0b0b0b0b"
          + "0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b8182f4581c0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d"
          + "0d0d0d0d0d0d0da182f4581c0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d82781a68"
          + "747470733a2f2f616e63686f722e6578616d706c652f646f6358202121212121212121212121212121212121"
          + "212121212121212121212121212121a16870726f706f73616c82781a68747470733a2f2f616e63686f722e65"
          + "78616d706c652f646f6358202121212121212121212121212121212121212121212121212121212121212121"
          + "a16c636f6e737469747574696f6e82781a68747470733a2f2f616e63686f722e6578616d706c652f646f6358"
          + "202121212121212121212121212121212121212121212121212121212121212121a164766f746582781a6874"
          + "7470733a2f2f616e63686f722e6578616d706c652f646f635820212121212121212121212121212121212121"
          + "212121212121212121212121212182a182582030303030303030303030303030303030303030303030303030"
          + "3030303030303000841a000f4240581de0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0"
          + "e0810682781a68747470733a2f2f616e63686f722e6578616d706c652f646f63582021212121212121212121"
          + "21212121212121212121212121212121212121212121a1825820303030303030303030303030303030303030"
          + "303030303030303030303030303000a18268445245505f4b4559581c44444444444444444444444444444444"
          + "44444444444444444444444463594553";

  @TempDir Path tmp;

  @Test
  void writesAndReadsProjectionBundle() throws Exception {
    ProjectionBundleStore.Bundle bundle = bundle();
    Path projections = tmp.resolve("projections");

    List<ProjectionSnapshot> snapshots = ProjectionBundleStore.writeBundle(projections, bundle);
    ProjectionBundleStore.Bundle restored =
        ProjectionBundleStore.readBundle(projections, snapshots);

    assertEquals(4, snapshots.size());
    assertTrue(
        snapshots.stream().allMatch(s -> s.version() == ProjectionBundleStore.FORMAT_VERSION));
    for (ProjectionSnapshot snapshot : snapshots) {
      assertTrue(snapshot.path().startsWith(snapshot.name() + "-" + snapshot.contentHash()));
      assertTrue(snapshot.path().endsWith(".cbor"));
      assertFalse(Files.exists(projections.resolve(snapshot.name() + ".cbor")));
    }
    assertEquals(bundle.tip(), restored.tip());
    assertArrayEquals(
        Fixtures.baseAddress(0x01, 0x02),
        restored.handles().history().get("cardano").get(0).address());
    assertEquals(
        BigInteger.valueOf(1_000_000L),
        restored.dexPools().latest().get("MINSWAP_V1:p").reserveA());
    assertEquals(995, restored.dexPools().latest().get("MINSWAP_V1:p").bidFeeNumerator());
    assertEquals(997, restored.dexPools().latest().get("MINSWAP_V1:p").askFeeNumerator());
    assertEquals(
        BigInteger.valueOf(100), restored.dexTrades().byPair().get("ada|token").adaVolume());
    assertEquals(1, restored.dexTrades().recent().get("ada|token").size());
    assertTrue(
        restored.dexTrades().recent().get("ada|token").getFirst().orderDetail().isEmpty(),
        "legacy aggregate trades keep empty order detail");
    assertArrayEquals(Fixtures.hash32(0x0C), restored.ledger().pools().get(poolHex()));
    assertEquals(Optional.of(300L), restored.ledger().poolParams().get(poolHex()).retiredEpoch());
    assertEquals(1, restored.ledger().gov().tabledCount());
    assertEquals(1, restored.ledger().gov().votes().size());
  }

  @Test
  void writesAndReadsSundaeV3TokenTokenDexTradeWithZeroAdaVolume() throws Exception {
    ProjectionBundleStore.Bundle base = bundle();
    DexTrade trade = sundaeTrade(base.tip());
    String pair = DexTradeTracker.pairKey(trade);
    ProjectionBundleStore.Bundle bundle =
        new ProjectionBundleStore.Bundle(
            base.handles(),
            base.dexPools(),
            new DexTradeTracker.Snapshot(
                base.tip(),
                Map.of(),
                Map.of(pair, new DexTradeTracker.PairVolume(BigInteger.ZERO, 1)),
                Map.of(pair, List.of(trade))),
            base.ledger());
    Path projections = tmp.resolve("sundae-token-token");

    List<ProjectionSnapshot> snapshots = ProjectionBundleStore.writeBundle(projections, bundle);
    DexTradeTracker.Snapshot restored =
        ProjectionBundleStore.readBundle(projections, snapshots).dexTrades();

    assertEquals(new DexTradeTracker.PairVolume(BigInteger.ZERO, 1), restored.byPair().get(pair));
    DexTrade restoredTrade = restored.recent().get(pair).getFirst();
    assertEquals(Dex.SUNDAESWAP_V3, restoredTrade.dex());
    assertEquals(trade.assetIn(), restoredTrade.assetIn());
    assertEquals(trade.amountIn(), restoredTrade.amountIn());
    assertEquals(trade.assetOut(), restoredTrade.assetOut());
    assertEquals(trade.amountOut(), restoredTrade.amountOut());
    assertEquals(trade.orderDetail(), restoredTrade.orderDetail());
    DexTrade.OrderDetail detail = restoredTrade.orderDetail().orElseThrow();
    assertEquals("11cc2058#0", detail.orderRef());
    assertEquals(BigInteger.valueOf(9_660_600_159L), detail.grossInputAmount());
    assertEquals(BigInteger.valueOf(299_818_735L), detail.grossOutputAmount());
    assertEquals(BigInteger.valueOf(299_000_000L), detail.minimumOutputAmount());
    assertEquals(BigInteger.valueOf(299_818_735L), detail.payoutAmount());
    assertEquals("symmetric", detail.feeSide());
    assertTrue(restoredTrade.adaVolume().isEmpty());
  }

  @Test
  void readsLegacyDexTradeSnapshotWithoutOrderDetail() throws Exception {
    Path file = tmp.resolve("legacy-dex-trades.cbor");
    IndexPoint tip = tip();
    CborWriter w = new CborWriter();
    w.writeArrayHeader(5)
        .writeText("bean-index-projection")
        .writeUInt(ProjectionBundleStore.FORMAT_VERSION)
        .writeText(ProjectionBundleStore.DEX_TRADES);
    writePoint(w, tip);
    w.writeArrayHeader(4);
    writePoint(w, tip);
    w.writeMapHeader(0);
    w.writeMapHeader(1)
        .writeText("ada|token")
        .writeArrayHeader(2)
        .writeInteger(BigInteger.valueOf(100))
        .writeUInt(1);
    w.writeMapHeader(1).writeText("ada|token").writeArrayHeader(1);
    writeLegacyDexTrade(w, tip);
    Files.write(file, w.toByteArray());

    DexTradeTracker.Snapshot restored = ProjectionBundleStore.readDexTrades(file);

    DexTrade trade = restored.recent().get("ada|token").getFirst();
    assertEquals(Dex.MINSWAP_V1, trade.dex());
    assertEquals("legacy-p", trade.poolId());
    assertEquals(BigInteger.valueOf(100), trade.amountIn());
    assertTrue(trade.orderDetail().isEmpty());
  }

  @Test
  void readsLegacyDexPoolSnapshotWithSymmetricFeeDefaults() throws Exception {
    Path file = tmp.resolve("legacy-dex-pools.cbor");
    IndexPoint tip = tip();
    CborWriter w = new CborWriter();
    w.writeArrayHeader(5)
        .writeText("bean-index-projection")
        .writeUInt(ProjectionBundleStore.FORMAT_VERSION)
        .writeText(ProjectionBundleStore.DEX_POOLS);
    writePoint(w, tip);
    w.writeArrayHeader(2);
    writePoint(w, tip);
    w.writeMapHeader(1).writeText("MINSWAP_V1:legacy-p");
    writeLegacyPoolState(w, tip);
    Files.write(file, w.toByteArray());

    DexPoolTracker.Snapshot restored = ProjectionBundleStore.readDexPools(file);

    PoolState pool = restored.latest().get("MINSWAP_V1:legacy-p");
    assertEquals(997, pool.feeNumerator());
    assertEquals(1000, pool.feeDenominator());
    assertEquals(997, pool.bidFeeNumerator());
    assertEquals(1000, pool.bidFeeDenominator());
    assertEquals(997, pool.askFeeNumerator());
    assertEquals(1000, pool.askFeeDenominator());
    assertFalse(pool.hasDirectionalFees());
  }

  @Test
  void writesDeterministicFilesForIdenticalProjectionState() throws Exception {
    ProjectionBundleStore.Bundle bundle = bundle();
    Path left = tmp.resolve("left");
    Path right = tmp.resolve("right");

    List<ProjectionSnapshot> leftSnapshots = ProjectionBundleStore.writeBundle(left, bundle);
    List<ProjectionSnapshot> rightSnapshots = ProjectionBundleStore.writeBundle(right, bundle);

    assertEquals(
        leftSnapshots.stream().map(ProjectionSnapshot::contentHash).toList(),
        rightSnapshots.stream().map(ProjectionSnapshot::contentHash).toList());
    for (ProjectionSnapshot snapshot : leftSnapshots) {
      assertArrayEquals(
          Files.readAllBytes(left.resolve(snapshot.path())),
          Files.readAllBytes(right.resolve(snapshot.path())));
    }
  }

  @Test
  void dexProjectionV1BytesHashesAndFileNamesStayCompatible() throws Exception {
    Path projections = tmp.resolve("v1-goldens");
    List<ProjectionSnapshot> snapshots = ProjectionBundleStore.writeBundle(projections, bundle());

    assertProjectionGolden(
        projections,
        snapshots,
        ProjectionBundleStore.DEX_POOLS,
        DEX_POOLS_V1_HASH,
        DEX_POOLS_V1_HEX);
    assertProjectionGolden(
        projections,
        snapshots,
        ProjectionBundleStore.DEX_TRADES,
        DEX_TRADES_V1_HASH,
        DEX_TRADES_V1_HEX);
  }

  @Test
  void ledgerRegistryProjectionV1BytesAndRoundTripStayCompatible() throws Exception {
    ProjectionBundleStore.Bundle original = bundle();
    Path first = tmp.resolve("ledger-v1-first");
    List<ProjectionSnapshot> firstSnapshots = ProjectionBundleStore.writeBundle(first, original);
    ProjectionSnapshot firstLedger =
        firstSnapshots.stream()
            .filter(snapshot -> snapshot.name().equals(ProjectionBundleStore.LEDGER))
            .findFirst()
            .orElseThrow();
    byte[] firstBytes = Files.readAllBytes(first.resolve(firstLedger.path()));

    assertEquals(1, ProjectionBundleStore.FORMAT_VERSION);
    assertEquals(1, firstLedger.version());
    assertEquals(LEDGER_V1_HASH, firstLedger.contentHash());
    assertEquals(LEDGER_V1_FILENAME, firstLedger.path());
    assertEquals(LEDGER_V1_HEX, HEX.formatHex(firstBytes));
    assertArrayEquals(HEX.parseHex(LEDGER_V1_HEX), firstBytes);

    ProjectionBundleStore.Bundle restored = ProjectionBundleStore.readBundle(first, firstSnapshots);
    assertEquals(original.ledger().tip(), restored.ledger().tip());
    assertEquals(original.ledger().poolParams().keySet(), restored.ledger().poolParams().keySet());
    assertEquals(original.ledger().dreps(), restored.ledger().dreps());
    assertEquals(original.ledger().gov().tabledCount(), restored.ledger().gov().tabledCount());

    Path rewritten = tmp.resolve("ledger-v1-rewritten");
    List<ProjectionSnapshot> rewrittenSnapshots =
        ProjectionBundleStore.writeBundle(rewritten, restored);
    ProjectionSnapshot rewrittenLedger =
        rewrittenSnapshots.stream()
            .filter(snapshot -> snapshot.name().equals(ProjectionBundleStore.LEDGER))
            .findFirst()
            .orElseThrow();
    assertEquals(LEDGER_V1_HASH, rewrittenLedger.contentHash());
    assertEquals(LEDGER_V1_FILENAME, rewrittenLedger.path());
    assertArrayEquals(firstBytes, Files.readAllBytes(rewritten.resolve(rewrittenLedger.path())));
  }

  @Test
  void rejectsUnsupportedProjectionFormatVersion() throws Exception {
    Path file = tmp.resolve("handle.cbor");
    IndexPoint tip = tip();
    CborWriter w = new CborWriter();
    w.writeArrayHeader(5)
        .writeText("bean-index-projection")
        .writeUInt(ProjectionBundleStore.FORMAT_VERSION + 1)
        .writeText(ProjectionBundleStore.HANDLE)
        .writeArrayHeader(2)
        .writeUInt(tip.slot())
        .writeBytes(tip.hash())
        .writeArrayHeader(3)
        .writeArrayHeader(0)
        .writeArrayHeader(2)
        .writeUInt(tip.slot())
        .writeBytes(tip.hash())
        .writeMapHeader(0);
    Files.write(file, w.toByteArray());

    assertThrows(IllegalStateException.class, () -> ProjectionBundleStore.readHandle(file));
  }

  static ProjectionBundleStore.Bundle bundle() {
    IndexPoint tip = tip();
    HandleIndex.Snapshot handles =
        new HandleIndex.Snapshot(
            List.of(AdaHandle.mainnetPolicy()),
            tip,
            Map.of(
                "cardano",
                List.of(new HandleIndex.Move(Fixtures.baseAddress(0x01, 0x02), tip.slot()))));
    PoolState pool = poolState(tip);
    DexPoolTracker.Snapshot dexPools = new DexPoolTracker.Snapshot(tip, Map.of(pool.key(), pool));
    DexTrade trade =
        new DexTrade(
            Dex.MINSWAP_V1,
            "p",
            Optional.empty(),
            BigInteger.valueOf(100),
            Optional.of(asset()),
            BigInteger.valueOf(10),
            tip.slot(),
            1,
            "tx");
    DexTradeTracker.Snapshot dexTrades =
        new DexTradeTracker.Snapshot(
            tip,
            Map.of(pool.key(), pool),
            Map.of("ada|token", new DexTradeTracker.PairVolume(BigInteger.valueOf(100), 1)),
            Map.of("ada|token", List.of(trade)));
    return new ProjectionBundleStore.Bundle(handles, dexPools, dexTrades, ledger(tip));
  }

  private static LedgerProjection.Snapshot ledger(IndexPoint tip) {
    byte[] poolId = Fixtures.hash28(0x0B);
    LedgerStateEventProjection.Credential staker =
        new LedgerStateEventProjection.Credential(false, Fixtures.hash28(0x0E));
    LedgerStateEventProjection.Credential drep =
        new LedgerStateEventProjection.Credential(false, Fixtures.hash28(0x0D));
    Cert.Anchor anchor = new Cert.Anchor("https://anchor.example/doc", Fixtures.hash32(0x21));
    LedgerStateEventProjection.Anchor registryAnchor =
        new LedgerStateEventProjection.Anchor("https://anchor.example/doc", Fixtures.hash32(0x21));
    Governance.GovActionId actionId = new Governance.GovActionId(Fixtures.txId(0x30), 0);
    Governance.Voter voter = new Governance.Voter(Governance.Role.DREP_KEY, Fixtures.hash28(0x44));
    GovState gov =
        GovState.seeded(
            Map.of(
                actionId,
                new Governance.ProposalProcedure(
                    1_000_000L,
                    Fixtures.bytes(29, 0xE0),
                    new Governance.GovAction.InfoAction(),
                    Optional.of(anchor))),
            Map.of(actionId, Map.of(voter, Governance.Vote.YES)));
    return new LedgerProjection.Snapshot(
        tip,
        Map.of(poolHex(), Fixtures.hash32(0x0C)),
        Map.of(
            poolHex(),
            new LedgerStateEventProjection.Anchor("https://pool.example", Fixtures.hash32(0x0F))),
        Map.of(
            poolHex(),
            new LedgerProjection.PoolParams(
                1_000_000L,
                340L,
                0.03,
                Fixtures.bytes(29, 0x44),
                List.of(Fixtures.hash28(0x77)),
                List.of("relay.example"),
                Optional.of(300L))),
        Map.of(staker, poolId),
        java.util.Set.of(drep),
        Map.of(drep, registryAnchor),
        Map.of("proposal", anchor),
        Map.of("constitution", anchor),
        Map.of("vote", anchor),
        gov);
  }

  private static PoolState poolState(IndexPoint tip) {
    return new PoolState(
        Dex.MINSWAP_V1,
        "p",
        Optional.empty(),
        BigInteger.valueOf(1_000_000L),
        Optional.of(asset()),
        BigInteger.valueOf(10_000L),
        997,
        1000,
        995,
        1000,
        997,
        1000,
        tip.slot(),
        1,
        "tx");
  }

  private static AssetId asset() {
    return new AssetId(
        Fixtures.hash28(0xAA), "TOKEN".getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  private static DexTrade sundaeTrade(IndexPoint tip) {
    return new DexTrade(
        Dex.SUNDAESWAP_V3,
        "sundae-p",
        Optional.of(sundaeAsset(0xB1, "NIGHT")),
        BigInteger.valueOf(9_660_600_159L),
        Optional.of(sundaeAsset(0xB2, "USDM")),
        BigInteger.valueOf(299_818_735L),
        tip.slot(),
        1,
        "sundae-tx",
        Optional.of(
            new DexTrade.OrderDetail(
                "11cc2058#0",
                BigInteger.valueOf(9_660_600_159L),
                BigInteger.valueOf(299_818_735L),
                BigInteger.valueOf(299_000_000L),
                BigInteger.valueOf(299_818_735L),
                "symmetric")));
  }

  private static AssetId sundaeAsset(int policyFill, String name) {
    return new AssetId(
        Fixtures.hash28(policyFill), name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  private static void writeLegacyDexTrade(CborWriter w, IndexPoint tip) {
    w.writeArrayHeader(9)
        .writeText(Dex.MINSWAP_V1.name())
        .writeText("legacy-p")
        .writeNull()
        .writeInteger(BigInteger.valueOf(100));
    writeAsset(w, Optional.of(asset()));
    w.writeInteger(BigInteger.TEN).writeUInt(tip.slot()).writeUInt(1).writeText("legacy-tx");
  }

  private static void writeLegacyPoolState(CborWriter w, IndexPoint tip) {
    w.writeArrayHeader(11)
        .writeText(Dex.MINSWAP_V1.name())
        .writeText("legacy-p")
        .writeNull()
        .writeInteger(BigInteger.valueOf(1_000_000L));
    writeAsset(w, Optional.of(asset()));
    w.writeInteger(BigInteger.valueOf(10_000L))
        .writeUInt(997)
        .writeUInt(1000)
        .writeUInt(tip.slot())
        .writeUInt(1)
        .writeText("legacy-tx");
  }

  private static void writeAsset(CborWriter w, Optional<AssetId> asset) {
    if (asset.isEmpty()) {
      w.writeNull();
      return;
    }
    w.writeArrayHeader(2).writeBytes(asset.get().policyId()).writeBytes(asset.get().assetName());
  }

  private static void writePoint(CborWriter w, IndexPoint point) {
    w.writeArrayHeader(2).writeUInt(point.slot()).writeBytes(point.hash());
  }

  private static IndexPoint tip() {
    return Fixtures.point(100, 0xA1);
  }

  private static String poolHex() {
    return java.util.HexFormat.of().formatHex(Fixtures.hash28(0x0B));
  }

  private static void assertProjectionGolden(
      Path dir,
      List<ProjectionSnapshot> snapshots,
      String name,
      String expectedHash,
      String expectedHex)
      throws Exception {
    ProjectionSnapshot snapshot =
        snapshots.stream().filter(s -> s.name().equals(name)).findFirst().orElseThrow();
    String expectedFile = name + "-" + expectedHash + ".cbor";
    assertEquals(ProjectionBundleStore.FORMAT_VERSION, snapshot.version());
    assertEquals(expectedHash, snapshot.contentHash());
    assertEquals(expectedFile, snapshot.path());
    assertEquals(expectedHex, HEX.formatHex(Files.readAllBytes(dir.resolve(expectedFile))));
  }
}
