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
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.WitnessSet.Redeemer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** GeniusYield order-book search audit over source-pinned config/reference/order credentials. */
final class GeniusYieldOrderBookAuditTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String CONFIG_V1 = "/dex/geniusyield/config/config-v1-1872.properties";
  private static final String CONFIG_V1_1 = "/dex/geniusyield/config/config-v1_1-c8ad.properties";

  @Test
  void countsConfigReferenceOrderCandidatesAndRedeemers() {
    Match configV1 =
        candidate(
            0,
            GeniusYieldOrderBookAudit.CONFIG_V1_CRED_HEX,
            Match.DatumRef.ofInline(Fixtures.hash32(0x11), configInline(CONFIG_V1)),
            oneAsset(refNft(CONFIG_V1), BigInteger.ONE));
    Match configV11WrongRef =
        candidate(
            1,
            GeniusYieldOrderBookAudit.CONFIG_V1_1_CRED_HEX,
            Match.DatumRef.ofInline(Fixtures.hash32(0x12), configInline(CONFIG_V1_1)),
            pollutedRefNft(refNft(CONFIG_V1_1)));
    Match configV11Hash =
        candidate(
            2,
            GeniusYieldOrderBookAudit.CONFIG_V1_1_CRED_HEX,
            Match.DatumRef.ofHash(Fixtures.hash32(0x13)),
            oneAsset(refNft(CONFIG_V1_1), BigInteger.ONE));
    Match referenceUnspent =
        candidate(
            3, GeniusYieldOrderBookAudit.REFERENCE_CRED_HEX, Match.DatumRef.NONE, MultiAsset.EMPTY);
    Match referenceSpent =
        candidate(
                4,
                GeniusYieldOrderBookAudit.REFERENCE_CRED_HEX,
                Match.DatumRef.NONE,
                MultiAsset.EMPTY)
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, redeemer(0)));
    Match orderUnspent =
        candidate(
            5,
            GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX,
            Match.DatumRef.ofHash(Fixtures.hash32(0x14)),
            Fixtures.oneAsset(Fixtures.asset(0xA1, "NIGHT"), 42));
    Match orderFill =
        candidate(
                6,
                GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX,
                Match.DatumRef.ofInline(Fixtures.hash32(0x15), new byte[] {0x01}),
                MultiAsset.EMPTY)
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, redeemer(1)));
    Match orderCancel =
        candidate(
                7,
                GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX,
                Match.DatumRef.NONE,
                MultiAsset.EMPTY)
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, redeemer(0)));
    Match orderUnknown =
        candidate(
                8,
                GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX,
                Match.DatumRef.ofInline(Fixtures.hash32(0x16), new byte[] {0x02}),
                MultiAsset.EMPTY)
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, redeemer(5)));
    Match orderMalformed =
        candidate(
                9,
                GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX,
                Match.DatumRef.ofInline(Fixtures.hash32(0x17), new byte[] {0x03}),
                MultiAsset.EMPTY)
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, new byte[] {0x01}));
    Match orderNoRedeemer =
        candidate(
                10,
                GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX,
                Match.DatumRef.ofInline(Fixtures.hash32(0x18), new byte[] {0x04}),
                MultiAsset.EMPTY)
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, null));
    Match wrongAddress =
        candidate(11, Fixtures.hash28(0x33), Match.DatumRef.NONE, MultiAsset.EMPTY);

    GeniusYieldOrderBookAudit.Summary summary =
        GeniusYieldOrderBookAudit.scan(
            List.of(
                configV1,
                configV11WrongRef,
                configV11Hash,
                referenceUnspent,
                referenceSpent,
                orderUnspent,
                orderFill,
                orderCancel,
                orderUnknown,
                orderMalformed,
                orderNoRedeemer,
                wrongAddress));

    assertEquals(12, summary.credentialMatches());
    assertEquals(1, summary.wrongAddress());
    assertEquals(3, summary.configCandidates());
    assertEquals(1, summary.configV1());
    assertEquals(2, summary.configV11());
    assertEquals(1, summary.configDecoded());
    assertEquals(1, summary.configMissingInlineDatum());
    assertEquals(0, summary.configMalformedDatum());
    assertEquals(1, summary.configWrongRefNft());
    assertEquals(2, summary.referenceCandidates());
    assertEquals(1, summary.referenceUnspent());
    assertEquals(1, summary.referenceSpent());
    assertEquals(6, summary.orderCandidates());
    assertEquals(6, summary.v2OrderSpendCandidates());
    assertEquals(1, summary.unspentOrders());
    assertEquals(5, summary.spentOrders());
    assertEquals(1, summary.datumNone());
    assertEquals(1, summary.datumHash());
    assertEquals(4, summary.datumInline());
    assertEquals(1, summary.nativeAssetOrders());
    assertEquals(4, summary.spentWithRedeemer());
    assertEquals(1, summary.spentWithoutRedeemer());
    assertEquals(1, summary.cancelRedeemers());
    assertEquals(1, summary.fillRedeemers());
    assertEquals(1, summary.unknownRedeemers());
    assertEquals(1, summary.malformedRedeemers());
    assertTrue(GeniusYieldOrderBookAudit.hasDecodedConfig(summary));
    assertTrue(GeniusYieldOrderBookAudit.hasOrderCandidate(summary));
    assertTrue(GeniusYieldOrderBookAudit.hasSpentOrder(summary));
    assertTrue(GeniusYieldOrderBookAudit.hasFillRedeemer(summary));
    assertTrue(GeniusYieldOrderBookAudit.hasCancelRedeemer(summary));

    String json = summary.toJson();
    assertTrue(json.contains("\"status\":\"complete\""), json);
    assertTrue(summary.toJson("running").contains("\"status\":\"running\""), json);
    assertTrue(json.contains("\"dex\":\"GENIUSYIELD\""), json);
    assertTrue(json.contains("\"v1_v1_1_order_credentials_verified\":false"), json);
    assertTrue(json.contains("\"decoded\":1"), json);
    assertTrue(json.contains("\"v2_order_spend\":6"), json);
    assertTrue(json.contains("\"fill\":1"), json);
    assertTrue(json.contains("\"cancel\":1"), json);
    assertTrue(json.contains("\"examples\":{"), json);
    assertTrue(json.contains("\"configs\":[{\"ref\":\"" + configV1.ref() + "\""), json);
    assertTrue(json.contains("\"decoded_configs\":[{\"ref\":\"" + configV1.ref() + "\""), json);
    assertTrue(
        json.contains("\"wrong_ref_nft_configs\":[{\"ref\":\"" + configV11WrongRef.ref() + "\""),
        json);
    assertTrue(json.contains("\"references\":[{\"ref\":\"" + referenceUnspent.ref() + "\""), json);
    assertTrue(json.contains("\"orders\":[{\"ref\":\"" + orderUnspent.ref() + "\""), json);
    assertTrue(json.contains("\"fill_redeemers\":[{\"ref\":\"" + orderFill.ref() + "\""), json);
    assertTrue(json.contains("\"cancel_redeemers\":[{\"ref\":\"" + orderCancel.ref() + "\""), json);
    assertTrue(json.contains("\"redeemer_action\":\"fill\""), json);
  }

  @Test
  void boundsCandidateExamplesInJson() {
    Match first =
        candidate(
            0,
            GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX,
            Match.DatumRef.NONE,
            MultiAsset.EMPTY);
    Match second =
        candidate(
            1,
            GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX,
            Match.DatumRef.NONE,
            MultiAsset.EMPTY);
    Match third =
        candidate(
            2,
            GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX,
            Match.DatumRef.NONE,
            MultiAsset.EMPTY);
    Match fourth =
        candidate(
            3,
            GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX,
            Match.DatumRef.NONE,
            MultiAsset.EMPTY);
    Match fifth =
        candidate(
            4,
            GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX,
            Match.DatumRef.NONE,
            MultiAsset.EMPTY);
    Match sixth =
        candidate(
            5,
            GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX,
            Match.DatumRef.NONE,
            MultiAsset.EMPTY);

    GeniusYieldOrderBookAudit.Summary summary =
        GeniusYieldOrderBookAudit.scan(List.of(first, second, third, fourth, fifth, sixth));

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
    Path out = dir.resolve("reports").resolve("geniusyield-orderbook.json");

    String stdout =
        captureOut(
            () ->
                GeniusYieldOrderBookAuditMain.main(
                    new String[] {
                      "--off-heap-index=" + indexDir,
                      "--out=" + out,
                      "--progress-every=1",
                      "--require-config",
                      "--require-order-candidate",
                      "--require-spent-order",
                      "--require-fill-redeemer"
                    }));

    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertEquals(stdout, artifact, "the archive file is the exact emitted JSON line");
    assertTrue(artifact.contains("\"credential_matches\":3"), artifact);
    assertTrue(artifact.contains("\"decoded\":1"), artifact);
    assertTrue(
        artifact.contains("\"references\":{\"candidates\":1,\"unspent\":1,\"spent\":0}"), artifact);
    assertTrue(artifact.contains("\"orders\":{\"candidates\":1"), artifact);
    assertTrue(artifact.contains("\"spent\":1"), artifact);
    assertTrue(artifact.contains("\"fill\":1"), artifact);
  }

  @Test
  void cliRequireGatesFailAfterWritingEvidenceWhenAbsent(@TempDir Path dir) throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir, false);
    Path out = dir.resolve("reports").resolve("geniusyield-orderbook-open.json");

    IllegalStateException orderEx =
        assertThrows(
            IllegalStateException.class,
            () ->
                captureOut(
                    () ->
                        GeniusYieldOrderBookAuditMain.main(
                            new String[] {
                              "--off-heap-index=" + indexDir,
                              "--out=" + out,
                              "--require-order-candidate"
                            })));

    assertTrue(
        orderEx.getMessage().contains("no GeniusYield order candidate"), orderEx.getMessage());
    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertTrue(artifact.contains("\"decoded\":1"), artifact);
    assertTrue(artifact.contains("\"orders\":{\"candidates\":0"), artifact);
    assertTrue(artifact.contains("\"orders\":[]"), artifact);

    writeAuditFixtureIndex(indexDir, true);
    IllegalStateException cancelEx =
        assertThrows(
            IllegalStateException.class,
            () ->
                captureOut(
                    () ->
                        GeniusYieldOrderBookAuditMain.main(
                            new String[] {
                              "--off-heap-index=" + indexDir,
                              "--out=" + out,
                              "--require-cancel-redeemer"
                            })));

    assertTrue(
        cancelEx.getMessage().contains("no GeniusYield cancel redeemer"), cancelEx.getMessage());
    artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertTrue(artifact.contains("\"fill\":1"), artifact);
    assertTrue(artifact.contains("\"cancel\":0"), artifact);
  }

  @Test
  void cliRejectsUnknownArguments() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> GeniusYieldOrderBookAuditMain.main(new String[] {"--unknown=value"}));

    assertTrue(ex.getMessage().contains("unknown argument"), ex.getMessage());
  }

  private static void writeAuditFixtureIndex(Path indexDir, boolean includeOrder) throws Exception {
    try (OffHeapIndex index = new OffHeapIndex(indexDir, 4096, 10)) {
      List<Transaction.Output> outputs =
          includeOrder
              ? List.of(configOutput(), referenceOutput(), orderOutput())
              : List.of(configOutput(), referenceOutput());
      Transaction tx1 = Fixtures.tx(0x10, List.of(), outputs);
      index.apply(new IngestBlock(Fixtures.point(100, 0x10), 1, List.of(Fixtures.btx(tx1))));
      if (includeOrder) {
        Transaction tx2 =
            new Transaction(
                txId(0x20), List.of(new Transaction.Input(tx1.txId(), 2)), List.of(), 0L);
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

  private static Transaction.Output configOutput() {
    return new Transaction.Output(
        address(GeniusYieldOrderBookAudit.CONFIG_V1_CRED_HEX),
        new Transaction.Value(2_133_450L, oneAsset(refNft(CONFIG_V1), BigInteger.ONE)),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(null, configInline(CONFIG_V1)));
  }

  private static Transaction.Output referenceOutput() {
    return new Transaction.Output(
        address(GeniusYieldOrderBookAudit.REFERENCE_CRED_HEX),
        new Transaction.Value(20_688_000L, MultiAsset.EMPTY),
        0,
        0,
        null,
        null);
  }

  private static Transaction.Output orderOutput() {
    return new Transaction.Output(
        address(GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX),
        new Transaction.Value(
            4_000_000L, Fixtures.oneAsset(Fixtures.asset(0xA2, "USDA"), 1_000_000L)),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(Fixtures.hash32(0x22), null));
  }

  private static Match candidate(
      int n, String credentialHex, Match.DatumRef datum, MultiAsset assets) {
    return candidate(n, HEX.parseHex(credentialHex), datum, assets);
  }

  private static Match candidate(
      int n, byte[] credential, Match.DatumRef datum, MultiAsset assets) {
    return Match.created(
        new OutputRef(txId(n), 0),
        0,
        address(credential),
        4_000_000L,
        KalxasFixtures.multiAsset(assets),
        datum,
        null,
        Fixtures.point(n, n));
  }

  private static byte[] address(String credentialHex) {
    return address(HEX.parseHex(credentialHex));
  }

  private static byte[] address(byte[] paymentCredential) {
    byte[] address = new byte[29];
    address[0] = 0x71;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    return address;
  }

  private static AssetId refNft(String resource) {
    Properties p = loadProperties(resource);
    return new AssetId(
        HEX.parseHex(required(p, "ref_nft_policy")), HEX.parseHex(required(p, "ref_nft_name")));
  }

  private static MultiAsset oneAsset(AssetId asset, BigInteger quantity) {
    return new MultiAsset(Map.of(asset, quantity));
  }

  private static MultiAsset pollutedRefNft(AssetId refNft) {
    return new MultiAsset(
        Map.of(refNft, BigInteger.ONE, Fixtures.asset(0xE5, "EXTRA"), BigInteger.ONE));
  }

  private static byte[] configInline(String resource) {
    return HEX.parseHex(required(loadProperties(resource), "inline_datum"));
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = GeniusYieldOrderBookAuditTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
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
