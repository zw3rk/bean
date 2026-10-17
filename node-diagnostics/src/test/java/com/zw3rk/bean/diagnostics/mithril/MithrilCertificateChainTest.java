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
package com.zw3rk.bean.diagnostics.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilCertificateChain} — the chain-of-trust verification, anchored to vendored REAL
 * pre-release-preview data: the genesis certificate + the published genesis Ed25519 vkey, and an
 * adjacent (same-epoch) pair of standard certificates.
 */
final class MithrilCertificateChainTest {

  private static byte[] resource(String name) throws IOException {
    try (var in = MithrilCertificateChainTest.class.getResourceAsStream("/mithril/" + name)) {
      if (in == null) {
        throw new IOException("missing test resource: /mithril/" + name);
      }
      return in.readAllBytes();
    }
  }

  private static MithrilCertificate cert(String name) throws IOException {
    return MithrilCertificate.parse(resource(name));
  }

  private static byte[] genesisVkey() throws IOException {
    return MithrilCertificateChain.decodeProtocolKeyHex(
        new String(resource("real-preview-genesis.vkey"), StandardCharsets.UTF_8).trim(), 32);
  }

  @Test
  void verifiesRealGenesisCertificate() throws IOException {
    MithrilCertificate genesis = cert("real-preview-genesis-certificate.json");
    assertTrue(genesis.isGenesis(), "the genesis certificate carries a genesis signature");
    assertTrue(
        MithrilCertificateChain.verifyGenesis(genesis, genesisVkey()),
        "the genesis Ed25519 signature must verify against the pinned genesis vkey");
  }

  @Test
  void rejectsGenesisUnderTheWrongKey() throws IOException {
    MithrilCertificate genesis = cert("real-preview-genesis-certificate.json");
    byte[] wrong = genesisVkey();
    wrong[0] ^= 0x01;
    assertFalse(MithrilCertificateChain.verifyGenesis(genesis, wrong));
  }

  @Test
  void verifyChainAcceptsTheLoneGenesis() throws IOException {
    MithrilCertificate genesis = cert("real-preview-genesis-certificate.json");
    assertTrue(MithrilCertificateChain.verifyChain(List.of(genesis), genesisVkey()));
  }

  @Test
  void standardCertificateVerifiesAndLinksToItsPredecessor() throws IOException {
    MithrilCertificate tip = cert("real-preview-certificate.json");
    MithrilCertificate prev = cert("real-preview-prev-certificate.json");
    assertTrue(MithrilCertificateChain.verifyStandard(tip), "the tip cert is stake-certified");
    assertTrue(MithrilCertificateChain.verifyStandard(prev), "the predecessor is stake-certified");
    assertTrue(
        MithrilCertificateChain.linksTo(tip, prev),
        "the tip chains onto its predecessor (same-epoch AVK chaining)");
  }

  @Test
  void verifyChainJsonParsesAndVerifiesAPersistedChain() throws IOException {
    // A persisted chain is a JSON array tip → … → genesis; a lone genesis array must verify.
    String genesisArray =
        "["
            + new String(resource("real-preview-genesis-certificate.json"), StandardCharsets.UTF_8)
            + "]";
    assertTrue(
        MithrilCertificateChain.verifyChainJson(
            genesisArray.getBytes(StandardCharsets.UTF_8), genesisVkey()));
  }

  @Test
  void verifiesRealEpochBoundaryChaining() throws IOException {
    // Differential: a real epoch boundary (child epoch 1329 → parent epoch 1328). Exercises the
    // BOUNDARY branch of linksTo — cert.AVK == prev.next_aggregate_verification_key AND
    // cert.params.computeHash() == prev.next_protocol_parameters — which the same-epoch pair could
    // not. Both certs are independently stake-certified.
    MithrilCertificate child = cert("real-preview-prev-certificate.json"); // epoch 1329
    MithrilCertificate parent = cert("real-preview-boundary-parent.json"); // epoch 1328
    assertTrue(MithrilCertificateChain.verifyStandard(child), "child cert is stake-certified");
    assertTrue(MithrilCertificateChain.verifyStandard(parent), "parent cert is stake-certified");
    assertTrue(
        MithrilCertificateChain.linksTo(child, parent),
        "epoch-boundary AVK + protocol-parameter chaining must hold");
  }

  @Test
  void rejectsAlteredProtocolParametersAtBoundary() throws IOException {
    // Adversarial: weaken the child's parameters (k 5 → 1). At an epoch boundary the params must
    // hash to the parent's signed next_protocol_parameters; the altered params no longer do, so the
    // link is rejected — the defense against a cert that lowers k/phi_f to forge a quorum.
    String tampered =
        new String(resource("real-preview-prev-certificate.json"), StandardCharsets.UTF_8)
            .replace("\"parameters\":{\"k\":5,", "\"parameters\":{\"k\":1,");
    MithrilCertificate child = MithrilCertificate.parse(tampered.getBytes(StandardCharsets.UTF_8));
    MithrilCertificate parent = cert("real-preview-boundary-parent.json");
    assertFalse(
        MithrilCertificateChain.linksTo(child, parent),
        "a cert with altered parameters must not chain (parameter-chaining defense)");
  }

  @Test
  void rejectsABrokenLink() throws IOException {
    MithrilCertificate tip = cert("real-preview-certificate.json");
    MithrilCertificate genesis = cert("real-preview-genesis-certificate.json");
    // The tip's previous_hash does not point at the (unrelated) genesis cert.
    assertFalse(MithrilCertificateChain.linksTo(tip, genesis));
  }

  @Test
  void verifyChainRejectsUnlinkedOrBadGenesisBeforeStmVerification() throws IOException {
    MithrilCertificate tip = cert("real-preview-certificate.json");
    MithrilCertificate genesis = cert("real-preview-genesis-certificate.json");

    // 1. Unlinked chain: tip does not link to genesis; must fail before any STM verification.
    MithrilStmVerifier.VERIFY_CALLS.set(0);
    assertFalse(MithrilCertificateChain.verifyChain(List.of(tip, genesis), genesisVkey()));
    assertEquals(
        0L,
        MithrilStmVerifier.VERIFY_CALLS.get(),
        "verifyChain must reject an unlinked chain before invoking MithrilStmVerifier.verify");

    // 2. Fully linked chain where linksTo(linkedToGenesis, genesis) is true and all structural
    // checks pass, failing specifically at verifyGenesis(genesis, wrongGenesisKey).
    MithrilCertificate linkedToGenesis =
        new MithrilCertificate(
            tip.hash(),
            genesis.hash(),
            genesis.epoch(),
            genesis.protocolMessage(),
            genesis.signedMessage(),
            genesis.aggregateVerificationKeyHex(),
            tip.multiSignatureHex(),
            "",
            genesis.parameters(),
            tip.cardanoDatabaseBeacon());
    assertTrue(
        MithrilCertificateChain.linksTo(linkedToGenesis, genesis),
        "precondition: linkedToGenesis must chain onto genesis");
    byte[] wrongGenesisKey = genesisVkey();
    wrongGenesisKey[0] ^= 0x01;
    MithrilStmVerifier.VERIFY_CALLS.set(0);
    assertFalse(
        MithrilCertificateChain.verifyChain(List.of(linkedToGenesis, genesis), wrongGenesisKey));
    assertEquals(
        0L,
        MithrilStmVerifier.VERIFY_CALLS.get(),
        "verifyChain must verify the genesis root before invoking MithrilStmVerifier.verify");
  }
}
