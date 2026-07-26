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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The immutable, JDK-only header observation seam over real Praos and TPraos header goldens.
 *
 * <p>The expected values are cross-checked against the node's established structural decoders so
 * introducing the seam cannot change the indexer's byte-level observations.
 */
final class HeaderFactsTest {

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in = HeaderFactsTest.class.getResourceAsStream("/header/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture /header/" + name + " not found");
      }
      return in.readAllBytes();
    }
  }

  @Test
  void observesTheRealConwayPraosGolden() throws IOException {
    byte[] raw = fixture("preview-conway-header.cbor");
    PraosHeader legacy = PraosHeader.decode(raw);

    HeaderFacts facts = HeaderFacts.decode(HeaderFacts.Era.CONWAY, raw);
    HeaderFacts byBlockArm = HeaderFacts.decodeBlockArm(7, raw);
    HeaderFacts byTelescopeIndex = HeaderFacts.decodeTelescopeIndex(6, raw);

    assertEquals(HeaderFacts.Era.CONWAY, facts.era());
    assertEquals(HeaderFacts.Era.CONWAY, byBlockArm.era());
    assertEquals(HeaderFacts.Era.CONWAY, byTelescopeIndex.era());
    assertEquals(4_288_243L, facts.blockNo());
    assertEquals(112_320_105L, facts.slot());
    assertEquals(legacy.protocolMajor(), facts.protocolMajor());
    assertEquals(legacy.protocolMinor(), facts.protocolMinor());
    assertArrayEquals(Blake2b.hash256(raw), facts.headerHash());
    assertArrayEquals(legacy.prevHash().orElseThrow(), facts.previousHash().orElseThrow());
    assertArrayEquals(legacy.blockBodyHash(), facts.blockBodyHash());
    assertArrayEquals(Blake2b.hash224(legacy.issuerVkey()), facts.issuerPoolId());

    HeaderFacts.PraosCrypto crypto = facts.praosCrypto().orElseThrow();
    assertArrayEquals(legacy.vrfVkey(), crypto.vrfVkey());
    assertArrayEquals(legacy.vrfResult().proof(), crypto.vrfProof());
    assertEquals(LeaderElection.leaderValue(legacy.vrfResult().output()), crypto.leaderNatural());
    assertEquals(
        new java.math.BigInteger(1, Nonce.fromVrfOutput(legacy.vrfResult().output()).value()),
        crypto.nonceNatural());
    assertArrayEquals(legacy.ocertHotVkey(), crypto.ocertHotVkey());
    assertEquals(legacy.ocertKesPeriod(), crypto.ocertKesPeriod());
    assertArrayEquals(legacy.ocertSigma(), crypto.ocertSigma());
  }

  @Test
  void observesTheRealAlonzoTPraosGolden() throws IOException {
    byte[] raw = fixture("preview-alonzo-header.cbor");
    TPraosHeader legacy = TPraosHeader.decode(raw);

    HeaderFacts facts = HeaderFacts.decode(HeaderFacts.Era.ALONZO, raw);

    assertEquals(HeaderFacts.Era.ALONZO, facts.era());
    assertEquals(0L, facts.blockNo());
    assertEquals(0L, facts.slot());
    assertEquals(7, facts.protocolMajor());
    assertEquals(2, facts.protocolMinor());
    assertTrue(facts.previousHash().isEmpty(), "the Preview genesis successor has no predecessor");
    assertArrayEquals(Blake2b.hash256(raw), facts.headerHash());
    assertArrayEquals(legacy.blockBodyHash(), facts.blockBodyHash());
    assertArrayEquals(Blake2b.hash224(legacy.issuerVkey()), facts.issuerPoolId());
    assertArrayEquals(Blake2b.hash224(legacy.issuerVkey()), HeaderFacts.issuerPoolId(5, raw));
    assertTrue(facts.praosCrypto().isEmpty(), "TPraos does not expose the Praos-only crypto view");
  }

  @Test
  void rejectsWrongEraMalformedTruncatedAndOversizedInputs() throws IOException {
    byte[] conway = fixture("preview-conway-header.cbor");
    byte[] alonzo = fixture("preview-alonzo-header.cbor");

    assertThrows(
        IllegalArgumentException.class, () -> HeaderFacts.decode(HeaderFacts.Era.ALONZO, conway));
    assertThrows(
        IllegalArgumentException.class, () -> HeaderFacts.decode(HeaderFacts.Era.CONWAY, alonzo));
    assertThrows(
        IllegalArgumentException.class,
        () -> HeaderFacts.decode(HeaderFacts.Era.CONWAY, new byte[] {0x01}));
    assertThrows(
        IllegalArgumentException.class,
        () -> HeaderFacts.decode(HeaderFacts.Era.CONWAY, Arrays.copyOf(conway, conway.length - 1)));
    byte[] trailing = Arrays.copyOf(conway, conway.length + 1);
    trailing[trailing.length - 1] = 0x00;
    assertThrows(
        IllegalArgumentException.class, () -> HeaderFacts.decode(HeaderFacts.Era.CONWAY, trailing));
    assertThrows(
        IllegalArgumentException.class,
        () -> HeaderFacts.decode(HeaderFacts.Era.ALONZO, Arrays.copyOf(alonzo, alonzo.length / 2)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            HeaderFacts.decode(HeaderFacts.Era.CONWAY, new byte[HeaderFacts.MAX_HEADER_BYTES + 1]));
  }

  @Test
  void constructorAndAccessorsDefensivelyOwnEveryByteArray() {
    byte[] previous = filled(32, 0x11);
    byte[] headerHash = filled(32, 0x22);
    byte[] bodyHash = filled(32, 0x33);
    byte[] issuerPoolId = filled(28, 0x44);
    byte[] vrfVkey = filled(32, 0x55);
    byte[] proof = filled(80, 0x66);
    byte[] hotVkey = filled(32, 0x77);
    byte[] sigma = filled(64, 0x78);
    HeaderFacts.PraosCrypto crypto =
        new HeaderFacts.PraosCrypto(
            vrfVkey, proof, java.math.BigInteger.ONE, java.math.BigInteger.TWO, hotVkey, 9L, sigma);
    HeaderFacts facts =
        new HeaderFacts(
            HeaderFacts.Era.CONWAY,
            1L,
            2L,
            Optional.of(previous),
            headerHash,
            bodyHash,
            issuerPoolId,
            9,
            0,
            Optional.of(crypto));

    previous[0] = 0;
    headerHash[0] = 0;
    bodyHash[0] = 0;
    issuerPoolId[0] = 0;
    vrfVkey[0] = 0;
    proof[0] = 0;
    hotVkey[0] = 0;
    sigma[0] = 0;
    assertNotEquals(0, facts.previousHash().orElseThrow()[0]);
    assertNotEquals(0, facts.headerHash()[0]);
    assertNotEquals(0, facts.blockBodyHash()[0]);
    assertNotEquals(0, facts.issuerPoolId()[0]);
    assertNotEquals(0, facts.praosCrypto().orElseThrow().vrfVkey()[0]);
    assertNotEquals(0, facts.praosCrypto().orElseThrow().vrfProof()[0]);
    assertNotEquals(0, facts.praosCrypto().orElseThrow().ocertHotVkey()[0]);
    assertNotEquals(0, facts.praosCrypto().orElseThrow().ocertSigma()[0]);

    byte[] leaked = facts.headerHash();
    leaked[0] = 0;
    byte[] leakedPrevious = facts.previousHash().orElseThrow();
    leakedPrevious[0] = 0;
    byte[] leakedProof = facts.praosCrypto().orElseThrow().vrfProof();
    leakedProof[0] = 0;
    facts.blockBodyHash()[0] = 0;
    facts.issuerPoolId()[0] = 0;
    facts.praosCrypto().orElseThrow().vrfVkey()[0] = 0;
    facts.praosCrypto().orElseThrow().ocertHotVkey()[0] = 0;
    facts.praosCrypto().orElseThrow().ocertSigma()[0] = 0;
    assertNotEquals(0, facts.headerHash()[0]);
    assertNotEquals(0, facts.previousHash().orElseThrow()[0]);
    assertNotEquals(0, facts.blockBodyHash()[0]);
    assertNotEquals(0, facts.issuerPoolId()[0]);
    assertNotEquals(0, facts.praosCrypto().orElseThrow().vrfVkey()[0]);
    assertNotEquals(0, facts.praosCrypto().orElseThrow().vrfProof()[0]);
    assertNotEquals(0, facts.praosCrypto().orElseThrow().ocertHotVkey()[0]);
    assertNotEquals(0, facts.praosCrypto().orElseThrow().ocertSigma()[0]);
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
