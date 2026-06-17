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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * Decode a real Preview Conway (Praos) header (M8.2/M8.3). Fixtures are a small real Conway block +
 * its header, extracted from a deep Preview chunk. The strong grounding: the Conway block's segwit
 * body hashes to the value its Praos header commits to.
 */
final class PraosHeaderTest {

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in = PraosHeaderTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture " + path + " not found");
      }
      return in.readAllBytes();
    }
  }

  @Test
  void decodesRealConwayHeaderFields() throws IOException {
    PraosHeader h = PraosHeader.decode(fixture("/header/preview-conway-header.cbor"));
    assertEquals(4_288_243, h.blockNo());
    assertEquals(112_320_105, h.slot());
    assertTrue(h.prevHash().isPresent(), "a deep-chain block has a real prev-hash");
    assertEquals(32, h.prevHash().get().length);
    assertEquals(32, h.issuerVkey().length);
    assertEquals(32, h.vrfVkey().length);
    // Praos: a SINGLE VRF result (vs TPraos's two certs) — draft-03 sizes.
    assertEquals(64, h.vrfResult().output().length);
    assertEquals(80, h.vrfResult().proof().length);
    assertEquals(32, h.blockBodyHash().length);
    assertEquals(32, h.ocertHotVkey().length);
    assertEquals(64, h.ocertSigma().length);
    assertEquals(448, h.kesSignature().length, "Sum6KES signature is 448 bytes");
  }

  @Test
  void conwayBlockBodyHashesToItsHeaderCommitment() throws IOException {
    SegwitBlock b = SegwitBlock.decode(fixture("/block/preview-conway-block.cbor"));
    assertEquals(7, b.blockArm(), "Conway is cardanoBlock arm 7");
    PraosHeader h = PraosHeader.decode(b.header());
    assertArrayEquals(h.blockBodyHash(), b.computedBodyHash());
  }

  @Test
  void rejectsATPraosHeader() throws IOException {
    // The real Alonzo header is 15-field TPraos — a Praos decode must reject it.
    assertThrows(
        IllegalArgumentException.class,
        () -> PraosHeader.decode(fixture("/header/preview-alonzo-header.cbor")));
  }
}
