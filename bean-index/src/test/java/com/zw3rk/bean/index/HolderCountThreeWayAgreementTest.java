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

import com.zw3rk.bean.index.AssetAnalytics.Ranking;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.projection.ProjectionRow;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The three (four) distinct holder-count implementations must agree over one multi-holder /
 * multi-asset / burn corpus — a gap a prior audit flagged (they are never currently cross-checked
 * in one test). Under a volatile-window rollback the RocksDB serving/export projection must still
 * match the from-scratch recomputes:
 *
 * <ul>
 *   <li>{@link InMemoryIndex} recount — {@link AssetAnalytics#holderCount} over the UTxO set;
 *   <li>{@link RocksDbIndex#leaderboard} {@code MOST_HOLDERS} — the incrementally-maintained {@code
 *       ASSET_HOLDER_COUNT} projection, read live;
 *   <li>{@link RocksDbReadView#forEachPositiveAsset} — the CNT export's projection read path;
 *   <li>the LSM sort-merge — {@code CntAssetSnapshotProjection.emitFromOffHeap} over an {@link
 *       OffHeapIndex}, the ADR-0039 correctness oracle.
 * </ul>
 *
 * <p>RocksDB folds the full chain then rolls the volatile tail back to the surviving prefix; the
 * two recomputes fold only that surviving prefix. All four must produce the identical
 * asset&rarr;holder tally.
 */
final class HolderCountThreeWayAgreementTest {

  private static final String NETWORK = "mainnet";
  private static final HexFormat HEX = HexFormat.of();
  private static final Pattern HOLDER_COUNT_ROW =
      Pattern.compile(
          "\"policy_id\":\"(?<policy>[0-9a-f]*)\".*?\"asset_name\":\"(?<name>[0-9a-f]*)\".*?"
              + "\"holder_count\":(?<count>\\d+)");

  private static final AssetId GAMMA = KalxasFixtures.asset(0x0E, "GAMMA"); // two-address holder
  private static final AssetId FOO = KalxasFixtures.asset(0x10, "FOO"); // multi-asset UTxO
  private static final AssetId BAR = KalxasFixtures.asset(0x11, "BAR"); // multi-asset UTxO
  private static final AssetId SPENDY =
      KalxasFixtures.asset(0x12, "SPENDY"); // supply>0, 0 holders
  private static final AssetId HOT =
      KalxasFixtures.asset(0x13, "HOT"); // decremented then rolled back
  private static final AssetId COLD =
      KalxasFixtures.asset(0x14, "COLD"); // minted then rolled back

  private static final byte[] ADDR_A = Fixtures.baseAddress(0x01, 0x02);
  private static final byte[] ADDR_B = Fixtures.baseAddress(0x03, 0x04);
  private static final byte[] ADDR_C = Fixtures.baseAddress(0x05, 0x06);
  private static final byte[] ADDR_G1 = Fixtures.baseAddress(0x30, 0x31);
  private static final byte[] ADDR_G2 = Fixtures.baseAddress(0x32, 0x33);

  @Test
  void holderCountsAgreeAcrossImplementationsAfterRollback(@TempDir Path dir) throws Exception {
    List<IngestBlock> surviving = survivingPrefix(); // b1..b4
    List<IngestBlock> full = new ArrayList<>(surviving);
    full.add(hotSpendBlock()); // b5: spend HOT's UTxO (holder -> 0)
    full.add(coldMintBlock()); // b6: mint a brand-new COLD asset
    IndexPoint survivingTip = surviving.get(surviving.size() - 1).point();

    // Ground truth 1: from-scratch InMemory recount over the surviving prefix.
    InMemoryIndex inMem = new InMemoryIndex();
    surviving.forEach(inMem::apply);

    // Ground truth 2: LSM sort-merge over the surviving prefix (the ADR-0039 oracle).
    Map<AssetId, Long> lsm;
    try (OffHeapIndex offHeap = new OffHeapIndex(dir.resolve("lsm"), 4096, 10)) {
      surviving.forEach(offHeap::apply);
      offHeap.compact();
      List<ProjectionRow> rows = new ArrayList<>();
      CntAssetSnapshotProjection.emitFromOffHeap(
          NETWORK, offHeap, new Cip26Registry(), rows::add, dir.resolve("lsm-work"));
      lsm = parseHolderCounts(rows);
    }

    // Under test: RocksDB folds the FULL chain, then rolls the volatile tail back to the prefix.
    Map<AssetId, Long> rocksLeaderboard;
    try (RocksDbIndex rocks = RocksDbIndex.open(dir.resolve("rocks"))) {
      full.forEach(rocks::apply);
      rocks.rollbackTo(survivingTip);
      rocksLeaderboard = leaderboardHolderCounts(rocks);
    }
    // The CNT export's actual read path over the same rolled-back store.
    Map<AssetId, Long> rocksProjection;
    try (RocksDbReadView view = RocksDbReadView.openReadOnly(dir.resolve("rocks"))) {
      assertTrue(view.holderProjectionReady(), "projection stays current across rollback");
      rocksProjection = new TreeMap<>(ASSET_ORDER);
      view.forEachPositiveAsset(
          (asset, supply, holderCount, firstMintSlot) -> rocksProjection.put(asset, holderCount));
    }

    // Expected over the positive-SUPPLY universe (SPENDY has supply>0 but 0 holders; COLD is gone).
    Map<AssetId, Long> expectedPositiveSupply = new TreeMap<>(ASSET_ORDER);
    for (AssetId asset : inMem.mintedAssets()) {
      if (inMem.assetSupply(asset).signum() > 0) {
        expectedPositiveSupply.put(asset, (long) AssetAnalytics.holderCount(inMem, asset));
      }
    }

    // The corpus must actually exercise the edge cases, else agreement proves nothing.
    assertEquals(2L, expectedPositiveSupply.get(GAMMA), "GAMMA is a two-address holder");
    assertEquals(0L, expectedPositiveSupply.get(SPENDY), "SPENDY: supply>0 but no holders");
    assertEquals(1L, expectedPositiveSupply.get(HOT), "HOT decrement rolled back -> re-held");
    assertFalse(expectedPositiveSupply.containsKey(COLD), "COLD's mint rolled back -> absent");

    // Three-way agreement over the positive-supply universe (includes 0-holder SPENDY).
    assertEquals(
        expectedPositiveSupply,
        rocksProjection,
        "RocksDB projection == InMemory recount (export path)");
    assertEquals(expectedPositiveSupply, lsm, "LSM sort-merge == InMemory recount");

    // The MOST_HOLDERS leaderboard is the positive-HOLDER subset (0-holder SPENDY excluded).
    Map<AssetId, Long> expectedPositiveHolders = new TreeMap<>(ASSET_ORDER);
    expectedPositiveSupply.forEach(
        (asset, count) -> {
          if (count > 0) {
            expectedPositiveHolders.put(asset, count);
          }
        });
    assertEquals(
        expectedPositiveHolders,
        rocksLeaderboard,
        "RocksDB MOST_HOLDERS leaderboard == InMemory positive-holder recount");
  }

  // ---- corpus ---------------------------------------------------------------------------------

  private static List<IngestBlock> survivingPrefix() {
    return List.of(
        gammaTwoHolderBlock(), // b1: GAMMA holders 2
        multiAssetBlock(), // b2: FOO + BAR in one UTxO (holders 1 each)
        spentAssetBlock(), // b3: SPENDY supply 1, holders 0
        hotMintBlock()); // b4: HOT minted to A (holder 1)
  }

  /** Mint 10 GAMMA split 5/5 across two addresses -> holder count 2. */
  private static IngestBlock gammaTwoHolderBlock() {
    Transaction tx =
        Fixtures.txMint(
            0x60,
            List.of(),
            List.of(
                Fixtures.assetOut(ADDR_G1, 2_000_000L, rawOneAsset(GAMMA, 5)),
                Fixtures.assetOut(ADDR_G2, 2_000_000L, rawOneAsset(GAMMA, 5))),
            rawOneAsset(GAMMA, 10));
    return new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(Fixtures.btx(tx)));
  }

  /** Mint FOO(5) and BAR(9) into ONE output at addr A -> one holder each. */
  private static IngestBlock multiAssetBlock() {
    Map<com.zw3rk.bean.ledger.conway.AssetId, BigInteger> bundle = new LinkedHashMap<>();
    bundle.put(KalxasFixtures.toLedger(FOO), BigInteger.valueOf(5));
    bundle.put(KalxasFixtures.toLedger(BAR), BigInteger.valueOf(9));
    MultiAsset multi = new MultiAsset(bundle);
    Transaction tx =
        Fixtures.txMint(
            0x61, List.of(), List.of(Fixtures.assetOut(ADDR_A, 2_000_000L, multi)), multi);
    return new IngestBlock(Fixtures.point(200, 0xA2), 2, List.of(Fixtures.btx(tx)));
  }

  /** Mint SPENDY(1) then spend the only holding output -> supply 1, holders 0. */
  private static IngestBlock spentAssetBlock() {
    Transaction mint =
        Fixtures.txMint(
            0x62,
            List.of(),
            List.of(Fixtures.assetOut(ADDR_B, 2_000_000L, rawOneAsset(SPENDY, 1))),
            rawOneAsset(SPENDY, 1));
    Transaction spend =
        Fixtures.tx(
            0x63, List.of(Fixtures.input(0x62, 0)), List.of(Fixtures.adaOut(ADDR_C, 1_900_000L)));
    return new IngestBlock(
        Fixtures.point(300, 0xA3), 3, List.of(Fixtures.btx(mint), Fixtures.btx(spend)));
  }

  /** Mint HOT(100) to addr A -> holder 1. */
  private static IngestBlock hotMintBlock() {
    Transaction tx =
        Fixtures.txMint(
            0x64,
            List.of(),
            List.of(Fixtures.assetOut(ADDR_A, 2_000_000L, rawOneAsset(HOT, 100))),
            rawOneAsset(HOT, 100));
    return new IngestBlock(Fixtures.point(400, 0xA4), 4, List.of(Fixtures.btx(tx)));
  }

  /** b5 (rolled back): spend HOT's UTxO, no asset out -> HOT holder count would drop to 0. */
  private static IngestBlock hotSpendBlock() {
    Transaction spend =
        Fixtures.tx(
            0x65, List.of(Fixtures.input(0x64, 0)), List.of(Fixtures.adaOut(ADDR_B, 1_900_000L)));
    return new IngestBlock(Fixtures.point(500, 0xA5), 5, List.of(Fixtures.btx(spend)));
  }

  /** b6 (rolled back): mint a brand-new COLD asset. */
  private static IngestBlock coldMintBlock() {
    Transaction tx =
        Fixtures.txMint(
            0x66,
            List.of(),
            List.of(Fixtures.assetOut(ADDR_C, 2_000_000L, rawOneAsset(COLD, 3))),
            rawOneAsset(COLD, 3));
    return new IngestBlock(Fixtures.point(600, 0xA6), 6, List.of(Fixtures.btx(tx)));
  }

  // ---- helpers --------------------------------------------------------------------------------

  private static Map<AssetId, Long> leaderboardHolderCounts(RocksDbIndex rocks) {
    Map<AssetId, Long> out = new TreeMap<>(ASSET_ORDER);
    for (AssetAnalytics.RankedToken token :
        AssetAnalytics.leaderboard(rocks, Ranking.MOST_HOLDERS, 64)) {
      out.put(token.asset(), (long) token.holderCount());
    }
    return out;
  }

  private static Map<AssetId, Long> parseHolderCounts(List<ProjectionRow> rows) {
    Map<AssetId, Long> out = new TreeMap<>(ASSET_ORDER);
    for (ProjectionRow row : rows) {
      if (row.table() != com.zw3rk.bean.index.projection.ProjectionTableSpecs.CNT_ASSET) {
        continue;
      }
      Matcher m = HOLDER_COUNT_ROW.matcher(row.jsonLine());
      if (!m.find()) {
        throw new IllegalStateException("no holder_count in cnt_asset row: " + row.jsonLine());
      }
      AssetId asset = new AssetId(HEX.parseHex(m.group("policy")), HEX.parseHex(m.group("name")));
      out.put(asset, Long.parseLong(m.group("count")));
    }
    return out;
  }

  private static MultiAsset rawOneAsset(AssetId asset, long quantity) {
    return KalxasFixtures.toLedger(KalxasFixtures.oneAsset(asset, quantity));
  }

  private static final java.util.Comparator<AssetId> ASSET_ORDER =
      java.util.Comparator.comparing((AssetId a) -> HEX.formatHex(a.policyId()))
          .thenComparing(a -> HEX.formatHex(a.assetName()));
}
