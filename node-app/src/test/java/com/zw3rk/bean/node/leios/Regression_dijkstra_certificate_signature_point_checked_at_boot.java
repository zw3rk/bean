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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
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
    LeiosPrototype.arm(LeiosPrototype.W36);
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
