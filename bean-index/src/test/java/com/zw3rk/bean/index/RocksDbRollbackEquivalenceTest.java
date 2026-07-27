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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.AssetAnalytics.Ranking;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Live-follow rollback correctness for the RocksDB serving/export projections (ADR-0039; rules
 * 4/8).
 *
 * <p>The live node follows the chain, so the volatile (&lt; k) window rolls back in production. The
 * RocksDB CFs the CNT/DEX export reads ({@code ASSET_HOLDER_COUNT}, {@code ASSET_SUPPLY}, {@code
 * ASSET_FIRST_MINT}, {@code ASSET_ADDRESS_QTY}, {@code matches}, {@code spentAt}, {@code
 * byAddress}, {@code byPolicy}, {@code byAsset}, {@code txById}) are maintained
 * <em>incrementally</em> per block with a journaled reorg-undo. This pins that the maintained
 * projections, after an arbitrary apply+rollback sequence, equal a <em>from-scratch</em> {@link
 * InMemoryIndex} recompute over the surviving chain prefix — the independent reference
 * implementation.
 *
 * <p>These extend {@code RocksDbIndexTest} / {@code RollbackTest} into the gaps a prior adversarial
 * audit ranked: cross-block spend-driven holder <em>decrement</em> with an asserted intermediate
 * restored state (existing tests only undo a mint increment, or bundle burn+mint so the
 * intermediate is never observed); partial-spend-no-decrement; multi-asset UTxOs; and re-mint after
 * a full burn (first-mint slot retained). Settled (append-only) history never reorgs, so all
 * rollbacks stay on the volatile follow window.
 */
final class RocksDbRollbackEquivalenceTest {

