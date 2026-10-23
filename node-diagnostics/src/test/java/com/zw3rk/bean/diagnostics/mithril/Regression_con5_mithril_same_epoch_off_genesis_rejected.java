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
 * <b>CON-5</b>: a Mithril genesis certificate's Ed25519 {@code genesis_signature} covers only its
 * signed protocol message — the current epoch, the <i>next</i> aggregate verification key and the
 * <i>next</i> protocol parameters. Its own {@code aggregate_verification_key} and {@code
 * metadata.parameters} are unsigned. {@link MithrilCertificateChain#linksTo} used to accept a
 * same-epoch child chaining onto exactly those unsigned fields, so anyone holding the public
 * genesis certificate could substitute an attacker AVK with {@code k=1, m=1, phi_f=1.0} (the
 * lottery is won unconditionally at {@code phi_f == 1.0}) and forge a verifying chain. A child of a
 * genesis certificate must arrive via the signed next-epoch handoff, never same-epoch.
 */
final class Regression_con5_mithril_same_epoch_off_genesis_rejected {

  private static byte[] resource(String name) throws IOException {
    try (var in =
        Regression_con5_mithril_same_epoch_off_genesis_rejected.class.getResourceAsStream(
            "/mithril/" + name)) {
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

  /**
   * The CON-5 forgery shape: a same-epoch certificate whose {@code previous_hash} points at the
   * real genesis certificate and whose AVK/parameters equal the genesis certificate's (unsigned)
   * AVK/parameters. Before the fix this linked; now it must not — and the full chain must not
   * verify — without any STM work.
   */
  private static MithrilCertificate sameEpochChildOf(MithrilCertificate genesis) {
    return new MithrilCertificate(
        "forged-same-epoch-child",
        genesis.hash(),
        genesis.epoch(),
        genesis.protocolMessage(),
        genesis.signedMessage(),
        genesis.aggregateVerificationKeyHex(),
        genesis.multiSignatureHex(),
        "",
        genesis.parameters(),
        null);
  }

  @Test
  void sameEpochChildOfGenesisDoesNotLink() throws IOException {
    MithrilCertificate genesis = cert("real-preview-genesis-certificate.json");
    assertFalse(
        MithrilCertificateChain.linksTo(sameEpochChildOf(genesis), genesis),
        "a same-epoch child chains onto the genesis certificate's unsigned AVK/parameters");
  }

  @Test
  void verifyChainRejectsSameEpochChildOfGenesisBeforeStmVerification() throws IOException {
    MithrilCertificate genesis = cert("real-preview-genesis-certificate.json");
    MithrilStmVerifier.VERIFY_CALLS.set(0);
    assertFalse(
        MithrilCertificateChain.verifyChain(
            List.of(sameEpochChildOf(genesis), genesis), genesisVkey()));
    assertEquals(
        0L,
        MithrilStmVerifier.VERIFY_CALLS.get(),
        "the forged link must fail before invoking MithrilStmVerifier.verify");
  }

  @Test
  void epochPlusOneChildWithTheSignedHandoffStillLinks() throws IOException {
    // The real preview genesis certificate hands off to its own committee (its signed
    // next_aggregate_verification_key equals its AVK, and its parameters hash to the signed
    // next_protocol_parameters), so an epoch+1 child presenting exactly that handoff links: the
    // fix forbids only the same-epoch path onto unsigned fields, it is not a blanket refusal of
    // children of genesis.
    MithrilCertificate genesis = cert("real-preview-genesis-certificate.json");
    MithrilCertificate child =
        new MithrilCertificate(
            "signed-handoff-child",
            genesis.hash(),
            genesis.epoch() + 1,
            genesis.protocolMessage(),
            genesis.signedMessage(),
            genesis.aggregateVerificationKeyHex(),
            genesis.multiSignatureHex(),
            "",
            genesis.parameters(),
            null);
    assertTrue(
        MithrilCertificateChain.linksTo(child, genesis),
        "an epoch+1 child presenting the signed next-AVK/parameters must link");
  }

  @Test
  void epochPlusOneChildWithAnAttackerAvkDoesNotLink() throws IOException {
    // Epoch+1 with substituted AVK/parameters: the next-epoch branch demands the SIGNED
    // next_aggregate_verification_key / next_protocol_parameters, so attacker-chosen values do
    // not link — the gate moved to the signed handoff.
    MithrilCertificate genesis = cert("real-preview-genesis-certificate.json");
    MithrilCertificate child =
        new MithrilCertificate(
            "attacker-handoff-child",
            genesis.hash(),
            genesis.epoch() + 1,
            genesis.protocolMessage(),
            genesis.signedMessage(),
            "00",
            genesis.multiSignatureHex(),
            "",
            new MithrilCertificate.Parameters(1, 1, 1.0),
            null);
    assertFalse(
        MithrilCertificateChain.linksTo(child, genesis),
        "an epoch+1 child must present the signed next-AVK/parameters, not attacker values");
  }
}
