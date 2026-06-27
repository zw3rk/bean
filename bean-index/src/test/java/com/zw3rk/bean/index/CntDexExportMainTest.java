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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.analytics.JsonEachRowSinks;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.dex.Dex;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoders;
import com.zw3rk.bean.index.dex.SundaeSwapV3FixtureSupport;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Focused CNT/DEX exporter coverage for CIP-26 registry metadata behavior. */
final class CntDexExportMainTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] MIN_POOL_NFT_POLICY =
      HEX.parseHex("0be55d262b29f564998ff81efe21bdc0022621c12f15af08d0f2ddb1");
  private static final byte[] MIN_TOKEN_POLICY = minTokenPolicy();

  @Test
  void cip26DirPopulatesCntAssetRows(@TempDir Path dir) throws Exception {
    AssetId bean = Fixtures.asset(0x0A, "BEAN");
    Path indexDir = dir.resolve("index");
    buildOneAssetIndex(indexDir, bean);

    Path cip26Dir = dir.resolve("cip26");
    Files.createDirectories(cip26Dir);
    Files.writeString(cip26Dir.resolve("bean.json"), cip26Mapping(bean), StandardCharsets.UTF_8);

    Path outDir = dir.resolve("out");
    String err =
        captureErr(
            () ->
                CntDexExportMain.main(
                    args(indexDir, outDir, dir.resolve("work"), "--cip26-dir=" + cip26Dir)));

    String row = Files.readString(outDir.resolve("cnt_asset.jsonl"), StandardCharsets.UTF_8);
    assertTrue(row.contains("\"ticker\":\"BEAN\""), row);
    assertTrue(row.contains("\"decimals\":6"), row);
    assertTrue(row.contains("\"name\":\"Bean Token\""), row);
    assertFalse(err.contains("without --cip26-dir"), err);
    assertCntOnlyOutput(outDir);
  }

  @Test
  void missingCip26DirWarnsAndLeavesRegistryFieldsEmpty(@TempDir Path dir) throws Exception {
    AssetId bean = Fixtures.asset(0x0A, "BEAN");
    Path indexDir = dir.resolve("index");
    buildOneAssetIndex(indexDir, bean);

    Path outDir = dir.resolve("out");
    String err =
        captureErr(() -> CntDexExportMain.main(args(indexDir, outDir, dir.resolve("work"))));

    String row = Files.readString(outDir.resolve("cnt_asset.jsonl"), StandardCharsets.UTF_8);
    assertTrue(err.contains("WARNING"), err);
    assertTrue(err.contains("without --cip26-dir"), err);
    assertTrue(err.contains("ticker/name fields are empty"), err);
    assertTrue(err.contains("decimals default to 0"), err);
    assertTrue(row.contains("\"ticker\":\"\""), row);
    assertTrue(row.contains("\"decimals\":0"), row);
    assertTrue(row.contains("\"name\":\"\""), row);
    assertCntOnlyOutput(outDir);
  }

  @Test
  void cntOnlyDoesNotEmitOrRewriteDexOutputs(@TempDir Path dir) throws Exception {
    AssetId bean = Fixtures.asset(0x0A, "BEAN");
    Path indexDir = dir.resolve("index");
    buildOneAssetIndex(indexDir, bean);

    Path outDir = dir.resolve("out");
    Files.createDirectories(outDir);
    Path stalePoolState = outDir.resolve("dex_pool_state.jsonl");
    Path staleSwap = outDir.resolve("dex_swap.jsonl");
    Files.writeString(stalePoolState, "stale-pool-state\n", StandardCharsets.UTF_8);
    Files.writeString(staleSwap, "stale-swap\n", StandardCharsets.UTF_8);

    CntDexExportMain.main(args(indexDir, outDir, dir.resolve("work")));

    assertTrue(Files.exists(outDir.resolve("cnt_asset.jsonl")), "CNT output is still written");
    assertFalse(Files.exists(outDir.resolve("dex_pool_state.jsonl.tmp")), "pool tmp untouched");
    assertFalse(Files.exists(outDir.resolve("dex_swap.jsonl.tmp")), "swap tmp untouched");
    assertEquals(
        "stale-pool-state\n",
        Files.readString(stalePoolState, StandardCharsets.UTF_8),
        "cnt-only must not rewrite an existing pool-state export");
    assertEquals(
        "stale-swap\n",
        Files.readString(staleSwap, StandardCharsets.UTF_8),
        "cnt-only must not rewrite an existing swap export");
  }

  @Test
  void cntOnlyRequiresOffHeapIndex(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet", "--cnt-only", "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("--cnt-only requires --off-heap-index"), ex.getMessage());
  }

  @Test
  void dexOnlyRequiresExplicitDex(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("--dex-only requires --dex=<DEX>"), ex.getMessage());
  }

  @Test
  void dexFilterRequiresDexOnly(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex=MINSWAP_V1",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("--dex=<DEX> requires --dex-only"), ex.getMessage());
  }

  @Test
  void cntOnlyAndDexOnlyAreMutuallyExclusive(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--cnt-only",
                      "--dex-only",
                      "--dex=MINSWAP_V1",
                      "--off-heap-index=" + dir.resolve("index"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("mutually exclusive"), ex.getMessage());
  }

  @Test
  void sundaeDexOnlyRequiresContextTradeFlag(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--dex=SUNDAESWAP_V3",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(
        ex.getMessage().contains("--experimental-sundae-v3-context-trades"), ex.getMessage());
  }

  @Test
  void unknownDexFilterIsRejected(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--dex=NOT_A_DEX",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("unknown --dex=NOT_A_DEX"), ex.getMessage());
  }

  @Test
  void dexExportHelperWritesSundaeContextSwapRows(@TempDir Path dir) throws Exception {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    Path outDir = dir.resolve("dex-out");

    long applied;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      applied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              List.of(c.block()),
              c.index(),
              DexTransactionContextTradeDecoders.sundaeSwapV3(),
              sink);
    }

    assertEquals(1, applied);
    String pool = Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertTrue(pool.contains("\"dex\":\"SUNDAESWAP_V3\""), pool);
    String swap = Files.readString(outDir.resolve("dex_swap.jsonl"), StandardCharsets.UTF_8);
    assertTrue(swap.contains("\"dex\":\"SUNDAESWAP_V3\""), swap);
    assertTrue(swap.contains("\"ada_volume\":0"), swap);
    assertTrue(swap.contains("\"tx_id\":\"" + c.scoop().txId() + "\""), swap);
    assertTrue(swap.contains("\"slot_no\":" + c.scoop().slot()), swap);
    assertTrue(swap.contains("\"block_no\":" + c.scoop().blockNo()), swap);
    assertTrue(
        swap.contains(
            "\"order_ref\":\"" + c.order().ref().txIdHex() + "#" + c.order().ref().index() + "\""),
        swap);
    assertTrue(swap.contains("\"order_gross_input\":" + c.order().offerAmount()), swap);
    assertTrue(swap.contains("\"order_gross_output\":" + c.scoop().expectedDeltaB().negate()), swap);
    assertTrue(swap.contains("\"order_min_output\":" + c.order().minimumReceiveAmount()), swap);
    assertTrue(swap.contains("\"order_payout\":" + c.scoop().expectedDeltaB().negate()), swap);
    assertTrue(swap.contains("\"order_fee_side\":\"symmetric\""), swap);
  }

  @Test
  void dexExportHelperFiltersRowsToRequestedDex(@TempDir Path dir) throws Exception {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    List<IngestBlock> blocks =
        List.of(
            minswapPoolBlock(100, 0xA1, 1, 0x10, 1_000_000L, 100),
            minswapPoolBlock(200, 0xB2, 2, 0x20, 1_100_000L, 91),
            c.block());

    Path sundaeOut = dir.resolve("sundae-only");
    long sundaeApplied;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(sundaeOut)) {
      sundaeApplied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              blocks,
              c.index(),
              DexTransactionContextTradeDecoders.sundaeSwapV3(),
              sink,
              Optional.of(Dex.SUNDAESWAP_V3));
    }

    assertEquals(3, sundaeApplied);
    String sundaePool =
        Files.readString(sundaeOut.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertTrue(sundaePool.contains("\"dex\":\"SUNDAESWAP_V3\""), sundaePool);
    assertFalse(sundaePool.contains("\"dex\":\"MINSWAP_V1\""), sundaePool);
    String sundaeSwap =
        Files.readString(sundaeOut.resolve("dex_swap.jsonl"), StandardCharsets.UTF_8);
    assertTrue(sundaeSwap.contains("\"dex\":\"SUNDAESWAP_V3\""), sundaeSwap);
    assertFalse(sundaeSwap.contains("\"dex\":\"MINSWAP_V1\""), sundaeSwap);

    Path minswapOut = dir.resolve("minswap-only");
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(minswapOut)) {
      CntDexExportMain.exportDexRows(
          "mainnet",
          blocks,
          c.index(),
          DexTransactionContextTradeDecoders.sundaeSwapV3(),
          sink,
          Optional.of(Dex.MINSWAP_V1));
    }

    String minswapPool =
        Files.readString(minswapOut.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    String minswapSwap =
        Files.readString(minswapOut.resolve("dex_swap.jsonl"), StandardCharsets.UTF_8);
    assertTrue(minswapPool.contains("\"dex\":\"MINSWAP_V1\""), minswapPool);
    assertTrue(minswapPool.contains("\"bid_fee_numerator\""), minswapPool);
    assertTrue(minswapPool.contains("\"ask_fee_numerator\""), minswapPool);
    assertTrue(minswapSwap.contains("\"dex\":\"MINSWAP_V1\""), minswapSwap);
    assertFalse(minswapPool.contains("\"dex\":\"SUNDAESWAP_V3\""), minswapPool);
    assertFalse(minswapSwap.contains("\"dex\":\"SUNDAESWAP_V3\""), minswapSwap);
  }

  private static String[] args(Path indexDir, Path outDir, Path workDir, String... extra) {
    String[] base =
        new String[] {
          "--network=mainnet",
          "--cnt-only",
          "--off-heap-index=" + indexDir,
          "--cnt-work-dir=" + workDir,
          "--out-dir=" + outDir
        };
    String[] args = new String[base.length + extra.length];
    System.arraycopy(base, 0, args, 0, base.length);
    System.arraycopy(extra, 0, args, base.length, extra.length);
    return args;
  }

  private static byte[] minTokenPolicy() {
    byte[] policy = new byte[28];
    policy[0] = (byte) 0xCC;
    return policy;
  }

  private static IngestBlock minswapPoolBlock(
      long slot, int hashFill, long blockNo, int txid, long ada, long min) {
    MultiAsset value =
        new MultiAsset(
            Map.of(
                new AssetId(MIN_POOL_NFT_POLICY, "p".getBytes(StandardCharsets.UTF_8)),
                BigInteger.ONE,
                new AssetId(MIN_TOKEN_POLICY, "MIN".getBytes(StandardCharsets.UTF_8)),
                BigInteger.valueOf(min)));
    Transaction.Output out = Fixtures.assetOut(Fixtures.baseAddress(0x09, 0x09), ada, value);
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(txid, List.of(), List.of(out)))));
  }

  private static void buildOneAssetIndex(Path indexDir, AssetId asset) throws IOException {
    try (OffHeapIndex index = new OffHeapIndex(indexDir, 4096, 10)) {
      index.apply(
          new IngestBlock(
              Fixtures.point(100, 0xA1),
              1,
              List.of(
                  Fixtures.btx(
                      Fixtures.txMint(
                          0x10,
                          List.of(),
                          List.of(
                              Fixtures.assetOut(
                                  Fixtures.baseAddress(0x01, 0x02),
                                  2_000_000L,
                                  Fixtures.oneAsset(asset, 7))),
                          Fixtures.oneAsset(asset, 7))))));
      index.compact();
    }
  }

  private static void assertCntOnlyOutput(Path outDir) throws IOException {
    assertTrue(Files.exists(outDir.resolve("cnt_asset.jsonl")), "CNT output is written");
    assertFalse(Files.exists(outDir.resolve("cnt_asset.jsonl.tmp")), "CNT tmp is finalized");
    assertFalse(Files.exists(outDir.resolve("dex_pool_state.jsonl")), "no pool-state export");
    assertFalse(Files.exists(outDir.resolve("dex_pool_state.jsonl.tmp")), "no pool-state tmp");
    assertFalse(Files.exists(outDir.resolve("dex_swap.jsonl")), "no swap export");
    assertFalse(Files.exists(outDir.resolve("dex_swap.jsonl.tmp")), "no swap tmp");
  }

  private static String cip26Mapping(AssetId asset) {
    return "{"
        + "\"subject\":\""
        + Cip26Registry.subjectOf(asset)
        + "\","
        + "\"name\":{\"value\":\"Bean Token\",\"sequenceNumber\":0,\"signatures\":[]},"
        + "\"ticker\":{\"value\":\"BEAN\",\"sequenceNumber\":0,\"signatures\":[]},"
        + "\"decimals\":{\"value\":6,\"sequenceNumber\":0,\"signatures\":[]}"
        + "}";
  }

  private static String captureErr(ThrowingRunnable action) throws Exception {
    PrintStream previous = System.err;
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (PrintStream capture = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      System.setErr(capture);
      try {
        action.run();
      } finally {
        System.setErr(previous);
      }
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