  // Leaderboard page bigger than any corpus's distinct-asset/holder count, so the maintained
  // RocksDB leaderboard is compared to the InMemory recompute with no top-N truncation ambiguity.
  private static final int LB = 64;
  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] ADDR_A = Fixtures.baseAddress(0x01, 0x02);
  private static final byte[] ADDR_B = Fixtures.baseAddress(0x03, 0x04);
  private static final byte[] ADDR_C = Fixtures.baseAddress(0x05, 0x06);

  private static final AssetId FOO = Fixtures.asset(0x10, "FOO");
  private static final AssetId BAR = Fixtures.asset(0x11, "BAR");

  private static final IndexPoint P1 = Fixtures.point(100, 0xA1);
  private static final IndexPoint P2 = Fixtures.point(200, 0xB2);
  private static final IndexPoint P3 = Fixtures.point(300, 0xC3);
  private static final IndexPoint P4 = Fixtures.point(400, 0xD4);

  // ============================================================================================
  // (1) Cross-block SPEND-driven holder DECREMENT + rollback RESTORATION, asserting the
  //     INTERMEDIATE restored state (not bundled with a burn/mint undo).
  // ============================================================================================

  @Test
  void crossBlockSpendDecrementsHolderThenRollbackRestoresIt(@TempDir Path dir) throws Exception {
    // b1: mint 100 FOO to addr A (holder count -> 1).  b2: spend A's whole holding to addr B, no
    // asset in the output (a pure ADA payout) -> A no longer holds FOO -> holder count -> 0.
    IngestBlock b1 =
        block(
            P1,
            1,
            Fixtures.txMint(
                0x10,
                List.of(),
                List.of(Fixtures.assetOut(ADDR_A, 2_000_000L, Fixtures.oneAsset(FOO, 100))),
                Fixtures.oneAsset(FOO, 100)));
    IngestBlock b2 =
        block(
            P2,
            2,
            Fixtures.tx(
                0x20,
                List.of(Fixtures.input(0x10, 0)),
                List.of(Fixtures.adaOut(ADDR_B, 1_900_000L))));
    List<IngestBlock> chain = List.of(b1, b2);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      apply(rocks, chain, 2);
      // Intermediate: at tip=b2 the holder count is 0 (supply is still 100 — a spend is not a
      // burn).
      assertEquivalent(prefix(chain, 2), rocks);
      assertEquals(
          BigInteger.valueOf(100),
          rocks.assetSupply(KalxasFixtures.asset(FOO)),
          "spend is not a burn");
      assertTrue(
          holderCount(rocks, FOO).isEmpty(), "FOO has no holders while the only UTxO is spent");

      // Roll back the spend. The maintained holder projection must RESTORE A as a holder — the
      // intermediate state a burn+mint-undo bundle never exercises.
      rocks.rollbackTo(P1);
      assertEquivalent(prefix(chain, 1), rocks);
      assertEquals(
          1, holderCount(rocks, FOO).orElseThrow().holderCount(), "spend rollback re-holds");
      assertEquals(BigInteger.valueOf(100), rocks.assetSupply(KalxasFixtures.asset(FOO)));

      // Re-apply a DIFFERENT spend after the rollback (a reorg replay) and roll it back again.
      IndexPoint p2b = Fixtures.point(250, 0xBB);
      IngestBlock b2b =
          block(
              p2b,
              2,
              Fixtures.tx(
                  0x21,
                  List.of(Fixtures.input(0x10, 0)),
                  List.of(Fixtures.adaOut(ADDR_C, 1_900_000L))));
      rocks.apply(b2b);
      assertTrue(holderCount(rocks, FOO).isEmpty(), "reorg-replayed spend decrements again");
      rocks.rollbackTo(P1);
      assertEquals(
          1, holderCount(rocks, FOO).orElseThrow().holderCount(), "second rollback re-holds");
      assertEquivalent(prefix(chain, 1), rocks);
    }
  }

  // ============================================================================================
  // (3) Partial spend: two UTxOs of one asset at ONE address; spending one leaves the holder in
  //     place (holderCount unchanged, ASSET_ADDRESS_QTY decremented but non-zero). Forward + undo.
  // ============================================================================================

  @Test
  void partialSpendKeepsSingleHolderWithReducedQuantity(@TempDir Path dir) throws Exception {
    // b1: addr A gets two separate FOO UTxOs (30 + 70) — one distinct holder, quantity 100.
    IngestBlock b1 =
        block(
            P1,
            1,
            Fixtures.txMint(
                0x10,
                List.of(),
                List.of(
                    Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(FOO, 30)),
                    Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(FOO, 70))),
                Fixtures.oneAsset(FOO, 100)));
    // b2: spend only the first UTxO (30). A still holds the 70 UTxO -> holder count stays 1.
    IngestBlock b2 =
        block(
            P2,
            2,
            Fixtures.tx(
                0x20,
                List.of(Fixtures.input(0x10, 0)),
                List.of(Fixtures.adaOut(ADDR_B, 900_000L))));
    List<IngestBlock> chain = List.of(b1, b2);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      apply(rocks, chain, 2);
      assertEquivalent(prefix(chain, 2), rocks);
      assertEquals(
          1, holderCount(rocks, FOO).orElseThrow().holderCount(), "partial spend keeps the holder");
      // The remaining holdings (the 70 UTxO) are the InMemory oracle's single-holder tally.
      assertEquals(
          Map.of(HEX.formatHex(ADDR_A), BigInteger.valueOf(70)),
          AssetAnalytics.holders(prefix(chain, 2), KalxasFixtures.asset(FOO)),
          "residual quantity after partial spend");

      rocks.rollbackTo(P1);
      assertEquivalent(prefix(chain, 1), rocks);
      assertEquals(
          Map.of(HEX.formatHex(ADDR_A), BigInteger.valueOf(100)),
          AssetAnalytics.holders(prefix(chain, 1), KalxasFixtures.asset(FOO)),
          "rollback restores the full quantity");
      assertEquals(1, holderCount(rocks, FOO).orElseThrow().holderCount());
    }
  }

  // ============================================================================================
  // (4) Multi-asset UTxO: one output carries many assets; create then spend across blocks; all the
  //     per-asset holder counts move together on spend and restore together on rollback.
  // ============================================================================================

  @Test
  void multiAssetUtxoHolderCountsMoveAndRestoreTogether(@TempDir Path dir) throws Exception {
    // b1: mint FOO(5) and BAR(9) into ONE output at addr A -> both assets have holder count 1.
    IngestBlock b1 =
        block(
            P1,
            1,
            Fixtures.txMint(
                0x10,
                List.of(),
                List.of(Fixtures.assetOut(ADDR_A, 2_000_000L, twoAsset(FOO, 5, BAR, 9))),
                twoAsset(FOO, 5, BAR, 9)));
    // b2: spend the single multi-asset UTxO -> BOTH holder counts drop to 0 in one block.
    IngestBlock b2 =
        block(
            P2,
            2,
            Fixtures.tx(
                0x20,
                List.of(Fixtures.input(0x10, 0)),
                List.of(Fixtures.adaOut(ADDR_B, 1_900_000L))));
    List<IngestBlock> chain = List.of(b1, b2);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(b1);
      assertEquivalent(prefix(chain, 1), rocks);
      assertEquals(1, holderCount(rocks, FOO).orElseThrow().holderCount());
      assertEquals(1, holderCount(rocks, BAR).orElseThrow().holderCount());

      rocks.apply(b2);
      assertEquivalent(prefix(chain, 2), rocks);
      assertTrue(holderCount(rocks, FOO).isEmpty(), "multi-asset spend drops FOO holder");
      assertTrue(holderCount(rocks, BAR).isEmpty(), "multi-asset spend drops BAR holder");
      // Supplies are unchanged by a spend.
      assertEquals(BigInteger.valueOf(5), rocks.assetSupply(KalxasFixtures.asset(FOO)));
      assertEquals(BigInteger.valueOf(9), rocks.assetSupply(KalxasFixtures.asset(BAR)));

      rocks.rollbackTo(P1);
      assertEquivalent(prefix(chain, 1), rocks);
      assertEquals(1, holderCount(rocks, FOO).orElseThrow().holderCount(), "FOO holder restored");
      assertEquals(1, holderCount(rocks, BAR).orElseThrow().holderCount(), "BAR holder restored");
    }
  }

  // ============================================================================================
  // (5) Re-mint after a FULL burn: ASSET_FIRST_MINT keeps the ORIGINAL slot; supply/holders
  //     recover; NEWEST ordering is by the retained first-mint slot. Rollback across each boundary.
  // ============================================================================================

  @Test
  void remintAfterFullBurnRetainsFirstMintSlot(@TempDir Path dir) throws Exception {
    long firstMintSlot = P1.slot();
    // b1: first-mint FOO(7) to A at slot P1.  b2: also mint BAR(3) at P2 so NEWEST has two rows.
    IngestBlock b1 =
        block(
            P1,
            1,
            Fixtures.txMint(
                0x10,
                List.of(),
                List.of(Fixtures.assetOut(ADDR_A, 2_000_000L, Fixtures.oneAsset(FOO, 7))),
                Fixtures.oneAsset(FOO, 7)));
    IngestBlock b2 =
        block(
            P2,
            2,
            Fixtures.txMint(
                0x20,
                List.of(),
                List.of(Fixtures.assetOut(ADDR_B, 2_000_000L, Fixtures.oneAsset(BAR, 3))),
                Fixtures.oneAsset(BAR, 3)));
    // b3: FULLY burn FOO — spend A's UTxO and mint -7 -> supply 0, holders 0, first-mint retained.
    IngestBlock b3 =
        block(
            P3,
            3,
            Fixtures.txMint(
                0x30,
                List.of(Fixtures.input(0x10, 0)),
                List.of(Fixtures.adaOut(ADDR_C, 1_900_000L)),
                Fixtures.oneAsset(FOO, -7)));
    // b4: re-mint FOO(4) to C at a LATER slot P4 -> supply recovers; first-mint slot stays P1.
    IngestBlock b4 =
        block(
            P4,
            4,
            Fixtures.txMint(
                0x40,
                List.of(),
                List.of(Fixtures.assetOut(ADDR_C, 2_000_000L, Fixtures.oneAsset(FOO, 4))),
                Fixtures.oneAsset(FOO, 4)));
    List<IngestBlock> chain = List.of(b1, b2, b3, b4);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      apply(rocks, chain, 4);
      assertEquivalent(prefix(chain, 4), rocks);
      assertEquals(
          BigInteger.valueOf(4),
          rocks.assetSupply(KalxasFixtures.asset(FOO)),
          "supply recovered by the re-mint");
      assertEquals(
          firstMintSlot,
          rocks.assetFirstMintSlot(KalxasFixtures.asset(FOO)).orElseThrow(),
          "first-mint slot retained across burn+re-mint");
      assertEquals(1, holderCount(rocks, FOO).orElseThrow().holderCount(), "re-mint re-holds");
      // NEWEST orders by first-mint slot desc: BAR (P2) is newer than FOO (P1) despite FOO's
      // re-mint.
      List<com.zw3rk.bean.kalxas.model.AssetId> newest =
          AssetAnalytics.leaderboard(rocks, Ranking.NEWEST, LB).stream()
              .map(AssetAnalytics.RankedToken::asset)
              .toList();
      assertEquals(
          List.of(KalxasFixtures.asset(BAR), KalxasFixtures.asset(FOO)),
          newest,
          "NEWEST uses the retained first-mint slot");

      // While fully burned (roll back the re-mint): FOO is dropped from every leaderboard (supply
      // 0)
      // but its ASSET_FIRST_MINT row still exists — the recompute agrees.
      rocks.rollbackTo(P3);
      assertEquivalent(prefix(chain, 3), rocks);
      assertEquals(
          BigInteger.ZERO, rocks.assetSupply(KalxasFixtures.asset(FOO)), "fully burned");
      assertTrue(holderCount(rocks, FOO).isEmpty(), "no holders while burned");
      assertEquals(
          firstMintSlot,
          rocks.assetFirstMintSlot(KalxasFixtures.asset(FOO)).orElseThrow(),
          "first-mint slot survives the burn (only a mint sets it, no op clears it)");

      // Roll all the way back through the original mint: ASSET_FIRST_MINT is removed.
      rocks.rollbackTo(P2);
      assertEquivalent(prefix(chain, 2), rocks);
      rocks.rollbackTo(P1);
      assertEquivalent(prefix(chain, 1), rocks);
      assertTrue(
          rocks.assetFirstMintSlot(KalxasFixtures.asset(BAR)).isEmpty(),
          "BAR's first-mint undone with its mint block");
      assertEquals(
          firstMintSlot, rocks.assetFirstMintSlot(KalxasFixtures.asset(FOO)).orElseThrow());
    }
  }

  // ============================================================================================
  // (7) byAddress / byPolicy / byAsset / createdBy / spentBy / txById rollback-undo vs recompute,
  //     driven through transfers that re-home outputs between addresses across blocks.
  // ============================================================================================

  @Test
  void secondaryIndexesUndoTransfersBackToRecompute(@TempDir Path dir) throws Exception {
    // b1: mint FOO(50) to A.  b2: transfer to B (spend A's UTxO, re-output FOO(50) to B).
    // b3: transfer to C.  Each transfer re-homes the asset in byAddress + a fresh
    // createdBy/spentBy.
    IngestBlock b1 =
        block(
            P1,
            1,
            Fixtures.txMint(
                0x10,
                List.of(),
                List.of(Fixtures.assetOut(ADDR_A, 2_000_000L, Fixtures.oneAsset(FOO, 50))),
                Fixtures.oneAsset(FOO, 50)));
    IngestBlock b2 =
        block(
            P2,
            2,
            Fixtures.tx(
                0x20,
                List.of(Fixtures.input(0x10, 0)),
                List.of(Fixtures.assetOut(ADDR_B, 1_900_000L, Fixtures.oneAsset(FOO, 50)))));
    IngestBlock b3 =
        block(
            P3,
            3,
            Fixtures.tx(
                0x30,
                List.of(Fixtures.input(0x20, 0)),
                List.of(Fixtures.assetOut(ADDR_C, 1_800_000L, Fixtures.oneAsset(FOO, 50)))));
    List<IngestBlock> chain = List.of(b1, b2, b3);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      apply(rocks, chain, 3);
      assertEquivalent(prefix(chain, 3), rocks); // holder is C
      assertEquals(1, holderCount(rocks, FOO).orElseThrow().holderCount());

      rocks.rollbackTo(P2);
      assertEquivalent(prefix(chain, 2), rocks); // holder back to B, C's output gone

      rocks.rollbackTo(P1);
      assertEquivalent(prefix(chain, 1), rocks); // holder back to A, B's output gone, A un-spent

      // Reorg replay onto a divergent b2'/b3' and roll back once more.
      IngestBlock b2p =
          block(
              Fixtures.point(220, 0xBB),
              2,
              Fixtures.tx(
                  0x22,
                  List.of(Fixtures.input(0x10, 0)),
                  List.of(Fixtures.assetOut(ADDR_C, 1_900_000L, Fixtures.oneAsset(FOO, 50)))));
      rocks.apply(b2p);
      InMemoryIndex oracle = prefix(chain, 1);
      oracle.apply(b2p);
      assertEquivalent(oracle, rocks);
      rocks.rollbackTo(P1);
      assertEquivalent(prefix(chain, 1), rocks);
    }
  }

  // -------------------------------------------------------------------------------------------
  // helpers
  // -------------------------------------------------------------------------------------------

  /** The maintained-projection holder-count row for {@code asset}, empty when it has 0 holders. */
  private static java.util.Optional<AssetAnalytics.RankedToken> holderCount(
      RocksDbIndex rocks, AssetId asset) {
    return AssetAnalytics.leaderboard(rocks, Ranking.MOST_HOLDERS, LB).stream()
        .filter(t -> t.asset().equals(KalxasFixtures.asset(asset)))
        .findFirst();
  }

  private static IngestBlock block(IndexPoint point, long blockNo, Transaction tx) {
    return new IngestBlock(point, blockNo, List.of(Fixtures.btx(tx)));
  }

  private static MultiAsset twoAsset(AssetId a, long qa, AssetId b, long qb) {
    Map<AssetId, BigInteger> m = new LinkedHashMap<>();
    m.put(a, BigInteger.valueOf(qa));
    m.put(b, BigInteger.valueOf(qb));
    return new MultiAsset(m);
  }

  private static void apply(RocksDbIndex rocks, List<IngestBlock> blocks, int count) {
    for (int i = 0; i < count; i++) {
      rocks.apply(blocks.get(i));
    }
  }

  /** A from-scratch InMemory recompute over the first {@code count} blocks — the ground truth. */
  private static InMemoryIndex prefix(List<IngestBlock> blocks, int count) {
    InMemoryIndex idx = new InMemoryIndex();
    for (int i = 0; i < count; i++) {
      idx.apply(blocks.get(i));
    }
    return idx;
  }

  /**
   * Assert every maintained RocksDB projection the CNT/DEX export reads equals the from-scratch
   * {@link InMemoryIndex} recompute — the universe (assets, addresses, policies, txids, refs) is
   * derived from {@code expected}, so this is a full cross-check with no fixture-specific keys.
   */
  private static void assertEquivalent(InMemoryIndex expected, QueryIndex actual) {
    assertEquals(expected.tip(), actual.tip(), "tip");
    assertEquals(expected.matchCount(), actual.matchCount(), "matchCount");
    assertEquals(set(expected.allMatches()), set(actual.allMatches()), "matches + spentAt");
    assertEquals(set(expected.mintedAssets()), set(actual.mintedAssets()), "mintedAssets");

    for (Ranking ranking : Ranking.values()) {
      assertEquals(
          AssetAnalytics.leaderboard(expected, ranking, LB),
          AssetAnalytics.leaderboard(actual, ranking, LB),
          "leaderboard " + ranking + " (ASSET_HOLDER_COUNT/ASSET_SUPPLY/ASSET_FIRST_MINT)");
    }

    for (com.zw3rk.bean.kalxas.model.AssetId asset : expected.mintedAssets()) {
      assertEquals(expected.assetSupply(asset), actual.assetSupply(asset), "ASSET_SUPPLY " + asset);
      assertEquals(
          expected.assetFirstMintSlot(asset),
          actual.assetFirstMintSlot(asset),
          "ASSET_FIRST_MINT " + asset);
      assertEquals(
          set(expected.matchesByAsset(asset)),
          set(actual.matchesByAsset(asset)),
          "byAsset " + asset);
      assertEquals(
          set(expected.matchesByPolicy(asset.policyId())),
          set(actual.matchesByPolicy(asset.policyId())),
          "byPolicy " + asset);
    }

    // Universe of addresses + txids, from the surviving match set.
    Map<String, byte[]> addresses = new LinkedHashMap<>();
    Map<String, byte[]> txids = new LinkedHashMap<>();
    for (Match match : expected.allMatches()) {
      addresses.put(HEX.formatHex(match.address()), match.address());
      txids.put(HEX.formatHex(match.ref().txId()), match.ref().txId());
      match.spent().ifPresent(s -> txids.put(HEX.formatHex(s.spendingTxId()), s.spendingTxId()));
      assertEquals(expected.getMatch(match.ref()), actual.getMatch(match.ref()), "getMatch");
    }
    for (byte[] address : addresses.values()) {
      assertEquals(
          set(expected.matchesByAddress(address)),
          set(actual.matchesByAddress(address)),
          "byAddress");
    }
    for (byte[] txId : txids.values()) {
      assertEquals(set(expected.createdBy(txId)), set(actual.createdBy(txId)), "byCreatingTx");
      assertEquals(set(expected.spentBy(txId)), set(actual.spentBy(txId)), "bySpendingTx");
      assertEquals(expected.tx(txId), actual.tx(txId), "txById");
    }
  }

  private static <T> Set<T> set(List<T> list) {
    return new HashSet<>(list);
  }
}
