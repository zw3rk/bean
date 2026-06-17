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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * Decode real Preview Alonzo (TPraos) headers (M8.2). Fixtures are headers extracted verbatim from
 * the local synced Preview node's chunk 0 — block 0 (genesis, null prev-hash) and block 1 (a real
 * 32-byte prev-hash). Grounding includes the chain link: block 1's prev-hash must equal Blake2b-256
 * of block 0's full header bytes.
 */
final class TPraosHeaderTest {

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in = TPraosHeaderTest.class.getResourceAsStream("/header/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture /header/" + name + " not found");
      }
      return in.readAllBytes();
    }
  }

  @Test
  void decodesGenesisAlonzoHeaderFields() throws IOException {
    TPraosHeader h = TPraosHeader.decode(fixture("preview-alonzo-header.cbor"));
    assertEquals(0, h.blockNo());
    assertEquals(0, h.slot());
    assertTrue(h.prevHash().isEmpty(), "genesis header has a null prev-hash");
    assertEquals(32, h.issuerVkey().length);
    assertEquals(32, h.vrfVkey().length);
    // Two VRF certs (the TPraos signature vs Praos's one): draft-03 sizes — output 64, proof 80.
    assertEquals(64, h.nonceVrf().output().length);
    assertEquals(80, h.nonceVrf().proof().length);
    assertEquals(64, h.leaderVrf().output().length);
    assertEquals(80, h.leaderVrf().proof().length);
    assertEquals(4, h.blockBodySize(), "empty Alonzo body [[],[],{},[]] = 4 bytes");
    assertEquals(32, h.blockBodyHash().length);
    assertEquals(32, h.ocertHotVkey().length);
    assertEquals(0, h.ocertN());
    assertEquals(0, h.ocertKesPeriod());
    assertEquals(64, h.ocertSigma().length);
    // protocol_version read verbatim — on this forced-HF testnet it is NOT the era (Alonzo block).
    assertEquals(7, h.protocolMajor());
    assertEquals(2, h.protocolMinor());
    assertEquals(448, h.kesSignature().length, "Sum6KES signature is 448 bytes");
  }

  @Test
  void decodesNonGenesisPrevHashAndChainLinks() throws IOException {
    byte[] h0bytes = fixture("preview-alonzo-header.cbor");
    TPraosHeader h1 = TPraosHeader.decode(fixture("preview-alonzo-header-1.cbor"));
    assertEquals(1, h1.blockNo());
    assertEquals(20, h1.slot());
    assertTrue(h1.prevHash().isPresent(), "block 1 has a real prev-hash");
    assertEquals(32, h1.prevHash().get().length);
    // The chain link: block 1's prev-hash is Blake2b-256 of block 0's full header CBOR.
    assertArrayEquals(Blake2b.hash256(h0bytes), h1.prevHash().get());
  }

  @Test
  void rejectsNonTPraosHeaders() {
    // A bare int is not [header_body, kes_sig].
    assertThrows(IllegalArgumentException.class, () -> TPraosHeader.decode(new byte[] {0x01}));
    // A 10-field body is Praos, not TPraos.
    assertThrows(
        IllegalArgumentException.class,
        () -> TPraosHeader.decode(new byte[] {(byte) 0x82, (byte) 0x8a}));
  }

  @Test
  void protocolVersionIsNotTreatedAsAnEra() throws IOException {
    // Documents the trap: this Alonzo block's header says major 7 (would be "Babbage" on mainnet).
    TPraosHeader h = TPraosHeader.decode(fixture("preview-alonzo-header.cbor"));
    assertEquals(7, h.protocolMajor());
    assertFalse(h.protocolMajor() == 5 || h.protocolMajor() == 6, "not the mainnet Alonzo version");
  }
}
