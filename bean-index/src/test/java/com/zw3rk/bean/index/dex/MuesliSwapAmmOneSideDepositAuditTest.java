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
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** MuesliSwap AMM OneSideDeposit search audit over batch-order UTxOs. */
final class MuesliSwapAmmOneSideDepositAuditTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void countsBatchOrdersByStepAndSpendStatus() {
    Match deposit = batchOrderMatch(0, batchOrderDatumWithStep(0, 1));
    Match withdraw =
        batchOrderMatch(1, batchOrderDatumWithStep(1, 2))
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, null));
    Match oneSide = batchOrderMatch(2, batchOrderDatumWithStep(2, 2));
    Match malformed = batchOrderMatch(3, new byte[] {0x01, 0x02});
    Match wrongAddress =
        Match.created(
            new OutputRef(txId(4), 0),
            0,
            poolAddress(),
            4_000_000L,
            KalxasFixtures.multiAsset(MultiAsset.EMPTY),
            Match.DatumRef.ofInline(Fixtures.hash32(4), batchOrderDatumWithStep(2, 2)),
            null,
            Fixtures.point(4, 4));

    MuesliSwapAmmOneSideDepositAudit.Summary summary =
        MuesliSwapAmmOneSideDepositAudit.scan(
            List.of(deposit, withdraw, oneSide, malformed, wrongAddress));

    assertEquals(5, summary.credentialMatches());
    assertEquals(1, summary.wrongAddress());
    assertEquals(4, summary.batchOrderCandidates());
    assertEquals(3, summary.unspentBatchOrders());
    assertEquals(1, summary.spentBatchOrders());
    assertEquals(1, summary.malformedBatchOrders());
    assertEquals(1, summary.deposits());
    assertEquals(1, summary.withdraws());
    assertEquals(1, summary.oneSideDeposits());
    assertEquals(1, summary.unspentOneSideDeposits());
    assertEquals(0, summary.spentOneSideDeposits());

    String json = summary.toJson();
    assertTrue(json.contains("\"status\":\"complete\""), json);
    assertTrue(summary.toJson("running").contains("\"status\":\"running\""), json);
    assertTrue(json.contains("\"dex\":\"MUESLISWAP_AMM\""), json);
    assertTrue(json.contains("\"one_side_deposit\":1"), json);
    assertTrue(json.contains("\"malformed_batch_orders\":1"), json);
    assertTrue(json.contains("\"examples\""), json);
    assertTrue(json.contains("\"ref\":\"0@" + HEX.formatHex(txId(2)) + "\""), json);
    assertTrue(json.contains("\"step_class\":\"one_side_deposit\""), json);
    assertTrue(json.contains("\"datum_hash\":\"" + HEX.formatHex(Fixtures.hash32(2)) + "\""), json);
    assertTrue(json.contains("\"wrong_addresses\":[{"), json);
  }

  @Test
  void examplesAreBoundedAndIncludeSpentRedeemerLocators() {
    byte[] redeemer = constrRedeemer(3);
    List<Match> matches = new ArrayList<>();
    matches.add(
        batchOrderMatch(10, batchOrderDatumWithStep(2, 2))
            .withSpend(new Match.Spend(Fixtures.point(30, 0x30), txId(77), 1, redeemer)));
    for (int i = 0; i < 5; i++) {
      matches.add(batchOrderMatch(20 + i, batchOrderDatumWithStep(2, 2)));
    }

    MuesliSwapAmmOneSideDepositAudit.Summary summary =
        MuesliSwapAmmOneSideDepositAudit.scan(matches);

    assertEquals(6, summary.oneSideDeposits());
    String json = summary.toJson();
    assertEquals(5, occurrences(examplesArray(json, "batch_orders"), "\"ref\""));
    assertEquals(5, occurrences(examplesArray(json, "one_side_deposits"), "\"ref\""));
    assertEquals(1, occurrences(examplesArray(json, "spent_one_side_deposits"), "\"ref\""));

    String spentOneSide = examplesArray(json, "spent_one_side_deposits");
    assertTrue(spentOneSide.contains("\"ref\":\"0@" + HEX.formatHex(txId(10)) + "\""), json);
    assertTrue(spentOneSide.contains("\"datum\":\"inline\""), json);
    assertTrue(
        spentOneSide.contains("\"datum_hash\":\"" + HEX.formatHex(Fixtures.hash32(10)) + "\""),
        json);
    assertTrue(spentOneSide.contains("\"step_class\":\"one_side_deposit\""), json);
    assertTrue(
        spentOneSide.contains("\"spending_tx_id\":\"" + HEX.formatHex(txId(77)) + "\""), json);
    assertTrue(spentOneSide.contains("\"spend_slot\":30"), json);
    assertTrue(spentOneSide.contains("\"spend_input_index\":1"), json);
    assertTrue(spentOneSide.contains("\"redeemer\":\"present\""), json);
    assertTrue(
        spentOneSide.contains(
            "\"redeemer_hash\":\"" + HEX.formatHex(Blake2b.hash256(redeemer)) + "\""),
        json);
    assertTrue(spentOneSide.contains("\"redeemer_class\":\"constr_3\""), json);
  }

  @Test
  void cliScansOffHeapIndexAndWritesAuditArtifact(@TempDir Path dir) throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir, true);
    Path out = dir.resolve("reports").resolve("muesli-oneside.json");

    String stdout =
        captureOut(
            () ->
                MuesliSwapAmmOneSideDepositAuditMain.main(
                    new String[] {
                      "--off-heap-index=" + indexDir, "--out=" + out, "--progress-every=1"
                    }));

    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertEquals(stdout, artifact, "the archive file is the exact emitted JSON line");
    assertTrue(artifact.contains("\"credential_matches\":3"), artifact);
    assertTrue(artifact.contains("\"unspent_batch_orders\":2"), artifact);
    assertTrue(artifact.contains("\"spent_batch_orders\":1"), artifact);
    assertTrue(artifact.contains("\"deposit\":1"), artifact);
    assertTrue(artifact.contains("\"one_side_deposit\":1"), artifact);
    assertTrue(artifact.contains("\"malformed_batch_orders\":1"), artifact);
    assertTrue(artifact.contains("\"examples\""), artifact);
    assertTrue(artifact.contains("\"batch_orders\":[{"), artifact);
    assertTrue(artifact.contains("\"unspent_one_side_deposits\":[{"), artifact);
    assertTrue(artifact.contains("\"datum_hash\""), artifact);
  }

  @Test
  void cliRequireOneSideDepositFailsAfterWritingEvidenceWhenNoneFound(@TempDir Path dir)
      throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir, false);
    Path out = dir.resolve("reports").resolve("muesli-no-oneside.json");

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () ->
                captureOut(
                    () ->
                        MuesliSwapAmmOneSideDepositAuditMain.main(
                            new String[] {
                              "--off-heap-index=" + indexDir,
                              "--out=" + out,
                              "--require-one-side-deposit"
                            })));

    assertTrue(ex.getMessage().contains("no MuesliSwap AMM OneSideDeposit"), ex.getMessage());
    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertTrue(artifact.contains("\"one_side_deposit\":0"), artifact);
    assertTrue(artifact.contains("\"deposit\":1"), artifact);
  }

  @Test
  void cliRejectsUnknownArguments() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> MuesliSwapAmmOneSideDepositAuditMain.main(new String[] {"--unknown=value"}));

    assertTrue(ex.getMessage().contains("unknown argument"), ex.getMessage());
  }

  private static void writeAuditFixtureIndex(Path indexDir, boolean includeOneSide)
      throws Exception {
    try (OffHeapIndex index = new OffHeapIndex(indexDir, 4096, 10)) {
      Transaction tx1 =
          Fixtures.tx(
              0x10,
              List.of(),
              List.of(
                  batchOrderOutput(batchOrderDatumWithStep(0, 1)),
                  includeOneSide
                      ? batchOrderOutput(batchOrderDatumWithStep(2, 2))
                      : batchOrderOutput(new byte[] {0x01, 0x02}),
                  batchOrderOutput(new byte[] {0x01, 0x02})));
      Transaction tx2 =
          new Transaction(txId(0x20), List.of(new Transaction.Input(tx1.txId(), 0)), List.of(), 0L);
      index.apply(new IngestBlock(Fixtures.point(100, 0x10), 1, List.of(Fixtures.btx(tx1))));
      index.apply(new IngestBlock(Fixtures.point(101, 0x20), 2, List.of(Fixtures.btx(tx2))));
      index.compact();
    }
  }

  private static Transaction.Output batchOrderOutput(byte[] datum) {
    return new Transaction.Output(
        batchOrderAddress(),
        new Transaction.Value(4_000_000L, MultiAsset.EMPTY),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(null, datum));
  }

  private static Match batchOrderMatch(int n, byte[] datum) {
    return Match.created(
        new OutputRef(txId(n), 0),
        0,
        batchOrderAddress(),
        4_000_000L,
        KalxasFixtures.multiAsset(MultiAsset.EMPTY),
        Match.DatumRef.ofInline(Fixtures.hash32(n), datum),
        null,
        Fixtures.point(n, n));
  }

  private static byte[] batchOrderDatumWithStep(long stepAlternative, long stepFields) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 8);
    w.writeUInt(0);
    w.writeUInt(0);
    w.writeUInt(0);
    writeConstr(w, stepAlternative, stepFields);
    for (int i = 0; i < stepFields; i++) {
      w.writeUInt(i + 1L);
    }
    w.writeUInt(0);
    w.writeUInt(0);
    w.writeUInt(0);
    w.writeUInt(0);
    return w.toByteArray();
  }

  private static byte[] constrRedeemer(long alternative) {
    CborWriter w = new CborWriter();
    writeConstr(w, alternative, 0);
    return w.toByteArray();
  }

  private static void writeConstr(CborWriter w, long alternative, long fields) {
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(fields);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(fields);
    }
  }

  private static byte[] poolAddress() {
    return scriptAddress(HEX.parseHex(MuesliSwapAmm.POOL_CRED_HEX));
  }

  private static byte[] batchOrderAddress() {
    return scriptAddress(HEX.parseHex(MuesliSwapAmm.BATCH_ORDER_CRED_HEX));
  }

  private static byte[] scriptAddress(byte[] paymentCredential) {
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    for (int i = 29; i < address.length; i++) {
      address[i] = 0x07;
    }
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
