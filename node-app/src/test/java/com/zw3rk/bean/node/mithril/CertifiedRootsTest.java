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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificateChain;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;

/**
 * S2e: {@link CertifiedRoots} picks a certificate the store covers, requires its chain to verify,
 * and (for the backfill) ties a digest list to a certified root. The aggregator is fake and the
 * chain verifier is injected, except in the one test that runs the production verifier.
 */
final class CertifiedRootsTest {

  private static final byte[] KEY = new byte[32];

  private static final class RecordingVerifier implements CertifiedRoots.ChainVerifier {
    final boolean result;
    final List<List<MithrilCertificate>> chains = new ArrayList<>();

    RecordingVerifier(boolean result) {
      this.result = result;
    }

    @Override
    public boolean verify(List<MithrilCertificate> tipToGenesis, byte[] genesisVerificationKey) {
      chains.add(tipToGenesis);
      return result;
    }
  }

  private static CertifiedRoots roots(FakeCertifyingAggregator a, RecordingVerifier v) {
    return new CertifiedRoots(a, KEY, v);
  }

  @Test
  void theNewestCdbCertificateTheStoreCoversIsChosenAndItsChainIsVerified() throws IOException {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCdb(659, 9233, "c9233", "aa".repeat(32))
            .addCdb(659, 9232, "c9232", "bb".repeat(32))
            .addCdb(659, 9231, "c9231", "cc".repeat(32));
    RecordingVerifier v = new RecordingVerifier(true);

    // the store holds files 0..9232 (contiguousFrom0 = 9233): 9233 is not covered
    CertifiedRoots.Certified c = roots(agg, v).newestCdbWithin(9233).orElseThrow();

    assertEquals(SignedEntityKind.CARDANO_DATABASE, c.kind());
    assertEquals(9232, c.number());
    assertEquals(659, c.epoch());
    assertEquals("c9232", c.certificateHash());
    assertEquals("bb".repeat(32), c.rootHex());
    assertEquals(2, c.chainLength(), "the certificate and the stub genesis");
    assertEquals(1, v.chains.size());
    assertEquals("c9232", v.chains.get(0).get(0).hash());
    assertTrue(v.chains.get(0).get(1).isGenesis());
  }

  @Test
  void noListedCdbCertificateIsCoveredYieldsEmptyWithoutAChainCheck() throws IOException {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator().addCdb(659, 9233, "c9233", "aa".repeat(32));
    RecordingVerifier v = new RecordingVerifier(true);

    assertEquals(Optional.empty(), roots(agg, v).newestCdbWithin(9233));
    assertTrue(v.chains.isEmpty());
  }

  @Test
  void aChainThatDoesNotVerifyIsRefused() {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator().addCdb(659, 9232, "c9232", "bb".repeat(32));

    MithrilVerificationException e =
        assertThrows(
            MithrilVerificationException.class,
            () -> roots(agg, new RecordingVerifier(false)).newestCdbWithin(9233));
    assertTrue(e.getMessage().contains("does not verify to the bundled genesis"), e.getMessage());
  }

  @Test
  void aCertificateForAnotherImmutableFileThanItsListingRowIsRefused() {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator().addCdb(659, 9232, 9100, "c9232", "bb".repeat(32));

    assertThrows(
        MithrilVerificationException.class,
        () -> roots(agg, new RecordingVerifier(true)).newestCdbWithin(9233));
  }

  @Test
  void theNewestCtxCertificateWithinTheSettledFrontierIsChosen() throws IOException {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCtx(659, 149, 149, "t149", "11".repeat(32))
            .addCtx(659, 134, 134, "t134", "22".repeat(32))
            .addCtx(659, 119, 119, "t119", "33".repeat(32));

    // settledEnd 150: bn+1 <= 150 admits 149
    assertEquals(
        149, roots(agg, new RecordingVerifier(true)).newestCtxWithin(150).orElseThrow().number());
    // settledEnd 135: 149 is not covered, 134 is (bn+1 == settledEnd)
    CertifiedRoots.Certified c =
        roots(agg, new RecordingVerifier(true)).newestCtxWithin(135).orElseThrow();
    assertEquals(134, c.number());
    assertEquals("22".repeat(32), c.rootHex());
    assertEquals(Optional.empty(), roots(agg, new RecordingVerifier(true)).newestCtxWithin(119));
  }

  @Test
  void aSignedBlockNumberThatDiffersFromTheListingRowIsRefused() {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator().addCtx(659, 149, 134, "t149", "11".repeat(32));

    assertThrows(
        MithrilVerificationException.class,
        () -> roots(agg, new RecordingVerifier(true)).newestCtxWithin(150));
  }

