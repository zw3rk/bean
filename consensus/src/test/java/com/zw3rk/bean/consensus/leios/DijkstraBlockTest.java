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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Decoding of a Leios-testnet <b>Ranking Block</b> (Dijkstra block arm 8). The golden fixture
 * {@code rb-81117-dijkstra.cbor} is a <b>real testnet RB</b> captured from {@code
 * leios-node.play.dev.cardano.org} (block 81117): a Praos header + the four Conway body segments +
 * the two Leios segments ({@code announced_eb}, {@code certificate}). Positive (real block, both
 * tag-24-wrapped and bare) + negative (wrong era arm, too few segments).
 */
final class DijkstraBlockTest {

  private static byte[] fixture() throws IOException {
    try (InputStream in =
        DijkstraBlockTest.class.getResourceAsStream("/leios/rb-81117-dijkstra.cbor")) {
      return in.readAllBytes();
    }
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  @Test
  void forgesAndValidatesADijkstraRankingBlock() {
    // M9/T0: bean forges a Dijkstra-arm-8 6-segment ranking block from the M3 producer crypto
    // (KES/VRF/opcert) and validates it through the decode path — DijkstraBlock.encode is the
    // inverse of DijkstraBlock.decode. Empty body + StrictMaybe-null leios_cert/peras_cert (the
    // shape every sampled live RB carried). Proves the 6-segment assembler + the body-hash binding.
    Sum6Kes.SignKey kesKey = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kesKey);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);

    long blockNo = 105_682L;
    long slot = 2_251_954L;
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, bytes(4, 32), vrf.secretKey());

    // Four Conway body segments (empty) + the two StrictMaybe-null Leios/Peras cert segments.
    byte[] bodies = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] wits = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] aux = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] invalid = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] leiosCert = new CborWriter().writeNull().toByteArray();
    byte[] perasCert = new CborWriter().writeNull().toByteArray();

    byte[] bodyHash =
        DijkstraBlock.bodyHash(List.of(bodies, wits, aux, invalid, leiosCert, perasCert));
    long bodySize =
        bodies.length
            + wits.length
            + aux.length
            + invalid.length
            + leiosCert.length
            + perasCert.length;

    // Praos header committing to the 6-segment body hash, KES-signed (the plain 10-field
    // header_body
    // — no EB announcement, which is freeze-gated and not needed for a null-cert RB).
    byte[] headerBody =
        BlockForge.headerBody(
            blockNo,
            slot,
            null,
            coldVkey,
            vrf.verificationKey(),
            cert,
            bodySize,
            bodyHash,
            opcert,
            12, // Dijkstra protocol-version major
            BlockForge.BEAN_PROTOCOL_MINOR);
    byte[] header = BlockForge.forgeHeader(headerBody, kesKey, 0);

    byte[] block = DijkstraBlock.encode(header, bodies, wits, aux, invalid, leiosCert, perasCert);

    DijkstraBlock rb = DijkstraBlock.decode(block);
    assertEquals(blockNo, rb.header().blockNo(), "block_no round-trips through forge+decode");
    assertEquals(slot, rb.header().slot(), "slot round-trips");
    assertEquals(0, rb.transactionCount(), "empty block");
    assertFalse(rb.carriesLeiosCert(), "leios_cert is StrictMaybe null");
    assertFalse(rb.carriesPerasCert(), "peras_cert is StrictMaybe null");
    assertTrue(rb.bodyHashValid(), "the forged Dijkstra block's body hash binds to its header");
  }

  @Test
  void forgedDijkstraBlockDecodesTag24Wrapped() {
    // The same forged block, in the #6.24(bstr) BlockFetch/disk wire form, still decodes +
    // validates.
    Sum6Kes.SignKey kesKey = Sum6Kes.genKey(bytes(7, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kesKey);
    byte[] coldSecret = bytes(8, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(9, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(3000, bytes(4, 32), vrf.secretKey());

    byte[] bodies = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] wits = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] aux = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] invalid = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] nullCert = new CborWriter().writeNull().toByteArray();
    byte[] bodyHash =
        DijkstraBlock.bodyHash(List.of(bodies, wits, aux, invalid, nullCert, nullCert));
    byte[] headerBody =
        BlockForge.headerBody(
            1L, 3000L, null, coldVkey, vrf.verificationKey(), cert, 0L, bodyHash, opcert, 12, 67);
    byte[] header = BlockForge.forgeHeader(headerBody, kesKey, 0);
    byte[] bare = DijkstraBlock.encode(header, bodies, wits, aux, invalid, nullCert, nullCert);

    byte[] wrapped = new CborWriter().writeTag(24).writeBytes(bare).toByteArray();
    DijkstraBlock rb = DijkstraBlock.decode(wrapped);
    assertEquals(3000, rb.header().slot());
    assertTrue(rb.bodyHashValid(), "tag-24-wrapped forged Dijkstra block validates");
  }

  @Test
  void decodesRealTestnetRankingBlock() throws IOException {
    DijkstraBlock rb = DijkstraBlock.decode(fixture());
    assertEquals(81117, rb.header().blockNo(), "block_no from the Praos header");
    assertEquals(1689116, rb.header().slot(), "slot from the Praos header");
    assertEquals(0, rb.transactionCount(), "block 81117 carries no transactions");
    // This golden is a real capture from the *superseded* play.dev prototype, whose no-cert form was
    // `leios_cert = []` (0x80): seg4 here is 0x80, seg5 (peras_cert) is nil (0xf6). (The testnet later
    // moved to the canonical `leios_certificate/ nil`, so bean now forges nil — #158.) The lenient
    // strictMaybe decoder maps both `[]` and nil to "no cert", so carriesLeiosCert() is false for
    // this legacy [] too. (The EB announcement is in the Praos header, not the body — see
    // DijkstraBlock Javadoc.)
    assertFalse(
        rb.leiosCert().isPresent(), "seg4 leios_cert is the legacy [] placeholder (no cert)");
    assertFalse(rb.perasCert().isPresent(), "seg5 peras_cert is nil (no cert)");
    // The keystone: bean's recomputed body hash matches the header's declared block_body_hash.
    assertTrue(rb.bodyHashValid(), "recomputed body hash matches the header");
  }

  @Test
  void decodesTheTag24WrappedForm() throws IOException {
    byte[] inner = fixture();
    CborWriter w = new CborWriter();
    w.writeTag(24).writeBytes(inner); // #6.24(bstr) — the on-the-wire BlockFetch form
    DijkstraBlock rb = DijkstraBlock.decode(w.toByteArray());
    assertEquals(81117, rb.header().blockNo());
    assertTrue(rb.bodyHashValid());
  }

  @Test
  void rejectsNonDijkstraEraArm() {
    // [7, [ [] ]] — a Conway (arm 7) block; DijkstraBlock must refuse it.
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(7).writeArrayHeader(1).writeArrayHeader(0);
    assertThrows(IllegalArgumentException.class, () -> DijkstraBlock.decode(w.toByteArray()));
  }

  @Test
  void rejectsTooFewSegments() {
    // [8, [ [], [] ]] — Dijkstra arm but only two body segments (needs six).
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(8).writeArrayHeader(2).writeArrayHeader(0).writeArrayHeader(0);
    assertThrows(IllegalArgumentException.class, () -> DijkstraBlock.decode(w.toByteArray()));
  }
}
