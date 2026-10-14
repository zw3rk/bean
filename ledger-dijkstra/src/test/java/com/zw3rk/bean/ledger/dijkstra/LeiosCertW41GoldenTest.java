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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LF4, rc-2026w41 step 7c: upstream's Leios certificate golden {@code
 * libs/cardano-ledger-binary/golden/LeiosCertPV12.cbor} (cardano-ledger {@code 505fa722}, 53 bytes,
 * the same bytes as {@code LeiosCertPV13.cbor}) decodes with bean's certificate codec and verifies
 * with bean's BLS primitives ({@code reports/leios-w41-delta.md} §3.2, §7 row 7c).
 *
 * <p>How upstream built it ({@code libs/cardano-ledger-binary/test/Test/Cardano/Ledger/Binary/
 * GoldenSpec.hs:36-48} at {@code 505fa722}): the key {@code genKeyDSIGN (mkSeedFromBytes
 * (BS.replicate 32 0))}, a committee of one keyed seat of weight {@code 1 % 1}, the message {@code
 * "golden"}, seat 0's {@code signDSIGN () msg sk}, and {@code aggregateLeiosCert}. The encoder is
 * {@code EncCBOR LeiosCert} = {@code [signers, signature]} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/EncCBOR.hs:481-485}); the bitfield
 * is {@code ⌈n/8⌉} bytes, most significant bit first, and verification is {@code verifyLeiosCert}:
 * bitfield length, signer weight, then {@code verifyDSIGN} under the signers' aggregate key
 * (cardano-base {@code c1e1ed8d}, {@code
 * cardano-crypto-leios/src/Cardano/Crypto/Leios.hs:227-341}), with the signing tag {@code
 * BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_} ({@code
 * cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:261-263, :392-395}).
 *
 * <p>bean's {@code LeiosVoteTally.verify} runs the same steps over the 34-byte RB-hash preimage;
 * this golden signs {@code "golden"}, so the test runs those steps with that message: {@link
 * LeiosCert#bitfieldSizedFor}, {@link LeiosCert#voterIds}, {@link BlsVote#aggregatePublicKeys} and
 * {@link BlsVote#verifyDemoVote}. A second route rebuilds the bytes: bean signs {@code "golden"}
 * with the same key and encodes the certificate, and gets the golden byte for byte (a BLS signature
 * is deterministic).
 */
final class LeiosCertW41GoldenTest {

  /** {@code LeiosCertPV12.cbor} at {@code 505fa722} (§3.2 of the delta quotes the same hex). */
  private static final String GOLDEN_HEX =
      "8241805830b71cece5f014c266b1224e32c4489e8a4c04d893a59b76b36f540b7e1f8c579d7448feef86e5507a"
          + "4d68716b5ca44cbb";

  /**
   * The verification key of {@code genKeyDSIGN (mkSeedFromBytes (BS.replicate 32 0))}: the {@code
   * seatVKey} of {@code golden/LeiosSeatPV12.cbor} and of seat 1 of {@code
   * golden/LeiosCommitteePV12.cbor} at {@code 505fa722}.
   */
  private static final byte[] GOLDEN_VK =
      HexFormat.of()
          .parseHex(
              "af4c2167b8ac0c6f1857543df352634c835fabed918f075dcd94681d9967bbce70dffcc6662926f4"
                  + "e4df6610d898e7fa076f5a62c2f465fb45820bd129d28569d9b3be01069b8702a8f9fd293b5708"
                  + "31e7c68e1eba2caf11c63fd2b0edab0b7f");

  private static final byte[] MESSAGE = "golden".getBytes(StandardCharsets.US_ASCII);

  private static byte[] golden() {
    try (var in = LeiosCertW41GoldenTest.class.getResourceAsStream("/golden/LeiosCertPV12.cbor")) {
      if (in == null) {
        throw new IllegalStateException("missing test resource /golden/LeiosCertPV12.cbor");
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The vendored file is upstream's 53 bytes. */
  @Test
  void theVendoredGoldenIsUpstreams() {
    assertArrayEquals(HexFormat.of().parseHex(GOLDEN_HEX), golden());
  }

  /** (+) It decodes as {@code [h'80', sig48]} and re-encodes to the same bytes. */
  @Test
  void theGoldenDecodesAndRoundTrips() {
    LeiosCert cert = LeiosCert.decode(golden());
    assertArrayEquals(new byte[] {(byte) 0x80}, cert.signers(), "seat 0 set, MSB first");
    assertEquals(LeiosCert.SIGNATURE_SIZE, cert.aggregatedSignature().length);
    assertTrue(cert.bitfieldSizedFor(1), "⌈1/8⌉ = 1 byte for a committee of one");
    assertEquals(List.of(0), cert.voterIds(1));
    assertArrayEquals(golden(), cert.encode());
  }

  /** (+) It verifies under the signers' aggregate key over the message upstream signed. */
  @Test
  void theGoldenVerifies() {
    BigInteger sk = BlsVote.secretKeyFromIetfKeygen(new byte[32]);
    assertArrayEquals(GOLDEN_VK, BlsVote.publicKey(sk), "the GoldenSpec key from 32 zero bytes");
    LeiosCert cert = LeiosCert.decode(golden());
    byte[] aggregateKey =
        BlsVote.aggregatePublicKeys(cert.voterIds(1).stream().map(i -> GOLDEN_VK).toList());
    assertTrue(BlsVote.verifyDemoVote(aggregateKey, MESSAGE, cert.aggregatedSignature()));
  }

  /** Second route: bean signs the message with the same key and builds the golden byte for byte. */
  @Test
  void beanBuildsTheSameCertificate() {
    BigInteger sk = BlsVote.secretKeyFromIetfKeygen(new byte[32]);
    byte[] signature = BlsVote.signDemoVote(sk, MESSAGE);
    LeiosCert built =
        new LeiosCert(
            LeiosCert.bitfield(1, List.of(0)), BlsVote.aggregateSignatures(List.of(signature)));
    assertArrayEquals(golden(), built.encode());
  }

  /** (−) Another message, a flipped signature bit or a wrong committee size do not verify. */
  @Test
  void aChangedCertificateOrMessageDoesNotVerify() {
    LeiosCert cert = LeiosCert.decode(golden());
    byte[] key = BlsVote.aggregatePublicKeys(List.of(GOLDEN_VK));
    assertFalse(
        BlsVote.verifyDemoVote(
            key, "golden!".getBytes(StandardCharsets.US_ASCII), cert.aggregatedSignature()));
    byte[] flipped = Arrays.copyOf(cert.aggregatedSignature(), LeiosCert.SIGNATURE_SIZE);
    flipped[flipped.length - 1] ^= 0x01;
    assertFalse(BlsVote.verifyDemoVote(key, MESSAGE, flipped));
    assertFalse(cert.bitfieldSizedFor(9), "a committee of nine needs two bitfield bytes");
  }
}