  @Test
  void aCtxCertificateThatIsNotListedVerifiesByItsHash() throws IOException {
    // the listing shows only newer certificates; the old one is fetched by hash
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCtx(659, 900, 900, "t900", "11".repeat(32))
            .addCtxCertificateOnly(659, 134, "t134", "22".repeat(32));
    RecordingVerifier v = new RecordingVerifier(true);

    CertifiedRoots.Certified c = roots(agg, v).ctxByCertificate("t134", 150).orElseThrow();

    assertEquals(SignedEntityKind.CARDANO_TRANSACTIONS, c.kind());
    assertEquals(134, c.number());
    assertEquals(659, c.epoch());
    assertEquals("t134", c.certificateHash());
    assertEquals("22".repeat(32), c.rootHex());
    assertEquals(1, v.chains.size());
  }

  @Test
  void aCtxCertificateWhoseSignedBlockIsAboveTheSettledFrontierIsNotCovered() throws IOException {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator().addCtxCertificateOnly(659, 150, "t150", "22".repeat(32));

    // bn + 1 = 151 > settledEnd 150
    assertEquals(
        Optional.empty(), roots(agg, new RecordingVerifier(true)).ctxByCertificate("t150", 150));
    assertEquals(
        150,
        roots(agg, new RecordingVerifier(true))
            .ctxByCertificate("t150", 151)
            .orElseThrow()
            .number());
  }

  @Test
  void aCtxCertificateWhoseChainFailsIsRefused() {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator().addCtxCertificateOnly(659, 134, "t134", "22".repeat(32));

    MithrilVerificationException e =
        assertThrows(
            MithrilVerificationException.class,
            () -> roots(agg, new RecordingVerifier(false)).ctxByCertificate("t134", 150));
    assertTrue(e.getMessage().contains("does not verify to the bundled genesis"), e.getMessage());
  }

  @Test
  void aCtxCertificateOfAnotherKindIsRefused() {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator().addCdbCertificateOnly(659, 9233, "d9233", "aa".repeat(32));

    assertThrows(
        MithrilVerificationException.class,
        () -> roots(agg, new RecordingVerifier(true)).ctxByCertificate("d9233", 150));
  }

  @Test
  void anUnknownCertificateHashIsAnIoError() {
    FakeCertifyingAggregator agg = new FakeCertifyingAggregator();
    assertThrows(
        IOException.class,
        () -> roots(agg, new RecordingVerifier(true)).ctxByCertificate("nope", 150));
  }

  @Test
  void aCdbCertificateThatIsNotListedVerifiesByItsHash() throws IOException {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator().addCdbCertificateOnly(659, 9100, "d9100", "bb".repeat(32));

    CertifiedRoots.Certified c =
        roots(agg, new RecordingVerifier(true)).cdbByCertificate("d9100", 9234).orElseThrow();

    assertEquals(SignedEntityKind.CARDANO_DATABASE, c.kind());
    assertEquals(9100, c.number());
    assertEquals("bb".repeat(32), c.rootHex());
    // the store covers files 0..9099 only: 9100 is not covered
    assertEquals(
        Optional.empty(), roots(agg, new RecordingVerifier(true)).cdbByCertificate("d9100", 9100));
  }

  @Test
  void aCdbCertificateOfAnotherKindOrWithAFailingChainIsRefused() {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCtxCertificateOnly(659, 134, "t134", "22".repeat(32))
            .addCdbCertificateOnly(659, 9100, "d9100", "bb".repeat(32));

    assertThrows(
        MithrilVerificationException.class,
        () -> roots(agg, new RecordingVerifier(true)).cdbByCertificate("t134", 9234));
    assertThrows(
        MithrilVerificationException.class,
        () -> roots(agg, new RecordingVerifier(false)).cdbByCertificate("d9100", 9234));
  }

  private static byte[] realDigestList() throws IOException {
    try (InputStream in =
            CertifiedRootsTest.class.getResourceAsStream(
                "/mithril/vectors/cdb-9233-digests.json.gz");
        GZIPInputStream gz = new GZIPInputStream(in)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      gz.transferTo(out);
      return out.toByteArray();
    }
  }

  @Test
  void theRealMainnetDigestListEqualsTheCertifiedRootOfBeacon659_9233() throws IOException {
    MithrilTestVectors.CdbVector vec = MithrilTestVectors.cdb9233();
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCdb(659, 9234, "newer", "dd".repeat(32))
            .addCdb(659, 9233, "c9233", vec.expectedMerkleRootHex());
    RecordingVerifier v = new RecordingVerifier(true);

    CertifiedRoots.Certified c = roots(agg, v).requireDigestListCertified(realDigestList());

    assertEquals("c9233", c.certificateHash());
    assertEquals(9233, c.number());
    assertEquals(vec.expectedMerkleRootHex(), c.rootHex());
    assertEquals(1, v.chains.size(), "only the matching certificate's chain is walked");
  }

