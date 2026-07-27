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
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.dex.SundaeSwapV3.PoolDecodeStatus;
import com.zw3rk.bean.ledger.conway.AssetId;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SundaeSwap V3 registration-gate audit over unspent pool-policy UTxOs. */
final class SundaeSwapV3PoolAuditTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] POOL_ID =
      HEX.parseHex("865c2402b4b4fa28357c91ce0bd0ef409b49cb7a312be852675cf2d5");
  private static final AssetId POOL_NFT =
      asset(SundaeSwapV3.POOL_POLICY, poolNftName(SundaeSwapV3.POOL_NFT_LABEL, POOL_ID));
  private static final AssetId CHAIRMAN_MEOW =
      asset("eda69ce0f80d0f2ff78892b07fe648ec5bf5375afc1ed545278cb150", "43686169726d616e4d656f77");
  private static final AssetId REFERENCE_TOKEN =
      asset(SundaeSwapV3.POOL_POLICY, poolNftName(HEX.parseHex("000643b0"), POOL_ID));

  @Test
  void countsUnspentPoolCandidatesByDecoderStatus() {
    Match decoded = poolMatch(0, datum(30, 30), scriptAddress(SundaeSwapV3.POOL_POLICY));
    Match asymmetric = poolMatch(1, datum(30, 31), scriptAddress(SundaeSwapV3.POOL_POLICY));
    Match missingDatum = poolMatch(2, null, scriptAddress(SundaeSwapV3.POOL_POLICY));
    Match wrongAddress =
        poolMatch(3, datum(30, 30), scriptAddress(mutated(SundaeSwapV3.POOL_POLICY)));
    Match nonPoolPolicyMatch = referenceTokenMatch(4);
    Match spentHistoricalPool =
        poolMatch(5, datum(30, 31), scriptAddress(SundaeSwapV3.POOL_POLICY))
            .withSpend(new Match.Spend(point(10), txId(99), 0, null));

    SundaeSwapV3PoolAudit.Summary summary =
        SundaeSwapV3PoolAudit.scan(
            List.of(
                decoded,
                asymmetric,
                missingDatum,
                wrongAddress,
                nonPoolPolicyMatch,
                spentHistoricalPool));

    assertEquals(6, summary.policyMatches());
    assertEquals(5, summary.unspentPolicyMatches(), "spent pool outputs are historical, not live");
    assertEquals(4, summary.poolCandidates(), "reference tokens are not pool candidates");
    assertEquals(2, summary.decoded());
    assertEquals(1, summary.asymmetricFees());
    assertEquals(2, summary.count(PoolDecodeStatus.DECODED));
    assertEquals(0, summary.count(PoolDecodeStatus.ASYMMETRIC_FEES));
    assertEquals(1, summary.count(PoolDecodeStatus.MISSING_INLINE_DATUM));
    assertEquals(1, summary.count(PoolDecodeStatus.WRONG_POOL_ADDRESS));
    assertEquals(0, summary.count(PoolDecodeStatus.NOT_POOL_CANDIDATE));
  }

  @Test
  void reportJsonIncludesDirectionalFeeCountsWithoutFailureAdvice() {
    SundaeSwapV3PoolAudit.Summary summary =
        SundaeSwapV3PoolAudit.scan(
            List.of(
                poolMatch(0, datum(30, 30), scriptAddress(SundaeSwapV3.POOL_POLICY)),
                poolMatch(1, datum(30, 31), scriptAddress(SundaeSwapV3.POOL_POLICY))));

    String json = summary.toJson();

    assertTrue(json.contains("\"dex\":\"SUNDAESWAP_V3\""));
    assertTrue(json.contains("\"pool_policy\":\"" + SundaeSwapV3.POOL_CRED_HEX + "\""));
    assertTrue(json.contains("\"pool_candidates\":2"));
    assertTrue(json.contains("\"decoded\":2"));
    assertTrue(json.contains("\"asymmetric_fees\":1"));
    assertTrue(json.contains("\"statuses\":{\"decoded\":2}"));
    assertTrue(SundaeSwapV3PoolAudit.failureAdvice(summary).isEmpty());
  }

  @Test
  void directionalFeeDecoderBehaviorDecodesAsymmetricFees() {
    SundaeSwapV3 def = new SundaeSwapV3();

    PoolState state =
        def.decodePool(
                poolValue(),
                738_123_299L,
                datum(30, 31),
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                1,
                1,
                "tx")
            .orElseThrow();
    assertTrue(state.hasDirectionalFees());
    assertEquals(30, state.bidFeeNumerator());
    assertEquals(31, state.askFeeNumerator());
    assertEquals(
        PoolDecodeStatus.DECODED,
        def.diagnosePool(
                poolValue(), 738_123_299L, datum(30, 31), scriptAddress(SundaeSwapV3.POOL_POLICY))
            .status());
  }

  @Test
  void cliScansOffHeapIndexAndWritesAuditArtifact(@TempDir Path dir) throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir);
    Path out = dir.resolve("reports").resolve("sundae-v3-pool-audit.json");

    String stdout =
        captureOut(
            () ->
                SundaeSwapV3PoolAuditMain.main(
                    new String[] {"--off-heap-index=" + indexDir, "--out=" + out}));

    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertEquals(stdout, artifact, "the archive file is the exact emitted JSON line");
    assertTrue(artifact.contains("\"pool_candidates\":2"), artifact);
    assertTrue(artifact.contains("\"decoded\":2"), artifact);
    assertTrue(artifact.contains("\"asymmetric_fees\":1"), artifact);
  }

  @Test
  void cliDirectionalFeeGateWritesArtifactWithoutFailingRepresentableRows(@TempDir Path dir)
      throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir);
    Path out = dir.resolve("audit").resolve("directional-fees.json");

    SundaeSwapV3PoolAuditMain.main(
        new String[] {"--off-heap-index=" + indexDir, "--out=" + out, "--fail-on-asymmetric-fees"});

    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertTrue(artifact.contains("\"asymmetric_fees\":1"), artifact);
    assertTrue(artifact.contains("\"decoded\":2"), artifact);
  }

  @Test
  void cliRejectsUnknownValuedArguments() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> SundaeSwapV3PoolAuditMain.main(new String[] {"--unknown=value"}));

    assertTrue(ex.getMessage().contains("unknown argument"), ex.getMessage());
  }

  private static void writeAuditFixtureIndex(Path indexDir) throws Exception {
    try (OffHeapIndex index = new OffHeapIndex(indexDir, 4096, 10)) {
      Transaction.Output decoded =
          poolOutput(datum(30, 30), scriptAddress(SundaeSwapV3.POOL_POLICY));
      Transaction.Output asymmetric =
          poolOutput(datum(30, 31), scriptAddress(SundaeSwapV3.POOL_POLICY));
      index.apply(
          new IngestBlock(
              point(100),
              1,
              List.of(Fixtures.btx(Fixtures.tx(0x10, List.of(), List.of(decoded, asymmetric))))));
      index.compact();
    }
  }

  private static Transaction.Output poolOutput(byte[] datum, byte[] address) {
    return new Transaction.Output(
        address,
        new Transaction.Value(738_123_299L, poolValue()),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(null, datum));
  }

  private static Match poolMatch(int n, byte[] datum, byte[] address) {
    Match.DatumRef datumRef =
        datum == null ? Match.DatumRef.NONE : Match.DatumRef.ofInline(new byte[32], datum);
    return Match.created(
        new OutputRef(txId(n), 0),
        0,
        address,
        738_123_299L,
        KalxasFixtures.multiAsset(poolValue()),
        datumRef,
        null,
        point(n));
  }

  private static Match referenceTokenMatch(int n) {
    return Match.created(
        new OutputRef(txId(n), 0),
        0,
        scriptAddress(SundaeSwapV3.POOL_POLICY),
        2_000_000L,
        KalxasFixtures.multiAsset(
            new MultiAsset(Map.of(REFERENCE_TOKEN, BigInteger.ONE))),
        Match.DatumRef.NONE,
        null,
        point(n));
  }

  private static MultiAsset poolValue() {
    return new MultiAsset(
        Map.of(POOL_NFT, BigInteger.ONE, CHAIRMAN_MEOW, BigInteger.valueOf(14_597_756L)));
  }

  private static byte[] datum(long bidFee, long askFee) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(8).writeBytes(POOL_ID).writeArrayHeader(2);
    writeAsset(w, Optional.empty());
    writeAsset(w, Optional.of(CHAIRMAN_MEOW));
    w.writeUInt(1)
        .writeUInt(bidFee)
        .writeUInt(askFee)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(177_896_000L);
    return w.toByteArray();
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

  private static byte[] poolNftName(byte[] label, byte[] poolId) {
    byte[] out = Arrays.copyOf(label, label.length + poolId.length);
    System.arraycopy(poolId, 0, out, label.length, poolId.length);
    return out;
  }

  private static byte[] scriptAddress(byte[] paymentCredential) {
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    Arrays.fill(address, 29, address.length, (byte) 0x07);
    return address;
  }

  private static byte[] mutated(byte[] bytes) {
    byte[] out = bytes.clone();
    out[0] ^= 1;
    return out;
  }

  private static IndexPoint point(int n) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) n);
    return new IndexPoint(n, hash);
  }

  private static byte[] txId(int n) {
    byte[] tx = new byte[32];
    Arrays.fill(tx, (byte) n);
    return tx;
  }

  private static String captureOut(ThrowingRunnable action) throws Exception {
    PrintStream previous = System.out;
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (PrintStream capture = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      System.setOut(capture);
      try {
        action.run();
      } finally {
        System.setOut(previous);
      }
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
