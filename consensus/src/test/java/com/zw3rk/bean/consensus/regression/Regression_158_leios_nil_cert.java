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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #158 — a bean-forged no-Endorser-Block Dijkstra ranking block must emit its {@code
 * leios_certificate} body segment as the <b>canonical {@code nil} ({@code 0xf6})</b>, NOT the empty
 * CBOR array {@code []} ({@code 0x80}).
 *
 * <p><b>Root cause.</b> On the live magic-164 Leios testnet the Dijkstra block body's
 * {@code leios_certificate} field is, per the authoritative {@code dijkstra.cddl}
 * ({@code cardano-ledger@leios-prototype}), {@code leios_certificate : leios_certificate/ nil}.
 * The stock node encodes it with cborg's {@code encodeNullStrictMaybe encodeLeiosCert} — so a
 * <em>no-cert</em> ranking block serializes the field as CBOR {@code null} ({@code 0xf6}), and a
 * real {@code leios_certificate} is a populated {@code [signers, aggregated_signature]} array. bean
 * instead emitted the empty array {@code []} ({@code 0x80}) — a placeholder that only existed on the
 * <em>superseded</em> {@code leios-node.play.dev.cardano.org} prototype (the {@code leios_cert = []}
 * form of #125). Consequences of the {@code []} divergence on the Leios testnet:
 *
 * <ul>
 *   <li><b>Explorer mis-flag.</b> An explorer (and any decoder that treats only {@code nil} as absent)
 *       reads bean's {@code []} as a <em>present</em> certificate, so it marks bean's RBs {@code
 *       has_leios_cert=true} while real-SPO no-cert RBs (which emit {@code nil}) are {@code false}.
 *       Verified live (2026-07-05, the testnet explorer's block API): real-SPO no-cert RB #134985
 *       ({@code Pool-563b55bc…}) ⇒ {@code has_leios_cert=false}; bean's no-cert RB #134982
 *       ({@code Pool-49ce724c…} = BEAN1) ⇒ {@code has_leios_cert=true}.
 *   <li><b>Latent adoption hazard.</b> A canonical node decoding {@code leios_certificate} with
 *       {@code decodeNullStrictMaybe decodeLeiosCert} routes a non-{@code nil} value to
 *       {@code decodeLeiosCert}, which requires a populated array; the empty array {@code []} is not
 *       a valid certificate and is rejected. Emitting {@code nil} is byte-identical to every
 *       real-SPO no-cert RB and can never be misread as a certificate.
 * </ul>
 *
 * <p>This pins that a bean-forged no-cert arm-8 ranking block emits {@code leios_cert = nil} ({@code
 * 0xf6}) and {@code peras_cert = nil} ({@code 0xf6}), that the value round-trips as "no cert" with a
 * valid body hash, and (negative) that the old {@code []} form is both mis-flagged as present and
 * unparseable as a {@code leios_certificate}. See {@code lode/research/leios/testnet-wire.md}.
 */
final class Regression_158_leios_nil_cert {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview
  private static final int CBOR_NIL = 0xF6;
  private static final int CBOR_EMPTY_ARRAY = 0x80;

  private static byte[] bytes(int seed, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (seed + i);
    }
    return a;
  }

  private static ForgeLoop freshLoop(Path dir, int protocolMajor) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(
        chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, protocolMajor, 0);
  }

  /** The arm-8 ranking block's body segments: {@code [8, [header, seg0..seg5]]} → seg0..seg5. */
  private static List<byte[]> bodySegments(byte[] cardanoBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(cardanoBlock));
    r.readArrayHeader(); // [arm, block]
    r.readUInt(); // arm 8
    long n = r.readArrayHeader(); // [header, seg0..seg5]
    r.readRawItem(); // skip header
    byte[][] segs = new byte[(int) n - 1][];
    for (int i = 0; i < n - 1; i++) {
      segs[i] = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    }
    return List.of(segs);
  }

  /**
   * An explorer-style "is a certificate present?" predicate: a {@code leios_certificate} field is
   * absent iff it is CBOR {@code nil} ({@code 0xf6}). This is exactly the semantics that flagged
   * bean's {@code []} as {@code has_leios_cert=true} (#158).
   */
  private static boolean readsAsPresentCert(byte[] segment) {
    return !(segment.length == 1 && (segment[0] & 0xFF) == CBOR_NIL);
  }

  @Test
  void forgedNoCertLeiosSegmentIsCanonicalNil(@TempDir Path dir) throws IOException {
    // Forge an empty (no-EB) arm-8 Dijkstra ranking block — the common case bean forges on the net.
    ForgeLoop loop = freshLoop(dir, Era.DIJKSTRA.protocolMajorLow());
    Ratio one = Ratio.of(1, 1); // f = sigma = 1 ⇒ leads every slot
    ForgeLoop.Forged forged = loop.forgeSlot(12_345, bytes(4, 32), one, one).orElseThrow();
    byte[] cardanoBlock = forged.block();

    List<byte[]> segs = bodySegments(cardanoBlock); // [tx_bodies, wits, aux, invalid, leios, peras]
    byte[] leiosCert = segs.get(4);
    byte[] perasCert = segs.get(5);

    // leios_cert MUST be the canonical testnet `leios_certificate/ nil` no-cert form: CBOR null
    // (0xf6) — byte-identical to a real magic-164 no-cert RB. NOT the old play.dev [] (0x80).
    assertArrayEquals(
        new byte[] {(byte) CBOR_NIL},
        leiosCert,
        "leios_cert is the canonical nil (0xf6), not the play.dev empty-array [] (0x80)");
    // peras_cert stays nil (0xf6), as on every observed magic-164 RB.
    assertArrayEquals(new byte[] {(byte) CBOR_NIL}, perasCert, "peras_cert is nil (0xf6)");

    // An explorer-style decoder now reads bean's RB as NO cert (clearing the #158 false-positive).
    assertFalse(
        readsAsPresentCert(leiosCert), "nil leios_cert reads as has_leios_cert=false (like real SPOs)");

    // Round-trips: decode sees no cert and the forged header's block_body_hash binds these bytes.
    DijkstraBlock rb = DijkstraBlock.decode(cardanoBlock);
    assertFalse(rb.carriesLeiosCert(), "a nil leios_cert segment carries no certificate");
    assertFalse(rb.carriesPerasCert(), "a nil peras_cert segment carries no certificate");
    assertTrue(rb.bodyHashValid(), "the body hash binds the nil leios_cert + nil peras_cert");
  }

  @Test
  void oldEmptyArrayFormIsMisflaggedAndNotAValidCertificate() {
    // Negative: the superseded play.dev [] (0x80) form is exactly what #158 must never regress to.
    byte[] emptyArray = {(byte) CBOR_EMPTY_ARRAY};
    byte[] nil = {(byte) CBOR_NIL};

    // (1) An explorer-style decoder mis-reads [] as a PRESENT certificate (has_leios_cert=true),
    // while nil is correctly absent — the exact divergence #158 fixes.
    assertTrue(readsAsPresentCert(emptyArray), "[] is mis-flagged as a present cert (the #158 bug)");
    assertFalse(readsAsPresentCert(nil), "nil is correctly read as no cert");

    // (2) A stock node routes a non-nil leios_certificate to the cert decoder; the empty array is
    // not a valid certificate (a real cert is a populated array), so it is rejected — whereas nil is
    // cleanly "no cert". This is the latent adoption hazard of the [] form.
    assertThrows(
        RuntimeException.class,
        () -> LeiosCertificate.decode(emptyArray),
        "the empty array [] is not a decodable leios_certificate");
  }
}
