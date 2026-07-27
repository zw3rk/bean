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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.ScriptEntry;
import com.zw3rk.bean.index.TxRecord;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SundaeSwap V3 full-index audit for non-swap pool-spend variant discovery. */
final class SundaeSwapV3PoolSpendAuditTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final SundaeSwapV3 DEF = new SundaeSwapV3();
  private static final byte[] POOL_ID =
      HEX.parseHex("865c2402b4b4fa28357c91ce0bd0ef409b49cb7a312be852675cf2d5");
  private static final byte[] SECOND_POOL_ID =
      HEX.parseHex("965c2402b4b4fa28357c91ce0bd0ef409b49cb7a312be852675cf2d5");
  private static final AssetId CHAIRMAN_MEOW =
      asset("eda69ce0f80d0f2ff78892b07fe648ec5bf5375afc1ed545278cb150", "43686169726d616e4d656f77");

  @Test
  void scansSpentPoolsForNonSwapOrderKindsRedeemersAndReplacementPoolContext() {
    byte[] depositRedeemer = constr(2, 0);
    Match oldDepositPool =
        poolMatch(1, POOL_ID, 200_000_000L, BigInteger.valueOf(100))
            .withSpend(new Match.Spend(point(20), txId(20), 0, depositRedeemer));
    Match newDepositPool = poolMatch(20, POOL_ID, 300_000_000L, BigInteger.valueOf(200));
    Match depositOrder =
        orderMatch(2, nonSwapOrderDatum(2))
            .withSpend(new Match.Spend(point(20), txId(20), 1, null));

    byte[] recordDatum = nonSwapOrderDatum(5);
    Match oldRecordPool =
        poolMatch(3, SECOND_POOL_ID, 400_000_000L, BigInteger.valueOf(300))
            .withSpend(new Match.Spend(point(30), txId(30), 0, null));
    Match recordOrder =
        orderMatchHash(4, recordDatum)
            .withSpend(new Match.Spend(point(30), txId(30), 1, null));
    FixedQueryIndex index =
        new FixedQueryIndex(
            Map.of(
                oldDepositPool.ref(), oldDepositPool,
                newDepositPool.ref(), newDepositPool,
                depositOrder.ref(), depositOrder,
                oldRecordPool.ref(), oldRecordPool,
                recordOrder.ref(), recordOrder),
            Map.of(HEX.formatHex(Blake2b.hash256(recordDatum)), recordDatum));

    SundaeSwapV3PoolSpendAudit.Summary summary =
        SundaeSwapV3PoolSpendAudit.scan(List.of(oldDepositPool, oldRecordPool), index);

    assertEquals(2, summary.poolNftMatches());
    assertEquals(2, summary.poolCandidates());
    assertEquals(2, summary.spentPoolCandidates());
    assertEquals(2, summary.decodedSpentPools());
    assertEquals(1, summary.poolSpendsWithRedeemer());
    assertEquals(1, summary.poolSpendsWithoutRedeemer());
    assertEquals(1, summary.poolRedeemerClasses().get("constr_2"));
    assertEquals(1, summary.afterPoolContexts());
    assertEquals(1, summary.missingAfterPoolContexts());
    assertEquals(1, summary.sameSignPositiveDeltas());
    assertEquals(2, summary.orderInputs());
    assertEquals(2, summary.nonSwapOrderInputs());
    assertEquals(1, summary.depositOrders());
    assertEquals(1, summary.recordOrders());
    assertEquals(1, summary.orderInputsHashResolved());
    assertTrue(SundaeSwapV3PoolSpendAudit.hasNonSwapOrder(summary));
    assertTrue(SundaeSwapV3PoolSpendAudit.hasOrderKind(summary, SundaeSwapV3.OrderKind.RECORD));
    assertTrue(SundaeSwapV3PoolSpendAudit.hasAfterPoolContext(summary));

    String json = summary.toJson();
    assertTrue(json.contains("\"pool_spends\""), json);
    assertTrue(json.contains("\"redeemer_classes\":{\"constr_2\":1}"), json);
    assertTrue(json.contains("\"non_swap\":2"), json);
    assertTrue(json.contains("\"record\":1"), json);
    assertTrue(json.contains("\"record_order_inputs\":[{"), json);
  }

  @Test
  void cliScansOffHeapIndexAndWritesEvidence(@TempDir Path dir) throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir);
    Path out = dir.resolve("reports").resolve("sundae-pool-spends.json");

    String stdout =
        captureOut(
            () ->
                SundaeSwapV3PoolSpendAuditMain.main(
                    new String[] {
                      "--off-heap-index=" + indexDir,
                      "--out=" + out,
                      "--require-non-swap-order",
                      "--require-order-kind=deposit",
                      "--require-after-pool-context"
                    }));

    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertEquals(stdout, artifact, "the archive file is the exact emitted JSON line");
    assertTrue(artifact.contains("\"pool_nft_matches\":2"), artifact);
    assertTrue(artifact.contains("\"spent_pool_candidates\":1"), artifact);
    assertTrue(artifact.contains("\"unspent_pool_candidates\":1"), artifact);
    assertTrue(artifact.contains("\"after_pool_contexts\":1"), artifact);
    assertTrue(artifact.contains("\"deposit\":1"), artifact);
    assertTrue(artifact.contains("\"non_swap\":1"), artifact);
  }

  @Test
  void cliRequireOrderKindFailsAfterWritingEvidenceWhenMissing(@TempDir Path dir) throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir);
    Path out = dir.resolve("reports").resolve("sundae-no-record.json");

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () ->
                captureOut(
                    () ->
                        SundaeSwapV3PoolSpendAuditMain.main(
                            new String[] {
                              "--off-heap-index=" + indexDir,
                              "--out=" + out,
                              "--require-order-kind=record"
                            })));

    assertTrue(ex.getMessage().contains("kind record"), ex.getMessage());
    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertTrue(artifact.contains("\"deposit\":1"), artifact);
    assertTrue(artifact.contains("\"record\":0"), artifact);
  }

  @Test
  void cliRejectsUnknownArguments() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> SundaeSwapV3PoolSpendAuditMain.main(new String[] {"--unknown=value"}));

    assertTrue(ex.getMessage().contains("unknown argument"), ex.getMessage());
  }

  private static void writeAuditFixtureIndex(Path indexDir) throws Exception {
    try (OffHeapIndex index = new OffHeapIndex(indexDir, 4096, 10)) {
      Transaction.Output oldPool = poolOutput(POOL_ID, 200_000_000L, BigInteger.valueOf(100));
      Transaction.Output order = orderOutput(nonSwapOrderDatum(2));
      Transaction create = Fixtures.tx(0x10, List.of(), List.of(oldPool, order));
      Transaction spend =
          new Transaction(
              txId(0x20),
              List.of(
                  new Transaction.Input(create.txId(), 0),
                  new Transaction.Input(create.txId(), 1)),
              List.of(poolOutput(POOL_ID, 300_000_000L, BigInteger.valueOf(200))),
              0L);

      index.apply(new IngestBlock(point(100), 1, List.of(Fixtures.btx(create))));
      index.apply(new IngestBlock(point(101), 2, List.of(Fixtures.btx(spend))));
      index.compact();
    }
  }

  private static Transaction.Output poolOutput(byte[] poolId, long coin, BigInteger assetBQuantity) {
    byte[] datum = poolDatum(poolId);
    return new Transaction.Output(
        scriptAddress(SundaeSwapV3.POOL_POLICY),
        new Transaction.Value(coin, poolValue(poolId, assetBQuantity)),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(null, datum));
  }

  private static Transaction.Output orderOutput(byte[] datum) {
    return new Transaction.Output(
        scriptAddress(SundaeSwapV3.orderCredentialHash()),
        Transaction.Value.ada(4_000_000L),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(null, datum));
  }

  private static Match poolMatch(int n, byte[] poolId, long coin, BigInteger assetBQuantity) {
    byte[] datum = poolDatum(poolId);
    return Match.created(
        new OutputRef(txId(n), 0),
        0,
        scriptAddress(SundaeSwapV3.POOL_POLICY),
        coin,
        KalxasFixtures.multiAsset(poolValue(poolId, assetBQuantity)),
        Match.DatumRef.ofInline(Blake2b.hash256(datum), datum),
        null,
        point(n));
  }

  private static Match orderMatch(int n, byte[] datum) {
    return Match.created(
        new OutputRef(txId(n), 0),
        0,
        scriptAddress(SundaeSwapV3.orderCredentialHash()),
        4_000_000L,
        KalxasFixtures.multiAsset(MultiAsset.EMPTY),
        Match.DatumRef.ofInline(Blake2b.hash256(datum), datum),
        null,
        point(n));
  }

  private static Match orderMatchHash(int n, byte[] datum) {
    return Match.created(
        new OutputRef(txId(n), 0),
        0,
        scriptAddress(SundaeSwapV3.orderCredentialHash()),
        4_000_000L,
        KalxasFixtures.multiAsset(MultiAsset.EMPTY),
        Match.DatumRef.ofHash(Blake2b.hash256(datum)),
        null,
        point(n));
  }

  private static MultiAsset poolValue(byte[] poolId, BigInteger assetBQuantity) {
    return new MultiAsset(
        Map.of(
            asset(SundaeSwapV3.POOL_POLICY, poolNftName(poolId)),
            BigInteger.ONE,
            CHAIRMAN_MEOW,
            assetBQuantity));
  }

  private static byte[] poolDatum(byte[] poolId) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(8).writeBytes(poolId).writeArrayHeader(2);
    writeAsset(w, Optional.empty());
    writeAsset(w, Optional.of(CHAIRMAN_MEOW));
    w.writeUInt(1).writeUInt(30).writeUInt(30).writeUInt(0).writeUInt(0).writeUInt(177_896_000L);
    return w.toByteArray();
  }

  private static byte[] nonSwapOrderDatum(long orderAlternative) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(6);
    writePoolIdent(w, Optional.of(POOL_ID));
    w.writeTag(121).writeArrayHeader(0);
    w.writeUInt(2_000_000L);
    w.writeTag(122).writeArrayHeader(0);
    writeConstr(w, orderAlternative, 0);
    w.writeUInt(0);
    return w.toByteArray();
  }

  private static byte[] constr(long alternative, long fields) {
    CborWriter w = new CborWriter();
    writeConstr(w, alternative, fields);
    return w.toByteArray();
  }

  private static void writePoolIdent(CborWriter w, Optional<byte[]> poolId) {
    if (poolId.isEmpty()) {
      w.writeTag(122).writeArrayHeader(0);
    } else {
      w.writeTag(121).writeArrayHeader(1).writeBytes(poolId.get());
    }
  }

  private static void writeConstr(CborWriter w, long alternative, long fields) {
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(fields);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(fields);
    }
  }

  private static void writeAsset(CborWriter w, Optional<AssetId> asset) {
    w.writeArrayHeader(2);
    if (asset.isEmpty()) {
      w.writeBytes(new byte[0]).writeBytes(new byte[0]);
    } else {
      w.writeBytes(asset.get().policyId()).writeBytes(asset.get().assetName());
    }
  }

  private static AssetId asset(String policyHex, String nameHex) {
    return asset(HEX.parseHex(policyHex), HEX.parseHex(nameHex));
  }

  private static AssetId asset(byte[] policy, byte[] name) {
    return new AssetId(policy, name);
  }

  private static byte[] poolNftName(byte[] poolId) {
    byte[] out = Arrays.copyOf(SundaeSwapV3.POOL_NFT_LABEL, SundaeSwapV3.POOL_NFT_NAME_BYTES);
    System.arraycopy(poolId, 0, out, SundaeSwapV3.POOL_NFT_LABEL.length, poolId.length);
    return out;
  }

  private static byte[] scriptAddress(byte[] paymentCredential) {
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    Arrays.fill(address, 29, address.length, (byte) 0x07);
    return address;
  }

  private static IndexPoint point(long n) {
    return Fixtures.point(n, (int) n);
  }

  private static byte[] txId(int n) {
    return Fixtures.txId(n);
  }

  private static String captureOut(ThrowingRunnable f) throws Exception {
    PrintStream old = System.out;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    try (PrintStream ps = new PrintStream(buf, true, StandardCharsets.UTF_8)) {
      System.setOut(ps);
      f.run();
    } finally {
      System.setOut(old);
    }
    return buf.toString(StandardCharsets.UTF_8);
  }

  private record FixedQueryIndex(Map<OutputRef, Match> matches, Map<String, byte[]> datums)
      implements QueryIndex {
    @Override
    public Optional<IndexPoint> tip() {
      return Optional.empty();
    }

    @Override
    public int matchCount() {
      return matches.size();
    }

    @Override
    public Optional<Match> getMatch(OutputRef ref) {
      return Optional.ofNullable(matches.get(ref));
    }

    @Override
    public List<Match> matchesByAddress(byte[] address) {
      return List.of();
    }

    @Override
    public List<Match> matchesByPaymentCredential(Credential cred) {
      return List.of();
    }

    @Override
    public List<Match> matchesByStakeCredential(Credential cred) {
      return List.of();
    }

    @Override
    public List<Match> matchesByAsset(com.zw3rk.bean.kalxas.model.AssetId asset) {
      return List.of();
    }

    @Override
    public List<Match> matchesByPolicy(byte[] policyId) {
      return matches.values().stream().filter(m -> DEF.poolIdOf(m.assets()).isPresent()).toList();
    }

    @Override
    public List<Match> createdBy(byte[] txId) {
      return matches.values().stream().filter(m -> m.ref().hasTxId(txId)).toList();
    }

    @Override
    public List<Match> spentBy(byte[] txId) {
      return matches.values().stream()
          .filter(m -> m.spentAt() != null && Arrays.equals(m.spentAt().spendingTxId(), txId))
          .toList();
    }

    @Override
    public Optional<byte[]> datum(byte[] hash) {
      return Optional.ofNullable(datums.get(HEX.formatHex(hash))).map(byte[]::clone);
    }

    @Override
    public Optional<ScriptEntry> script(byte[] hash) {
      return Optional.empty();
    }

    @Override
    public List<MetadataEntry> metadata(long slot) {
      return List.of();
    }

    @Override
    public Optional<TxRecord> tx(byte[] txId) {
      return Optional.empty();
    }

    @Override
    public BigInteger assetSupply(com.zw3rk.bean.kalxas.model.AssetId asset) {
      return BigInteger.ZERO;
    }

    @Override
    public OptionalLong assetFirstMintSlot(com.zw3rk.bean.kalxas.model.AssetId asset) {
      return OptionalLong.empty();
    }

    @Override
    public List<com.zw3rk.bean.kalxas.model.AssetId> mintedAssets() {
      return List.of();
    }

    @Override
    public List<Match> allMatches() {
      return List.copyOf(matches.values());
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
