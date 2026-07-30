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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.anchor.AnchorFeed;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Guards the certificate half of {@link LedgerProjection}'s owner-neutral event boundary. */
final class LedgerProjectionCertificateEventBoundaryTest {

  private static final byte[] POOL = filled(28, 0x11);
  private static final byte[] VRF = filled(32, 0x22);
  private static final byte[] STAKE = filled(28, 0x33);
  private static final byte[] METADATA_HASH = filled(32, 0x44);
  private static final byte[] DREP = filled(28, 0x55);
  private static final byte[] DREP_METADATA_HASH = filled(32, 0x56);
  private static final String METADATA_URL = "https://pool.example/pre-conway";
  private static final String DREP_METADATA_URL = "https://drep.example/conway";

  @Test
  void knownShelleyAndBabbageBlocksProjectTheirExactHistoricalBodyBytes() {
    for (HistoricalBody historical :
        List.of(
            new HistoricalBody(2, bodyWithLegacyUpdate()),
            new HistoricalBody(7, bodyWithDuplicateInput()))) {
      LedgerProjection projection = new LedgerProjection();

      projection.apply(block(historical.protocolMajor(), historical.body()));

      assertTrue(projection.isRegisteredPool(POOL));
      assertArrayEquals(VRF, projection.poolVrf(POOL).orElseThrow());
      assertArrayEquals(
          POOL,
          projection
              .delegationOf(
                  new com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential(
                      false, STAKE))
              .orElseThrow());
      assertEquals(METADATA_URL, projection.poolMetadata(POOL).orElseThrow().url());
    }
  }

  @Test
  void unknownProtocolKeepsTheStrictConwayDecoder() {
    IngestBlock unknown =
        new IngestBlock(
            Fixtures.point(100, 0xA1), 1, List.of(exactBodyTransaction(bodyWithLegacyUpdate())));

    assertThrows(IllegalStateException.class, () -> new LedgerProjection().apply(unknown));
  }

  @Test
  void byronEmptyTransactionBodiesAreSkippedAcrossCertificateConsumers() {
    IngestBlock byron =
        new IngestBlock(
            Fixtures.point(100, 0xA1), 1, List.of(exactBodyTransaction(new byte[0])), 0, 0);
    LedgerProjection ledger = new LedgerProjection();
    GovernanceStateTracker governance = new GovernanceStateTracker();
    CommitteeStateTracker committee = new CommitteeStateTracker();

    ledger.apply(byron);
    governance.apply(byron);
    committee.apply(byron);

    assertEquals(byron.point(), ledger.tip().orElseThrow());
    assertEquals(byron.point(), governance.tip().orElseThrow());
    assertEquals(byron.point(), committee.tip().orElseThrow());
    assertTrue(AnchorFeed.blockAnchors(byron, "mainnet").isEmpty());
  }

  @Test
  void blockAnchorFeedUsesTheSameHistoricalExactBodyProjection() {
    var anchors = AnchorFeed.blockAnchors(block(7, bodyWithDuplicateInput()), "preview");

    assertEquals(1, anchors.size());
    assertEquals("pool", anchors.getFirst().kind());
    assertEquals(HexFormat.of().formatHex(POOL), anchors.getFirst().subjectId());
    assertEquals(METADATA_URL, anchors.getFirst().url());
    assertArrayEquals(METADATA_HASH, anchors.getFirst().hash());
  }

  @Test
  void blockAnchorFeedPreservesCrossDomainCertificateOrder() {
    var anchors = AnchorFeed.blockAnchors(block(9, bodyWithDRepThenPool()), "preview");

    assertEquals(List.of("drep", "pool"), anchors.stream().map(anchor -> anchor.kind()).toList());
  }

  @Test
  void certificateTrackersTreatHistoricalBodiesAsNoOpInsteadOfStrictConwayFailures() {
    IngestBlock historical = block(2, bodyWithLegacyUpdate());
    GovernanceStateTracker governance = new GovernanceStateTracker();
    CommitteeStateTracker committee = new CommitteeStateTracker();

    governance.apply(historical);
    committee.apply(historical);

    assertEquals(historical.point(), governance.tip().orElseThrow());
    assertEquals(historical.point(), committee.tip().orElseThrow());
  }

