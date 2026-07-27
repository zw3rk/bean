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
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.WitnessSet.Redeemer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Splash/Spectrum local consumed-order audit over settings-pinned operation credentials. */
final class SplashSpectrumConsumedOrderAuditTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void countsOperationOrdersRedeemersAndBoundsExamples() {
    byte[] redeemer = constrRedeemer(2);
    Match spentSpot =
        operationMatch(
                0,
                SplashSpectrumConsumedOrderAudit.SPOT_ORDER_CRED_HEX,
                Match.DatumRef.ofInline(Fixtures.hash32(0), new byte[] {0x01}),
                MultiAsset.EMPTY)
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, redeemer));
    Match hashOnlySpot =
        operationMatch(
            1,
            SplashSpectrumConsumedOrderAudit.SPOT_ORDER_V2_CRED_HEX,
            Match.DatumRef.ofHash(Fixtures.hash32(1)),
            Fixtures.oneAsset(Fixtures.asset(0xA1, "MIN"), 3));
    Match swap =
        operationMatch(
                2,
                SplashSpectrumConsumedOrderAudit.SWAP_DEFAULT_CRED_HEX,
                Match.DatumRef.NONE,
                MultiAsset.EMPTY)
            .withSpend(new Match.Spend(Fixtures.point(21, 0x21), txId(100), 1, null));
    Match wrongAddress =
        Match.created(
            new OutputRef(txId(3), 0),
            0,
            scriptAddress(Fixtures.hash28(0x44)),
            2_000_000L,
            KalxasFixtures.multiAsset(MultiAsset.EMPTY),
            Match.DatumRef.NONE,
            null,
            Fixtures.point(3, 3));

    SplashSpectrumConsumedOrderAudit.Summary summary =
        SplashSpectrumConsumedOrderAudit.scan(List.of(spentSpot, hashOnlySpot, swap, wrongAddress));

    assertEquals(4, summary.credentialMatches());
    assertEquals(1, summary.wrongAddress());
    assertEquals(3, summary.operationCandidates());
    assertEquals(2, summary.orderCandidates());
    assertEquals(1, summary.nonOrderOperationCandidates());
    assertEquals(1, summary.spentOrderRefs());
    assertEquals(1, summary.unspentOrderRefs());
    assertEquals(2, summary.spentOperationRefs());
    assertEquals(1, summary.unspentOperationRefs());
    assertEquals(1, summary.datumNone());
    assertEquals(1, summary.datumHash());
    assertEquals(1, summary.datumInline());
    assertEquals(1, summary.nativeAssetOrderRefs());
    assertEquals(1, summary.spentWithRedeemer());
    assertEquals(1, summary.spentWithoutRedeemer());
    assertEquals(2, summary.consumedTransactions());
    assertTrue(SplashSpectrumConsumedOrderAudit.hasSpentOrder(summary));
    assertTrue(SplashSpectrumConsumedOrderAudit.hasConsumedTransaction(summary));

    String json = summary.toJson();
    assertTrue(json.contains("\"status\":\"complete\""), json);
    assertTrue(summary.toJson("running").contains("\"status\":\"running\""), json);
    assertTrue(json.contains("\"dex_group\":\"SPLASH_SPECTRUM\""), json);
    assertTrue(json.contains("\"public_coverage_claim\":false"), json);
    assertTrue(json.contains("\"candidate_order_refs\":2"), json);
    assertTrue(json.contains("\"spent_order_refs\":1"), json);
    assertTrue(json.contains("\"swapDefault\":1"), json);
    assertTrue(json.contains("\"constr_2\":1"), json);
    assertTrue(
        json.contains("\"redeemer_hash\":\"" + HEX.formatHex(Blake2b.hash256(redeemer)) + "\""),
        json);
    assertTrue(json.contains("\"redeemer_class\":\"constr_2\""), json);
    assertTrue(json.contains("\"wrong_addresses\":[{\"ref\":\"" + wrongAddress.ref() + "\""), json);
  }

  @Test
  void candidateOrderExamplesAreBounded() {
    Match first = orderMatch(0);
    Match second = orderMatch(1);
    Match third = orderMatch(2);
    Match fourth = orderMatch(3);
    Match fifth = orderMatch(4);
    Match sixth = orderMatch(5);

    SplashSpectrumConsumedOrderAudit.Summary summary =
        SplashSpectrumConsumedOrderAudit.scan(List.of(first, second, third, fourth, fifth, sixth));

    assertEquals(6, summary.orderCandidates());
    String json = summary.toJson();
    String candidateOrders = examplesArray(json, "candidate_order_refs");
    assertEquals(5, occurrences(candidateOrders, "\"ref\""));
    assertTrue(candidateOrders.contains(first.ref().toString()), json);
    assertTrue(candidateOrders.contains(fifth.ref().toString()), json);
    assertTrue(!candidateOrders.contains(sixth.ref().toString()), json);
  }

  @Test
  void cliScansOffHeapIndexAndWritesPoolContextArtifact(@TempDir Path dir) throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir, true);
    Path out = dir.resolve("reports").resolve("splash-spectrum-consumed-orders.json");

    String stdout =
        captureOut(
            () ->
                SplashSpectrumConsumedOrderAuditMain.main(
                    new String[] {
                      "--off-heap-index=" + indexDir,
                      "--out=" + out,
                      "--progress-every=1",
                      "--require-spent-order",
                      "--require-consumed-tx",
                      "--require-before-pool-context",
                      "--require-after-pool-context"
                    }));

    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertEquals(stdout, artifact, "the archive file is the exact emitted JSON line");
    assertTrue(artifact.contains("\"status\":\"complete\""), artifact);
    assertTrue(artifact.contains("\"credential_matches\":2"), artifact);
    assertTrue(artifact.contains("\"candidate_order_refs\":1"), artifact);
    assertTrue(artifact.contains("\"spent_order_refs\":1"), artifact);
    assertTrue(artifact.contains("\"operation_candidates\":2"), artifact);
    assertTrue(artifact.contains("\"spent_operation_refs\":1"), artifact);
    assertTrue(artifact.contains("\"count\":1"), artifact);
    assertTrue(artifact.contains("\"tx_records\":1"), artifact);
    assertTrue(artifact.contains("\"before\":1"), artifact);
    assertTrue(artifact.contains("\"after\":1"), artifact);
    assertTrue(artifact.contains("\"requirements_satisfied\":true"), artifact);
    assertTrue(
        artifact.contains("\"consumed_txs_with_before_and_after_pool_context\":1"), artifact);
    assertTrue(artifact.contains("\"requirements_satisfied_tx_id\":\""), artifact);
    assertTrue(artifact.contains("\"before_pool_contexts\":[{"), artifact);
    assertTrue(artifact.contains("\"after_pool_contexts\":[{"), artifact);
    assertTrue(artifact.contains("\"family\":\"cfmm:v5\""), artifact);
    assertTrue(artifact.contains("\"dex\":\"SPLASH_CURRENT_CFMM\""), artifact);
    assertTrue(artifact.contains("\"redeemer_class\":\"constr_1\""), artifact);
  }

  @Test
  void cliCanStopAfterPositiveEvidenceRequirements(@TempDir Path dir) throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir, true);
    Path out = dir.resolve("reports").resolve("splash-spectrum-bounded.json");

    captureOut(
        () ->
            SplashSpectrumConsumedOrderAuditMain.main(
                new String[] {
                  "--off-heap-index=" + indexDir,
                  "--out=" + out,
                  "--stop-after-requirements",
                  "--require-spent-order",
                  "--require-consumed-tx",
                  "--require-before-pool-context",
                  "--require-after-pool-context"
                }));

    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertTrue(artifact.contains("\"complete\":false"), artifact);
    assertTrue(artifact.contains("\"stop_reason\":\"requirements_satisfied\""), artifact);
    assertTrue(artifact.contains("\"stop_after_requirements\":true"), artifact);
    assertTrue(artifact.contains("\"credential_matches\":1"), artifact);
    assertTrue(artifact.contains("\"before\":1"), artifact);
    assertTrue(artifact.contains("\"after\":1"), artifact);
    assertTrue(artifact.contains("\"requirements_satisfied\":true"), artifact);
    assertTrue(
        artifact.contains("\"consumed_txs_with_before_and_after_pool_context\":1"), artifact);
  }

  @Test
  void cliRequiresBeforeAndAfterPoolContextOnSameConsumedTransaction(@TempDir Path dir)
      throws Exception {
    Path indexDir = dir.resolve("index");
    writeDisjointPoolContextIndex(indexDir);
    Path out = dir.resolve("reports").resolve("splash-spectrum-disjoint.json");

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () ->
                captureOut(
                    () ->
                        SplashSpectrumConsumedOrderAuditMain.main(
                            new String[] {
                              "--off-heap-index=" + indexDir,
                              "--out=" + out,
                              "--require-spent-order",
                              "--require-consumed-tx",
                              "--require-before-pool-context",
                              "--require-after-pool-context"
                            })));

    assertTrue(ex.getMessage().contains("both before and after pool context"), ex.getMessage());
    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertTrue(artifact.contains("\"requirements_satisfied\":false"), artifact);
    assertTrue(artifact.contains("\"before\":1"), artifact);
    assertTrue(artifact.contains("\"after\":1"), artifact);
    assertTrue(
        artifact.contains("\"consumed_txs_with_before_and_after_pool_context\":0"), artifact);
  }

  @Test
  void cliRequireSpentOrderFailsAfterWritingEvidenceWhenNoneFound(@TempDir Path dir)
      throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir, false);
    Path out = dir.resolve("reports").resolve("splash-spectrum-open-orders.json");

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () ->
                captureOut(
                    () ->
                        SplashSpectrumConsumedOrderAuditMain.main(
                            new String[] {
                              "--off-heap-index=" + indexDir,
                              "--out=" + out,
                              "--require-spent-order"
                            })));

    assertTrue(ex.getMessage().contains("no Splash/Spectrum spent order"), ex.getMessage());
    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertTrue(artifact.contains("\"spent_order_refs\":0"), artifact);
    assertTrue(artifact.contains("\"candidate_order_refs\":1"), artifact);
    assertTrue(artifact.contains("\"spent_order_refs\":[]"), artifact);
  }

  @Test
  void cliRejectsUnknownArguments() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> SplashSpectrumConsumedOrderAuditMain.main(new String[] {"--unknown=value"}));

    assertTrue(ex.getMessage().contains("unknown argument"), ex.getMessage());
  }

  private static void writeAuditFixtureIndex(Path indexDir, boolean includeSpend) throws Exception {
    try (OffHeapIndex index = new OffHeapIndex(indexDir, 4096, 10)) {
      Transaction tx1 =
          Fixtures.tx(
              0x10,
              List.of(),
              List.of(
                  operationOutput(SplashSpectrumConsumedOrderAudit.SPOT_ORDER_CRED_HEX),
                  operationOutput(SplashSpectrumConsumedOrderAudit.SWAP_DEFAULT_CRED_HEX),
                  poolOutput(1_000_000L, BigInteger.valueOf(100))));
      index.apply(new IngestBlock(Fixtures.point(100, 0x10), 1, List.of(Fixtures.btx(tx1))));
      if (includeSpend) {
        Transaction tx2 =
            Fixtures.tx(
                0x20,
                List.of(new Transaction.Input(tx1.txId(), 0), new Transaction.Input(tx1.txId(), 2)),
                List.of(poolOutput(900_000L, BigInteger.valueOf(120))));
        index.apply(
            new IngestBlock(
                Fixtures.point(101, 0x20),
                2,
                List.of(Fixtures.btx(tx2, withSpendRedeemer(0, constrRedeemer(1)), null, true))));
      }
      index.compact();
    }
  }

  private static void writeDisjointPoolContextIndex(Path indexDir) throws Exception {
    try (OffHeapIndex index = new OffHeapIndex(indexDir, 4096, 10)) {
      Transaction tx1 =
          Fixtures.tx(
              0x40,
              List.of(),
              List.of(
                  operationOutput(SplashSpectrumConsumedOrderAudit.SPOT_ORDER_CRED_HEX),
                  operationOutput(SplashSpectrumConsumedOrderAudit.SPOT_ORDER_V2_CRED_HEX),
                  poolOutput(1_000_000L, BigInteger.valueOf(100))));
      index.apply(new IngestBlock(Fixtures.point(200, 0x40), 10, List.of(Fixtures.btx(tx1))));

      Transaction beforeOnlyTx =
          Fixtures.tx(
              0x41,
              List.of(new Transaction.Input(tx1.txId(), 0), new Transaction.Input(tx1.txId(), 2)),
              List.of(nonPoolOutput()));
      index.apply(
          new IngestBlock(
              Fixtures.point(201, 0x41),
              11,
              List.of(
                  Fixtures.btx(
                      beforeOnlyTx, withSpendRedeemer(0, constrRedeemer(1)), null, true))));

      Transaction afterOnlyTx =
          Fixtures.tx(
              0x42,
              List.of(new Transaction.Input(tx1.txId(), 1)),
              List.of(poolOutput(900_000L, BigInteger.valueOf(120))));
      index.apply(
          new IngestBlock(
              Fixtures.point(202, 0x42),
              12,
              List.of(
                  Fixtures.btx(afterOnlyTx, withSpendRedeemer(0, constrRedeemer(1)), null, true))));
      index.compact();
    }
  }

  private static WitnessSet withSpendRedeemer(int index, byte[] redeemer) {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(new Redeemer(Redeemer.Tag.SPEND, index, new byte[0], redeemer, 0L, 0L)));
  }

  private static Transaction.Output operationOutput(String credentialHex) {
    return new Transaction.Output(
        scriptAddress(HEX.parseHex(credentialHex)),
        Transaction.Value.ada(2_000_000L),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(Fixtures.hash32(0x22), null));
  }

  private static Transaction.Output poolOutput(long coin, BigInteger reserveQuantity) {
    Map<AssetId, BigInteger> assets = new LinkedHashMap<>();
    assets.put(Fixtures.asset(0xB1, "POOLNFT"), BigInteger.ONE);
    assets.put(Fixtures.asset(0xB2, "TOKEN"), reserveQuantity);
    return new Transaction.Output(
        scriptAddress(HEX.parseHex(SplashCurrentCfmm.CFMM_V5_POOL_CRED_HEX)),
        new Transaction.Value(coin, new MultiAsset(assets)),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(Fixtures.hash32(0x33), null));
  }

  private static Transaction.Output nonPoolOutput() {
    return new Transaction.Output(
        scriptAddress(Fixtures.hash28(0x55)), Transaction.Value.ada(2_000_000L), 0, 0, null, null);
  }

  private static Match orderMatch(int n) {
    return operationMatch(
        n,
        SplashSpectrumConsumedOrderAudit.SPOT_ORDER_CRED_HEX,
        Match.DatumRef.NONE,
        MultiAsset.EMPTY);
  }

  private static Match operationMatch(
      int n, String credentialHex, Match.DatumRef datum, MultiAsset assets) {
    return Match.created(
        new OutputRef(txId(n), 0),
        0,
        scriptAddress(HEX.parseHex(credentialHex)),
        2_000_000L,
        KalxasFixtures.multiAsset(assets),
        datum,
        null,
        Fixtures.point(n, n));
  }

  private static byte[] constrRedeemer(long alternative) {
    CborWriter w = new CborWriter();
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(0);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(0);
    }
    return w.toByteArray();
  }

  private static byte[] scriptAddress(byte[] paymentCredential) {
    byte[] address = new byte[29];
    address[0] = 0x71;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    return address;
  }

  private static byte[] txId(int seed) {
    return Fixtures.txId(seed);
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

  private static String examplesArray(String json, String name) {
    String marker = "\"" + name + "\":[";
    int start = json.indexOf(marker);
    assertTrue(start >= 0, json);
    int arrayStart = start + marker.length() - 1;
    int depth = 0;
    for (int i = arrayStart; i < json.length(); i++) {
      char c = json.charAt(i);
      if (c == '[') {
        depth++;
      } else if (c == ']') {
        depth--;
        if (depth == 0) {
          return json.substring(arrayStart, i + 1);
        }
      }
    }
    throw new AssertionError("array not closed for " + name + ": " + json);
  }

  private static int occurrences(String text, String needle) {
    int count = 0;
    int at = 0;
    while ((at = text.indexOf(needle, at)) >= 0) {
      count++;
      at += needle.length();
    }
    return count;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