  @Test
  void aDigestListThatIsNotTheCertifiedOneIsRefusedAndNoChainIsWalked() throws IOException {
    MithrilTestVectors.CdbVector vec = MithrilTestVectors.cdb9233();
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator().addCdb(659, 9233, "c9233", vec.expectedMerkleRootHex());
    String json = new String(realDigestList(), java.nio.charset.StandardCharsets.UTF_8);
    // one flipped hex digit in one digest
    int at = json.indexOf("\"digest\":\"") + "\"digest\":\"".length();
    char flipped = json.charAt(at) == '0' ? '1' : '0';
    byte[] tampered =
        (json.substring(0, at) + flipped + json.substring(at + 1))
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    RecordingVerifier v = new RecordingVerifier(true);

    MithrilVerificationException e =
        assertThrows(
            MithrilVerificationException.class,
            () -> roots(agg, v).requireDigestListCertified(tampered));

    assertTrue(e.getMessage().contains("not the certified list"), e.getMessage());
    assertTrue(v.chains.isEmpty());
  }

  @Test
  void aListCertifiedOnlyByTheFirstFetchOfACertificateIsRefused() throws IOException {
    MithrilTestVectors.CdbVector vec = MithrilTestVectors.cdb9233();
    // the first fetch (the listing comparison) carries the list's root; the fetch the chain
    // check walks carries another root: the verified tip certificate does not certify the list
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCdb(659, 9233, "c9233", vec.expectedMerkleRootHex())
            .answerLaterFetchesWithCdbRoot("c9233", 659, 9233, "ee".repeat(32));

    MithrilVerificationException e =
        assertThrows(
            MithrilVerificationException.class,
            () ->
                roots(agg, new RecordingVerifier(true))
                    .requireDigestListCertified(realDigestList()));
    assertTrue(e.getMessage().contains("verified"), e.getMessage());
  }

  @Test
  void aMatchingDigestListWhoseCertificateChainFailsIsRefused() throws IOException {
    MithrilTestVectors.CdbVector vec = MithrilTestVectors.cdb9233();
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator().addCdb(659, 9233, "c9233", vec.expectedMerkleRootHex());

    assertThrows(
        MithrilVerificationException.class,
        () ->
            roots(agg, new RecordingVerifier(false)).requireDigestListCertified(realDigestList()));
  }

  @Test
  void theProductionChainVerifierRejectsAForgedChain() {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator().addCdb(659, 9232, "c9232", "bb".repeat(32));
    CertifiedRoots production = new CertifiedRoots(agg, KEY, MithrilCertificateChain::verifyChain);

    assertThrows(MithrilVerificationException.class, () -> production.newestCdbWithin(9233));
  }

  @Test
  void everyNetworkHasABundledGenesisKeyAndAPublicAggregator() throws IOException {
    for (String network : new String[] {"mainnet", "preprod", "preview"}) {
      assertTrue(CertifiedRoots.defaultAggregator(network).startsWith("https://aggregator."));
      assertFalse(CertifiedRoots.forNetwork(network, null) == null);
    }
    assertThrows(IllegalArgumentException.class, () -> CertifiedRoots.defaultAggregator("nope"));
  }

  // AD54: the epoch carried into Certified is the verified certificate's, not the listing's.
  @Test
  void ad54CertifiedCarriesTheVerifiedCertificateEpoch() throws IOException {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCdbListedEpoch(9999, 659, 9232, "c9232", "bb".repeat(32))
            .addCtxListedEpoch(8888, 659, 149, "t149", "11".repeat(32));
    assertEquals(
        659, roots(agg, new RecordingVerifier(true)).newestCdbWithin(9233).orElseThrow().epoch());
    assertEquals(
        659, roots(agg, new RecordingVerifier(true)).newestCtxWithin(150).orElseThrow().epoch());
  }

  // AD54 (+): an honest listing still yields its epoch (regression of the existing CDB test).
  @Test
  void ad54HonestListingEpochIsUnchanged() throws IOException {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator().addCdb(659, 9232, "c9232", "bb".repeat(32));
    assertEquals(
        659, roots(agg, new RecordingVerifier(true)).newestCdbWithin(9233).orElseThrow().epoch());
  }

  // AD55 (-): a Long.MAX_VALUE row is ignored before any chain walk; (+) the valid row is chosen.
  @Test
  void ad55MaxValueBlockNumberRowIsIgnored() throws IOException {
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCtx(659, Long.MAX_VALUE, Long.MAX_VALUE, "tmax", "22".repeat(32))
            .addCtx(659, -5, -5, "tneg", "33".repeat(32))
            .addCtx(659, 149, 149, "t149", "11".repeat(32));
    RecordingVerifier v = new RecordingVerifier(true);
    CertifiedRoots.Certified c = roots(agg, v).newestCtxWithin(150).orElseThrow();
    assertEquals(149, c.number());
    assertEquals(1, v.chains.size(), "only the valid row's chain was walked");
    assertEquals(
        Optional.empty(),
        roots(
                new FakeCertifyingAggregator()
                    .addCtx(659, Long.MAX_VALUE, Long.MAX_VALUE, "tmax", "22".repeat(32)),
                new RecordingVerifier(true))
            .newestCtxWithin(150));
  }
}
