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
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.WitnessSet.Redeemer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SundaeSwap V3 order audit coverage for remaining Record/stake-variant fixture mining. */
final class SundaeSwapV3OrderAuditTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] ORDER_CRED = HEX.parseHex(SundaeSwapV3.ORDER_CRED_HEX);
  private static final byte[] STAKE_A = Fixtures.hash28(0xA1);
  private static final byte[] STAKE_B = Fixtures.hash28(0xB2);

  @Test
  void countsOrderKindsDatumResolutionSpendStatusAndAddressVariants() {
    byte[] withdrawalDatum = orderDatum(3);
    byte[] withdrawalHash = Blake2b.hash256(withdrawalDatum);
    byte[] donationDatum = orderDatum(4);
    byte[] donationHash = Blake2b.hash256(donationDatum);
    Match swap =
        orderMatch(
            0,
            enterpriseOrderAddress(),
            Match.DatumRef.ofInline(Fixtures.hash32(1), orderDatum(1)));
    Match deposit =
        orderMatch(
            1,
            baseOrderAddress(STAKE_A),
            Match.DatumRef.ofInline(Fixtures.hash32(2), orderDatum(2)));
    Match withdrawal =
        orderMatch(2, baseOrderAddress(STAKE_A), Match.DatumRef.ofHash(withdrawalHash));
    Match donationUnresolved =
        orderMatch(3, enterpriseOrderAddress(), Match.DatumRef.ofHash(donationHash));
    Match record =
        orderMatch(
                4,
                baseOrderAddress(STAKE_B),
                Match.DatumRef.ofInline(Fixtures.hash32(4), orderDatum(5)))
            .withSpend(new Match.Spend(Fixtures.point(20, 0x20), txId(99), 0, redeemer(1)));
    Match malformed =
        orderMatch(
            5,
            enterpriseOrderAddress(),
            Match.DatumRef.ofInline(Fixtures.hash32(5), new byte[] {0x01}));
    Match wrongAddress =
        Match.created(
            new OutputRef(txId(6), 0),
            0,
            enterpriseAddressForCredential(Fixtures.hash28(0x33)),
            4_000_000L,
            KalxasFixtures.multiAsset(MultiAsset.EMPTY),
            Match.DatumRef.ofInline(Fixtures.hash32(6), orderDatum(1)),
            null,
            Fixtures.point(6, 6));

    SundaeSwapV3OrderAudit.Summary summary =
        SundaeSwapV3OrderAudit.scan(
            List.of(swap, deposit, withdrawal, donationUnresolved, record, malformed, wrongAddress),
            hash ->
                Arrays.equals(hash, withdrawalHash)
                    ? Optional.of(withdrawalDatum)
                    : Optional.empty());

    assertEquals(7, summary.credentialMatches());
    assertEquals(1, summary.wrongAddress());
    assertEquals(6, summary.orderCandidates());
    assertEquals(3, summary.baseAddresses());
    assertEquals(3, summary.enterpriseAddresses());
    assertEquals(2, summary.uniqueStakeCredentials());
    assertEquals(5, summary.unspentOrders());
    assertEquals(1, summary.spentOrders());
    assertEquals(1, summary.spentWithRedeemer());
    assertEquals(2, summary.datumHash());
    assertEquals(1, summary.datumHashResolved());
    assertEquals(1, summary.datumHashUnresolved());
    assertEquals(4, summary.datumInline());
    assertEquals(1, summary.malformedOrderDatums());
    assertEquals(1, summary.swapOrders());
    assertEquals(1, summary.depositOrders());
    assertEquals(1, summary.withdrawalOrders());
    assertEquals(0, summary.donationOrders(), "unresolved hash-only datum is not classified");
    assertEquals(1, summary.recordOrders());
    assertTrue(SundaeSwapV3OrderAudit.hasRecordOrder(summary));
    assertTrue(SundaeSwapV3OrderAudit.hasSpentOrder(summary));
    assertTrue(SundaeSwapV3OrderAudit.hasAdditionalStakeVariant(summary));

    String json = summary.toJson();
    assertTrue(json.contains("\"dex\":\"SUNDAESWAP_V3\""), json);
    assertTrue(json.contains("\"record\":1"), json);
    assertTrue(json.contains("\"hash_unresolved\":1"), json);
    assertTrue(json.contains("\"unique_stake_credentials\":2"), json);
    assertTrue(json.contains("\"record_orders\":[{\"ref\":\"" + record.ref() + "\""), json);
    assertTrue(json.contains("\"spent_with_redeemer\":[{\"ref\":\"" + record.ref() + "\""), json);
    assertTrue(json.contains("\"malformed_datums\":[{\"ref\":\"" + malformed.ref() + "\""), json);
    assertTrue(
        json.contains("\"hash_unresolved\":[{\"ref\":\"" + donationUnresolved.ref() + "\""), json);
    assertTrue(json.contains("\"wrong_addresses\":[{\"ref\":\"" + wrongAddress.ref() + "\""), json);
  }

  @Test
  void cliScansOffHeapIndexAndWritesAuditArtifact(@TempDir Path dir) throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir, true);
    Path out = dir.resolve("reports").resolve("sundae-order-audit.json");

    String stdout =
        captureOut(
            () ->
                SundaeSwapV3OrderAuditMain.main(
                    new String[] {"--off-heap-index=" + indexDir, "--out=" + out}));

    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertEquals(stdout, artifact, "the archive file is the exact emitted JSON line");
    assertTrue(artifact.contains("\"credential_matches\":3"), artifact);
    assertTrue(artifact.contains("\"order_candidates\":3"), artifact);
    assertTrue(artifact.contains("\"base\":1"), artifact);
    assertTrue(artifact.contains("\"enterprise\":2"), artifact);
    assertTrue(artifact.contains("\"unique_stake_credentials\":1"), artifact);
    assertTrue(artifact.contains("\"swap\":1"), artifact);
    assertTrue(artifact.contains("\"deposit\":1"), artifact);
    assertTrue(artifact.contains("\"record\":1"), artifact);
    assertTrue(artifact.contains("\"spent\":1"), artifact);
    assertTrue(artifact.contains("\"spent_with_redeemer\":1"), artifact);
  }

  @Test
  void cliRequireRecordFailsAfterWritingEvidenceWhenAbsent(@TempDir Path dir) throws Exception {
    Path indexDir = dir.resolve("index");
    writeAuditFixtureIndex(indexDir, false);
    Path out = dir.resolve("reports").resolve("sundae-order-audit-no-record.json");

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () ->
                captureOut(
                    () ->
                        SundaeSwapV3OrderAuditMain.main(
                            new String[] {
                              "--off-heap-index=" + indexDir,
                              "--out=" + out,
                              "--require-record-order"
                            })));

    assertTrue(ex.getMessage().contains("no SundaeSwap V3 Record order"), ex.getMessage());
    String artifact = Files.readString(out, StandardCharsets.UTF_8);
    assertTrue(artifact.contains("\"record\":0"), artifact);
    assertTrue(artifact.contains("\"order_candidates\":2"), artifact);
  }

  @Test
  void cliRejectsUnknownArguments() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> SundaeSwapV3OrderAuditMain.main(new String[] {"--unknown=value"}));

    assertTrue(ex.getMessage().contains("unknown argument"), ex.getMessage());
  }

  private static void writeAuditFixtureIndex(Path indexDir, boolean includeRecord)
      throws Exception {
    try (OffHeapIndex index = new OffHeapIndex(indexDir, 4096, 10)) {
      Transaction tx1 =
          Fixtures.tx(
              0x10,
              List.of(),
              includeRecord
                  ? List.of(
                      orderOutput(enterpriseOrderAddress(), orderDatum(1)),
                      orderOutput(baseOrderAddress(STAKE_A), orderDatum(5)),
                      orderOutput(enterpriseOrderAddress(), orderDatum(2)))
                  : List.of(
                      orderOutput(enterpriseOrderAddress(), orderDatum(1)),
                      orderOutput(enterpriseOrderAddress(), orderDatum(2))));
      index.apply(new IngestBlock(Fixtures.point(100, 0x10), 1, List.of(Fixtures.btx(tx1))));
      if (includeRecord) {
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

  private static Transaction.Output orderOutput(byte[] address, byte[] datum) {
    return new Transaction.Output(
        address,
        new Transaction.Value(4_000_000L, MultiAsset.EMPTY),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(null, datum));
  }

  private static Match orderMatch(int n, byte[] address, Match.DatumRef datum) {
    return Match.created(
        new OutputRef(txId(n), 0),
        0,
        address,
        4_000_000L,
        KalxasFixtures.multiAsset(MultiAsset.EMPTY),
        datum,
        null,
        Fixtures.point(n, n));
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

  private static byte[] orderDatum(long detailAlternative) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 6);
    writeConstr(w, 1, 0); // pool_ident = None
    w.writeBytes(new byte[] {0x01}); // owner, not inspected by classification
    w.writeInteger(BigInteger.valueOf(500_000L)); // max_protocol_fee
    writeConstr(w, 1, 0); // destination = Self
    writeConstr(w, detailAlternative, 0);
    writeConstr(w, 1, 0); // extension
    return w.toByteArray();
  }

  private static byte[] redeemer(long alternative) {
    CborWriter w = new CborWriter();
    writeConstr(w, alternative, 0);
    return w.toByteArray();
  }

  private static CborWriter writeConstr(CborWriter w, long alternative, int fields) {
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(fields);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(fields);
    }
    return w;
  }

  private static byte[] enterpriseOrderAddress() {
    return enterpriseAddressForCredential(ORDER_CRED);
  }

  private static byte[] enterpriseAddressForCredential(byte[] paymentCredential) {
    byte[] address = new byte[29];
    address[0] = 0x71;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    return address;
  }

  private static byte[] baseOrderAddress(byte[] stakeCredential) {
    byte[] address = new byte[57];
    address[0] = 0x11;
    System.arraycopy(ORDER_CRED, 0, address, 1, ORDER_CRED.length);
    System.arraycopy(stakeCredential, 0, address, 29, stakeCredential.length);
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

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
