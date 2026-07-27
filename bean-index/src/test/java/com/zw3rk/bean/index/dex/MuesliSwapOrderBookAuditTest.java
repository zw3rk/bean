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
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.WitnessSet.Redeemer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** MuesliSwap order-book search audit over source-pinned order UTxOs. */
final class MuesliSwapOrderBookAuditTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void countsOrdersByVersionDatumSpendStatusAndValueShape() {
    Match v1 =
        orderMatch(0, "v1", Match.DatumRef.NONE, MultiAsset.EMPTY)
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, redeemer(0)));
    Match v11Hash =
        orderMatch(
            1,
            "v1.1",
            Match.DatumRef.ofHash(Fixtures.hash32(1)),
            Fixtures.oneAsset(Fixtures.asset(0xA1, "XRAY"), 7));
    Match v11InlineSpent =
        orderMatch(
                2,
                "v1.1",
                Match.DatumRef.ofInline(Fixtures.hash32(2), new byte[] {0x01, 0x02}),
                Fixtures.oneAsset(Fixtures.asset(0xA2, "MILK"), 11))
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, redeemer(1)));
    Match unknownRedeemer =
        orderMatch(
                3,
                "v1.1",
                Match.DatumRef.ofInline(Fixtures.hash32(3), new byte[] {0x03, 0x04}),
                MultiAsset.EMPTY)
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, redeemer(4)));
    Match malformedRedeemer =
        orderMatch(
                4,
                "v1.1",
                Match.DatumRef.ofInline(Fixtures.hash32(4), new byte[] {0x05, 0x06}),
                MultiAsset.EMPTY)
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, new byte[] {0x01}));
    Match noRedeemer =
        orderMatch(
                5,
                "v1.1",
                Match.DatumRef.ofInline(Fixtures.hash32(5), new byte[] {0x07, 0x08}),
                MultiAsset.EMPTY)
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, null));
    Match wrongAddress =
        Match.created(
            new OutputRef(txId(6), 0),
            0,
            orderAddressForCredential(Fixtures.hash28(0x33)),
            4_000_000L,
            KalxasFixtures.multiAsset(MultiAsset.EMPTY),
            Match.DatumRef.ofHash(Fixtures.hash32(6)),
            null,
            Fixtures.point(6, 6));

    MuesliSwapOrderBookAudit.Summary summary =
        MuesliSwapOrderBookAudit.scan(
            List.of(
                v1,
                v11Hash,
                v11InlineSpent,
                unknownRedeemer,
                malformedRedeemer,
                noRedeemer,
                wrongAddress));

    assertEquals(7, summary.credentialMatches());
    assertEquals(1, summary.wrongAddress());
    assertEquals(6, summary.orderCandidates());
    assertEquals(1, summary.v1Orders());
    assertEquals(5, summary.v11Orders());
    assertEquals(1, summary.unspentOrders());
    assertEquals(5, summary.spentOrders());
    assertEquals(1, summary.datumNone());
    assertEquals(1, summary.datumHash());
    assertEquals(4, summary.datumInline());
    assertEquals(2, summary.nativeAssetOrders());
    assertEquals(4, summary.spentWithRedeemer());
    assertEquals(1, summary.spentWithoutRedeemer());
    assertEquals(1, summary.cancelRedeemers());
    assertEquals(1, summary.fullMatchRedeemers());
    assertEquals(1, summary.unknownRedeemers());
    assertEquals(1, summary.malformedRedeemers());
    assertTrue(MuesliSwapOrderBookAudit.hasCancelRedeemer(summary));
    assertTrue(MuesliSwapOrderBookAudit.hasFullMatchRedeemer(summary));

    String json = summary.toJson();
    assertTrue(json.contains("\"status\":\"complete\""), json);
    assertTrue(summary.toJson("running").contains("\"status\":\"running\""), json);
    assertTrue(json.contains("\"dex\":\"MUESLISWAP_ORDERBOOK\""), json);
    assertTrue(json.contains("\"v1_1\":5"), json);
    assertTrue(json.contains("\"spent_with_redeemer\":4"), json);
    assertTrue(json.contains("\"cancel\":1"), json);
    assertTrue(json.contains("\"full_match\":1"), json);
    assertTrue(json.contains("\"unknown\":1"), json);
    assertTrue(json.contains("\"malformed\":1"), json);
    assertTrue(json.contains("\"examples\":{"), json);
    assertTrue(json.contains("\"orders\":[{\"ref\":\"" + v1.ref() + "\""), json);
    assertTrue(json.contains("\"cancel_redeemers\":[{\"ref\":\"" + v1.ref() + "\""), json);
    assertTrue(
        json.contains("\"full_match_redeemers\":[{\"ref\":\"" + v11InlineSpent.ref() + "\""), json);
    assertTrue(
        json.contains("\"spent_without_redeemer\":[{\"ref\":\"" + noRedeemer.ref() + "\""), json);
    assertTrue(json.contains("\"wrong_addresses\":[{\"ref\":\"" + wrongAddress.ref() + "\""), json);
    assertTrue(json.contains("\"redeemer_action\":\"full_match\""), json);
  }

  @Test
  void boundsCandidateExamplesInJson() {
    Match first = orderMatch(0, "v1.1", Match.DatumRef.NONE, MultiAsset.EMPTY);
    Match second = orderMatch(1, "v1.1", Match.DatumRef.NONE, MultiAsset.EMPTY);
    Match third = orderMatch(2, "v1.1", Match.DatumRef.NONE, MultiAsset.EMPTY);
    Match fourth = orderMatch(3, "v1.1", Match.DatumRef.NONE, MultiAsset.EMPTY);
    Match fifth = orderMatch(4, "v1.1", Match.DatumRef.NONE, MultiAsset.EMPTY);
    Match sixth = orderMatch(5, "v1.1", Match.DatumRef.NONE, MultiAsset.EMPTY);

    MuesliSwapOrderBookAudit.Summary summary =
        MuesliSwapOrderBookAudit.scan(List.of(first, second, third, fourth, fifth, sixth));

    assertEquals(6, summary.orderCandidates());
    String json = summary.toJson();
    assertEquals(5, countOccurrences(json, "\"ref\":\""));
    assertTrue(json.contains(first.ref().toString()), json);
    assertTrue(json.contains(fifth.ref().toString()), json);
    assertTrue(!json.contains(sixth.ref().toString()), json);
  }

  @Test
  void cliScansOffHeapIndexAndWritesAuditArtifact(@TempDir Path dir) throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir, true);
    Path out = dir.resolve("reports").resolve("muesli-orderbook.json");

    String stdout =
        captureOut(
            () ->
                MuesliSwapOrderBookAuditMain.main(
                    new String[] {
                      "--off-heap-index=" + indexDir, "--out=" + out, "--progress-every=1"
                    }));

    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertEquals(stdout, artifact, "the archive file is the exact emitted JSON line");
    assertTrue(artifact.contains("\"credential_matches\":3"), artifact);
    assertTrue(artifact.contains("\"order_candidates\":3"), artifact);
    assertTrue(artifact.contains("\"v1\":1"), artifact);
    assertTrue(artifact.contains("\"v1_1\":2"), artifact);
    assertTrue(artifact.contains("\"unspent\":2"), artifact);
    assertTrue(artifact.contains("\"spent\":1"), artifact);
    assertTrue(artifact.contains("\"spent_with_redeemer\":1"), artifact);
    assertTrue(artifact.contains("\"spent_without_redeemer\":0"), artifact);
    assertTrue(artifact.contains("\"full_match\":1"), artifact);
    assertTrue(artifact.contains("\"hash\":1"), artifact);
    assertTrue(artifact.contains("\"inline\":1"), artifact);
    assertTrue(artifact.contains("\"native_asset_orders\":2"), artifact);
  }

  @Test
  void cliRequireRedeemerActionsFailAfterWritingEvidenceWhenAbsent(@TempDir Path dir)
      throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir, true);
    Path out = dir.resolve("reports").resolve("muesli-orderbook-redeemers.json");

    String stdout =
        captureOut(
            () ->
                MuesliSwapOrderBookAuditMain.main(
                    new String[] {
                      "--off-heap-index=" + indexDir,
                      "--out=" + out,
                      "--require-full-match-redeemer"
                    }));

    assertTrue(stdout.contains("\"full_match\":1"), stdout);
    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () ->
                captureOut(
                    () ->
                        MuesliSwapOrderBookAuditMain.main(
                            new String[] {
                              "--off-heap-index=" + indexDir,
                              "--out=" + out,
                              "--require-cancel-redeemer"
                            })));

    assertTrue(
        ex.getMessage().contains("no MuesliSwap order-book cancel redeemer"), ex.getMessage());
    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertTrue(artifact.contains("\"full_match\":1"), artifact);
    assertTrue(artifact.contains("\"cancel\":0"), artifact);
  }

  @Test
  void cliRequireSpentOrderFailsAfterWritingEvidenceWhenNoneFound(@TempDir Path dir)
      throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir, false);
    Path out = dir.resolve("reports").resolve("muesli-orderbook-open-only.json");

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () ->
                captureOut(
                    () ->
                        MuesliSwapOrderBookAuditMain.main(
                            new String[] {
                              "--off-heap-index=" + indexDir,
                              "--out=" + out,
                              "--require-spent-order"
                            })));

    assertTrue(ex.getMessage().contains("no MuesliSwap order-book spent-order"), ex.getMessage());
    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertTrue(artifact.contains("\"spent\":0"), artifact);
    assertTrue(artifact.contains("\"unspent\":3"), artifact);
    assertTrue(artifact.contains("\"spent_orders\":[]"), artifact);
  }

  @Test
  void cliRejectsUnknownArguments() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> MuesliSwapOrderBookAuditMain.main(new String[] {"--unknown=value"}));

    assertTrue(ex.getMessage().contains("unknown argument"), ex.getMessage());
  }

  private static void writeAuditFixtureIndex(Path indexDir, boolean includeSpend) throws Exception {
    try (OffHeapIndex index = new OffHeapIndex(indexDir, 4096, 10)) {
      Transaction tx1 =
          Fixtures.tx(
              0x10,
              List.of(),
              List.of(
                  orderOutput("v1", MultiAsset.EMPTY, null),
                  orderOutput(
                      "v1.1",
                      Fixtures.oneAsset(Fixtures.asset(0xB1, "XRAY"), 9),
                      new Transaction.Output.OutputDatum(Fixtures.hash32(0x21), null)),
                  orderOutput(
                      "v1.1",
                      Fixtures.oneAsset(Fixtures.asset(0xB2, "MILK"), 13),
                      new Transaction.Output.OutputDatum(null, new byte[] {0x01, 0x02}))));
      index.apply(new IngestBlock(Fixtures.point(100, 0x10), 1, List.of(Fixtures.btx(tx1))));
      if (includeSpend) {
        Transaction tx2 =
            new Transaction(
                txId(0x20), List.of(new Transaction.Input(tx1.txId(), 1)), List.of(), 0L);
        index.apply(
            new IngestBlock(
                Fixtures.point(101, 0x20),
                2,
                List.of(Fixtures.btx(tx2, withSpendRedeemer(0, redeemer(1)), null, true))));
      }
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

  private static byte[] redeemer(long alternative) {
    CborWriter w = new CborWriter();
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(0);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(0);
    }
    return w.toByteArray();
  }

  private static Transaction.Output orderOutput(
      String version, MultiAsset assets, Transaction.Output.OutputDatum datum) {
    return new Transaction.Output(
        orderAddress(version), new Transaction.Value(4_000_000L, assets), 0, 0, null, datum);
  }

  private static Match orderMatch(int n, String version, Match.DatumRef datum, MultiAsset assets) {
    return Match.created(
        new OutputRef(txId(n), 0),
        0,
        orderAddress(version),
        4_000_000L,
        KalxasFixtures.multiAsset(assets),
        datum,
        null,
        Fixtures.point(n, n));
  }

  private static byte[] orderAddress(String version) {
    return switch (version) {
      case "v1" -> orderAddressForCredential(HEX.parseHex(MuesliSwapOrderBook.ORDER_V1_CRED_HEX));
      case "v1.1" ->
          orderAddressForCredential(HEX.parseHex(MuesliSwapOrderBook.ORDER_V1_1_CRED_HEX));
      default -> throw new IllegalArgumentException("unknown version " + version);
    };
  }

  private static byte[] orderAddressForCredential(byte[] paymentCredential) {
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

  private static int countOccurrences(String haystack, String needle) {
    int count = 0;
    int offset = 0;
    while (true) {
      int next = haystack.indexOf(needle, offset);
      if (next < 0) {
        return count;
      }
      count++;
      offset = next + needle.length();
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
