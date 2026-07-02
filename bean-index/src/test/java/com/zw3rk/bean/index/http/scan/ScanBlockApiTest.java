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
package com.zw3rk.bean.index.http.scan;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * ScanBlockApi reshaper: the cardanoscan block JSON is byte-for-byte what the header + body imply.
 */
final class ScanBlockApiTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] BLOCK_HASH = filled(32, 0xBB);
  private static final byte[] ISSUER = filled(28, 0x11); // pool operator key hash → slotLeader

  private BlockHeader header(byte[] prevHash) {
    return new BlockHeader(
        7, // eraIndex (Conway block arm)
        42, // blockNo
        1000, // slot
        prevHash,
        ISSUER,
        filled(32, 0xCC), // vrfOutput
        999, // bodySize
        filled(32, 0xDD), // bodyHash
        5, // opcertCounter
        9, // protocolMajor
        0, // protocolMinor
        new byte[0]); // rawHeader
  }

  /** An ada-only tx with the given fee and output coins. */
  private Transaction adaTx(int id, long fee, long... coins) {
    var outs = new java.util.ArrayList<Transaction.Output>();
    for (long c : coins) {
      outs.add(new Transaction.Output(filled(29, 0x01), Transaction.Value.ada(c)));
    }
    return new Transaction(filled(32, id), List.of(), outs, fee);
  }

  /** A minting tx (so assetTxCount counts it) with one output and one minted asset. */
  private Transaction mintTx(int id, long fee, long coin) {
    MultiAsset mint =
        new MultiAsset(
            Map.of(new AssetId(filled(28, 0x0A), new byte[] {1, 2}), BigInteger.valueOf(5)));
    return new Transaction(
        filled(32, id),
        List.of(),
        List.of(new Transaction.Output(filled(29, 0x02), Transaction.Value.ada(coin))),
        fee,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        mint);
  }

  /** A tx that TRANSFERS a native asset (no mint) — an output carrying a multi-asset bundle. */
  private Transaction transferTx(int id, long fee, long coin) {
    MultiAsset held =
        new MultiAsset(
            Map.of(new AssetId(filled(28, 0x0B), new byte[] {9}), BigInteger.valueOf(7)));
    return new Transaction(
        filled(32, id),
        List.of(),
        List.of(new Transaction.Output(filled(29, 0x03), new Transaction.Value(coin, held))),
        fee);
  }

  @Test
  void blockAggregatesFeesOutputsAndTxIds() {
    List<Transaction> txs =
        List.of(adaTx(0x10, 170_000L, 1_000_000L, 500_000L), mintTx(0x20, 200_000L, 2_000_000L));
    String json = ScanBlockApi.block(BLOCK_HASH, header(filled(32, 0xAA)), txs, OptionalLong.of(3));

    assertTrue(json.contains("\"hash\":\"" + "bb".repeat(32) + "\""), json);
    assertTrue(json.contains("\"previousBlockHash\":\"" + "aa".repeat(32) + "\""), json);
    assertTrue(json.contains("\"blockHeight\":42"), json);
    assertTrue(json.contains("\"slot\":1000"), json);
    assertTrue(json.contains("\"absSlot\":1000"), json);
    assertTrue(json.contains("\"epoch\":3"), json);
    assertTrue(json.contains("\"txCount\":2"), json);
    assertTrue(json.contains("\"assetTxCount\":1"), json); // only the mint tx
    assertTrue(json.contains("\"totalOutput\":3500000"), json); // 1.0M + 0.5M + 2.0M
    assertTrue(json.contains("\"totalFees\":370000"), json); // 170k + 200k
    assertTrue(json.contains("\"bodySize\":999"), json);
    assertTrue(json.contains("\"slotLeaderHash\":\"" + "11".repeat(28) + "\""), json);
    assertTrue(json.contains("\"slotLeader\":\"pool1"), json); // bech32 pool id
    assertTrue(json.contains("\"protocolVersion\":{\"major\":9,\"minor\":0}"), json);
    assertTrue(json.contains("\"vrfOutput\":\"" + "cc".repeat(32) + "\""), json);
    assertTrue(json.contains("\"operationalCert\":{\"sequenceNumber\":5,"), json);
    assertTrue(
        json.contains("\"transactions\":[\"" + "10".repeat(32) + "\",\"" + "20".repeat(32) + "\"]"),
        json);
  }

  @Test
  void stubbedHeaderCryptoAndTimestampAreNull() {
    String json =
        ScanBlockApi.block(BLOCK_HASH, header(filled(32, 0xAA)), List.of(), OptionalLong.of(1));
    assertTrue(json.contains("\"timestamp\":null"), json);
    assertTrue(json.contains("\"vrfVKey\":null"), json);
    assertTrue(json.contains("\"leaderVrf\":null"), json);
    assertTrue(json.contains("\"nonceVrf\":null"), json);
    // operationalCert carries the real counter but stubs the crypto fields.
    assertTrue(json.contains("\"hotVKey\":null"), json);
    assertTrue(json.contains("\"kesPeriod\":null"), json);
    assertTrue(json.contains("\"sigma\":null"), json);
  }

  @Test
  void assetTxCountCountsTransfersNotOnlyMints() {
    List<Transaction> txs =
        List.of(
            adaTx(0x10, 1L, 1_000_000L), // ada-only → not an asset tx
            transferTx(0x20, 1L, 2_000_000L), // transfer of a native asset (no mint) → counted
            mintTx(0x30, 1L, 3_000_000L)); // mint → counted
    String json = ScanBlockApi.block(BLOCK_HASH, header(filled(32, 0xAA)), txs, OptionalLong.of(1));
    assertTrue(json.contains("\"txCount\":3"), json);
    assertTrue(
        json.contains("\"assetTxCount\":2"), json); // the transfer + the mint, not the ada tx
  }

  @Test
  void absentEpochAndGenesisPrevHashRenderNull() {
    // Empty prev-hash (genesis successor) → null; empty epoch (no epoch map) → null.
    String json =
        ScanBlockApi.block(BLOCK_HASH, header(new byte[0]), List.of(), OptionalLong.empty());
    assertTrue(json.contains("\"previousBlockHash\":null"), json);
    assertTrue(json.contains("\"epoch\":null"), json);
    assertTrue(json.contains("\"txCount\":0"), json);
    assertTrue(json.contains("\"totalOutput\":0"), json);
  }
}