  @Test
  void migratedMethodsDoNotScanRawCertificateVariants() throws IOException {
    String eventFacade =
        Files.readString(
            sourcePath(
                "bean-index/src/main/java/com/zw3rk/bean/index/LedgerStateEvents.java"));
    assertTrue(eventFacade.contains("LedgerStateEventProjection.fromBody("));
    assertTrue(eventFacade.contains("LedgerStateEventProjection.BodyFormat.PRE_CONWAY"));
    assertTrue(eventFacade.contains("LedgerStateEventProjection.BodyFormat.CONWAY"));

    String ledger =
        Files.readString(
            sourcePath(
                "bean-index/src/main/java/com/zw3rk/bean/index/LedgerProjection.java"));
    assertTrue(ledger.contains("LedgerStateEvents.project("));
    assertTrue(
        !ledger.contains("for (Cert cert : tx.certificates().certs())"),
        "certificate fold must not iterate raw Cert variants");
    assertTrue(
        !ledger.contains("private void foldCert(Undo undo, Cert cert)"),
        "certificate fold must consume owner-neutral events");

    String anchors =
        Files.readString(
            sourcePath(
                "bean-index/src/main/java/com/zw3rk/bean/index/anchor/AnchorFeed.java"));
    assertTrue(anchors.contains("LedgerStateEvents.project("));
    assertTrue(
        !anchors.contains("for (Cert cert : tx.certificates().certs())"),
        "block anchor feed must not iterate raw Cert variants");
    assertTrue(
        !anchors.contains("case Cert.PoolRegister"),
        "block anchor feed must not match raw pool certificates");
    assertTrue(
        !anchors.contains("case Cert.RegDRep"),
        "block anchor feed must not match raw DRep certificates");
  }

  private static IngestBlock block(int protocolMajor, byte[] body) {
    return new IngestBlock(
        Fixtures.point(100, 0xA1), 1, List.of(exactBodyTransaction(body)), protocolMajor, 0);
  }

  private static BlockTransaction exactBodyTransaction(byte[] body) {
    return new BlockTransaction(
        Fixtures.txCerts(0x55, List.of()), body, Fixtures.emptyWits(), new byte[0], null, true);
  }

  private static byte[] bodyWithLegacyUpdate() {
    CborWriter writer = new CborWriter().writeMapHeader(2).writeUInt(4).writeArrayHeader(2);
    writePoolRegistration(writer);
    writeStakeDelegation(writer);
    return writer.writeUInt(6).writeArrayHeader(0).toByteArray();
  }

  private static byte[] bodyWithDuplicateInput() {
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x66))
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x66))
            .writeUInt(0)
            .writeUInt(4)
            .writeArrayHeader(2);
    writePoolRegistration(writer);
    writeStakeDelegation(writer);
    return writer.toByteArray();
  }

  private static byte[] bodyWithDRepThenPool() {
    CborWriter writer = new CborWriter().writeMapHeader(1).writeUInt(4).writeArrayHeader(2);
    writer
        .writeArrayHeader(4)
        .writeUInt(16)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(DREP)
        .writeUInt(500)
        .writeArrayHeader(2)
        .writeText(DREP_METADATA_URL)
        .writeBytes(DREP_METADATA_HASH);
    writePoolRegistration(writer);
    return writer.toByteArray();
  }

  private static void writePoolRegistration(CborWriter writer) {
    writer
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(POOL)
        .writeBytes(VRF)
        .writeUInt(1_000_000)
        .writeUInt(340)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(20)
        .writeBytes(filled(29, 0x77))
        .writeArrayHeader(1)
        .writeBytes(filled(28, 0x78))
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(2)
        .writeText("relay.example")
        .writeArrayHeader(2)
        .writeText(METADATA_URL)
        .writeBytes(METADATA_HASH);
  }

  private static void writeStakeDelegation(CborWriter writer) {
    writer
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(STAKE)
        .writeBytes(POOL);
  }

  private static Path sourcePath(String relative) {
    for (Path candidate : List.of(Path.of(relative), Path.of("..", relative))) {
      if (Files.isRegularFile(candidate)) {
        return candidate;
      }
    }
    throw new IllegalStateException("source not found from test cwd: " + relative);
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private record HistoricalBody(int protocolMajor, byte[] body) {}
}
