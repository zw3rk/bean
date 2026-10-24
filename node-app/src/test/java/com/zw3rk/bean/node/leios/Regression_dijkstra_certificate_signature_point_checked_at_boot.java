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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.crypto.sodium.Bls12381;
import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Haskell block-body decoder refuses a Dijkstra {@code leios_certificate} whose 48-byte
 * signature is not a compressed point of BLS12-381 G1 ({@code rawDecodeFixedSized} runs {@code
 * blsUncompress}, cardano-base {@code fbfb3f05d}, {@code
 * cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:467-480} and {@code
 * EllipticCurve/BLS12_381/Internal.hs:949-963}). {@code ledger-conway} cannot link the BLS backend,
 * so {@link LeiosPopVerifier#installProcessWide()} installs the check at boot; this test drives the
 * real backend through the admission decoder {@link ConwayShapedBody#of}. Blocks are hand-built;
 * the zero-transaction shape is the one no fold census ever flags.
 */
final class Regression_dijkstra_certificate_signature_point_checked_at_boot {

  /** The compressed G1 generator (the standard BLS12-381 constant). */
  private static final byte[] GENERATOR =
      HexFormat.of()
          .parseHex(
              "97f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb");

  @BeforeEach
  void boot() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    DijkstraCertificateSlots.resetForTesting();
    LeiosPopVerifier.installProcessWide();
  }

  @AfterEach
  void unwire() {
    LeiosPrototype.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
  }

  private static byte[] infinity() {
    byte[] point = new byte[48];
    point[0] = (byte) 0xc0;
    return point;
  }

  private static ConwayShapedBodyResult decode(byte[] signature) {
    byte[] cert =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(new byte[4])
            .writeBytes(signature)
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(0)
            .writeEncoded(cert)
            .writeNull()
            .toByteArray();
    BlockView view =
        new BlockView(BlockView.DIJKSTRA_BLOCK, null, new byte[0], List.of(body), new byte[0]);
    return new ConwayShapedBodyResult(ConwayShapedBody.of(view).transactions().size());
  }

  private record ConwayShapedBodyResult(int transactions) {}

  /** (-) 48 bytes that are not a G1 point: upstream refuses the block, so bean must too. */
  @Test
  void aSignatureThatIsNotAG1PointIsRefused() {
    byte[] notAPoint = new byte[48];
    Arrays.fill(notAPoint, (byte) 0x5a);
    assertThrows(IllegalStateException.class, () -> decode(notAPoint));
    assertThrows(IllegalStateException.class, () -> decode(new byte[48]));
  }

  /** Compressed x = 4: {@code x^3 + 4 = 68} is a square, so the point is on the curve E(Fp). */
  private static final byte[] ON_CURVE_NOT_IN_SUBGROUP = compressedSmallX(4);

  /** Compressed x = 1: {@code x^3 + 4 = 5} is not a square mod p, so no point has this x. */
  private static final byte[] NOT_ON_CURVE = compressedSmallX(1);

  private static byte[] compressedSmallX(int x) {
    byte[] point = new byte[48];
    point[0] = (byte) 0x80; // compressed, finite, y sign clear
    point[47] = (byte) x;
    return point;
  }

  /**
   * (-) A point on the curve but outside the prime-order subgroup, and an x that is on no curve
   * point: both are refused through the admission decoder, each for its own backend reason (the
   * cofactor point passes {@code blst}'s uncompress and fails the subgroup test).
   */
  @Test
  void anOffSubgroupPointAndAnOffCurveXAreRefusedForTheirOwnReason() {
    var subgroup =
        assertThrows(
            IllegalArgumentException.class, () -> Bls12381.g1Uncompress(ON_CURVE_NOT_IN_SUBGROUP));
    assertTrue(subgroup.getMessage().contains("not in subgroup"), subgroup.getMessage());
    var offCurve =
        assertThrows(IllegalArgumentException.class, () -> Bls12381.g1Uncompress(NOT_ON_CURVE));
    assertTrue(offCurve.getMessage().contains("uncompress failed"), offCurve.getMessage());
    assertThrows(IllegalStateException.class, () -> decode(ON_CURVE_NOT_IN_SUBGROUP));
    assertThrows(IllegalStateException.class, () -> decode(NOT_ON_CURVE));
  }

  /** (-) A bad point is {@code false}: the backend's {@code IllegalArgumentException}. */
  @Test
  void aBadPointIsNotAG1Point() {
    assertFalse(
        LeiosPopVerifier.isG1Point(
            new byte[48],
            b -> {
              throw new IllegalArgumentException("bad point");
            }));
  }

  /** (+) A backend fault is not a verdict on the point: it propagates and is not "not G1". */
  @Test
  void aBackendFaultPropagatesAndIsNotReportedAsABadPoint() {
    assertThrows(
        IllegalStateException.class,
        () ->
            LeiosPopVerifier.isG1Point(
                GENERATOR,
                b -> {
                  throw new IllegalStateException("backend fault");
                }));
    assertTrue(LeiosPopVerifier.isG1Point(GENERATOR));
  }

  /** (+) The point at infinity and the generator decode: upstream admits both. */
  @Test
  void theIdentityAndTheGeneratorDecode() {
    assertEquals(0, decode(infinity()).transactions());
    assertEquals(0, decode(GENERATOR).transactions());
  }

  /** (+) The boot wiring leaves the check installed, as it does the proof verifier. */
  @Test
  void installProcessWideInstallsTheSignaturePointCheck() {
    assertNotNull(DijkstraCertificateSlots.installed());
  }
}
