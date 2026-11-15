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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (review finding <b>D-HDRARITY</b>): both live Praos header decoders — the network
 * {@link BlockHeader#decodeConway} / {@link BlockHeader#decodeDijkstra} and {@link HeaderValidator}
 * — discarded every CBOR array arity inside the header. A slot leader could append a field inside
 * the KES-signed {@code header_body} (or inside {@code operational_cert} / {@code
 * protocol_version}, or after the KES signature); the ocert, KES and VRF checks all still pass,
 * bean read the leading fields positionally and adopted a header every upstream node refuses.
 *
 * <p><b>The upstream rule</b> (the running decoders, not the CDDL):
 *
 * <ul>
 *   <li>{@code header = [header_body, kes_signature]} — {@code decodeRecordNamed "HeaderRaw" (const
 *       2)} (cardano-ledger {@code a8202cd7f3}, {@code
 *       libs/cardano-protocol/.../Praos/BlockHeader.hs: 223-226}); ouroboros-consensus-leios {@code
 *       RecD HeaderRaw}.
 *   <li>{@code header_body} — exactly 10 fields ({@code decodeRecordNamed "HeaderBody" (const 10)},
 *       {@code Praos/BlockHeader.hs:204-206}), or 10 / 12 in the Leios consensus decoder ({@code
 *       case len of 10 -> SNothing; 12 -> SJust …; _ -> fail}, ouroboros-consensus-leios {@code
 *       Protocol/Praos/Header.hs:253-270}).
 *   <li>{@code operational_cert} — {@code CBORGroup}, i.e. {@code decodeRecordNamed} of exactly 4.
 *   <li>{@code protocol_version} — {@code CBORGroup ProtVer}, exactly 2.
 *   <li>{@code vrf_cert} — {@code CertifiedVRF}: {@code decodeRecordNamed … (const 2)} / {@code
 *       enforceSize 2}.
 * </ul>
 *
 * <p>{@code decodeRecordNamed} accepts a definite array of exactly N <em>or</em> an indefinite one
 * holding exactly N items then a break, so the fix accepts both forms (a (+) case below pins the
 * indefinite one): the union of the upstream decoders, never stricter than any of them.
 */
final class Regression_d_hdrarity_praos_header_exact_arity {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview
  private static final long SLOT = 5000;
  private static final int INDEFINITE = -1;

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static final Sum6Kes.SignKey KES = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
  private static final byte[] COLD_SECRET = bytes(2, Ed25519.SECRET_KEY_SIZE);
  private static final Vrf.KeyPair VRF = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
  private static final byte[] NONCE = bytes(4, 32);

  // ───────────────────────── hand-assembled header with controllable arity ─────────────────────

  private static byte[] enc(java.util.function.Consumer<CborWriter> item) {
    CborWriter w = new CborWriter();
    item.accept(w);
    return w.toByteArray();
  }

  /**
   * An array of {@code items}, declared as {@code declared} ({@link #INDEFINITE} for 0x9f…0xff).
   */
  private static byte[] array(long declared, List<byte[]> items) {
    CborWriter w = new CborWriter();
    if (declared == INDEFINITE) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(declared);
    }
    items.forEach(w::writeEncoded);
    if (declared == INDEFINITE) {
      w.writeBreak();
    }
    return w.toByteArray();
  }

  private static List<byte[]> with(List<byte[]> base, byte[]... extra) {
    List<byte[]> out = new ArrayList<>(base);
    out.addAll(List.of(extra));
    return out;
  }

  private static final byte[] EXTRA = enc(w -> w.writeUInt(7));

  private static List<byte[]> vrfCertItems() {
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(SLOT, NONCE, VRF.secretKey());
    return List.of(enc(w -> w.writeBytes(cert.output())), enc(w -> w.writeBytes(cert.proof())));
  }

  private static List<byte[]> ocertItems() {
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, Sum6Kes.verificationKey(KES), 0, 0);
    return List.of(
        enc(w -> w.writeBytes(opcert.hotKesVKey())),
        enc(w -> w.writeUInt(opcert.counter())),
        enc(w -> w.writeUInt(opcert.kesPeriod())),
        enc(w -> w.writeBytes(opcert.coldSignature())));
  }

  private static final List<byte[]> PROTOCOL_VERSION =
      List.of(enc(w -> w.writeUInt(10)), enc(w -> w.writeUInt(0)));

  /** The ten Praos header_body fields, with fields 5/8/9 given as already-encoded records. */
  private static List<byte[]> fields(byte[] vrfCert, byte[] ocert, byte[] protocolVersion) {
    return List.of(
        enc(w -> w.writeUInt(1)), // 0 block_number
        enc(w -> w.writeUInt(SLOT)), // 1 slot
        enc(CborWriter::writeNull), // 2 prev_hash (genesis successor)
        enc(w -> w.writeBytes(Ed25519.derivePublicKey(COLD_SECRET))), // 3 issuer_vkey
        enc(w -> w.writeBytes(VRF.verificationKey())), // 4 vrf_vkey
        vrfCert, // 5 vrf_result
        enc(w -> w.writeUInt(4)), // 6 block_body_size
        enc(w -> w.writeBytes(bytes(0, 32))), // 7 block_body_hash
        ocert, // 8 operational_cert
        protocolVersion); // 9 protocol_version
  }

  private static List<byte[]> tenFields() {
    return fields(array(2, vrfCertItems()), array(4, ocertItems()), array(2, PROTOCOL_VERSION));
  }

  private static final List<byte[]> LEIOS_EXTENSION =
      List.of(enc(w -> w.writeBool(false)), enc(CborWriter::writeNull));

  /** KES-sign {@code headerBody} and wrap as an array of {@code outer} arity. */
  private static byte[] signed(byte[] headerBody, long outer, byte[]... afterSignature) {
    byte[] sig = enc(w -> w.writeBytes(Sum6Kes.sign(KES, 0, headerBody)));
    List<byte[]> items = new ArrayList<>(List.of(headerBody, sig));
    items.addAll(List.of(afterSignature));
    return array(outer, items);
  }

  /**
   * As {@link #signed}, but KES-signs {@code signedBody}, the canonical re-encoding upstream signs
   * ({@code serialize'}, M5), while carrying the non-canonical {@code wireBody} on the wire.
   */
  private static byte[] signedOver(byte[] wireBody, byte[] signedBody, long outer) {
    byte[] sig = enc(w -> w.writeBytes(Sum6Kes.sign(KES, 0, signedBody)));
    return array(outer, List.of(wireBody, sig));
  }

  private static boolean verifies(byte[] header) {
    return HeaderValidator.verify(header, NONCE, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD);
  }

  /** A header both decoders refuse: the validator says false, the network decoder throws. */
  private static void assertRefused(byte[] header, String why) {
    assertFalse(verifies(header), "HeaderValidator must refuse " + why);
    assertThrows(
        RuntimeException.class,
        () -> BlockHeader.decodeConway(header),
        "BlockHeader.decodeConway must refuse " + why);
    assertThrows(
        RuntimeException.class,
        () -> BlockHeader.decodeDijkstra(header),
        "BlockHeader.decodeDijkstra must refuse " + why);
  }

  /** A header both decoders accept, fully verified (f = 1 ⇒ always a leader). */
  private static void assertAccepted(byte[] header, String what) {
    assertTrue(verifies(header), "HeaderValidator must accept " + what);
    BlockHeader decoded = assertDoesNotThrow(() -> BlockHeader.decodeConway(header), what);
    assertEquals(SLOT, decoded.slot());
    assertEquals(1, decoded.blockNo());
    assertDoesNotThrow(() -> BlockHeader.decodeDijkstra(header), what);
  }

  // ───────────────────────────────────── (−) wrong arity ─────────────────────────────────────

  @Test
  void anElevenFieldHeaderBodyIsRefused() {
    // The finding's exact attack: a field appended inside the KES-signed region.
    assertRefused(signed(array(11, with(tenFields(), EXTRA)), 2), "an 11-field header_body");
  }

  @Test
  void aThirteenFieldHeaderBodyIsRefused() {
    List<byte[]> twelve = with(tenFields(), LEIOS_EXTENSION.toArray(byte[][]::new));
    assertRefused(signed(array(13, with(twelve, EXTRA)), 2), "a 13-field header_body");
  }

  @Test
  void aThreeElementProtocolVersionIsRefused() {
    byte[] body =
        array(
            10,
            fields(
                array(2, vrfCertItems()),
                array(4, ocertItems()),
                array(3, with(PROTOCOL_VERSION, EXTRA))));
    assertRefused(signed(body, 2), "a 3-element protocol_version");
  }

  @Test
  void aFiveElementOperationalCertIsRefused() {
    byte[] body =
        array(
            10,
            fields(
                array(2, vrfCertItems()),
                array(5, with(ocertItems(), EXTRA)),
                array(2, PROTOCOL_VERSION)));
    assertRefused(signed(body, 2), "a 5-element operational_cert");
  }

  @Test
  void aThreeElementVrfCertIsRefused() {
    byte[] body =
        array(
            10,
            fields(
                array(3, with(vrfCertItems(), EXTRA)),
                array(4, ocertItems()),
                array(2, PROTOCOL_VERSION)));
    assertRefused(signed(body, 2), "a 3-element vrf_cert");
  }

  @Test
  void aThreeElementHeaderIsRefused() {
    assertRefused(signed(array(10, tenFields()), 3, EXTRA), "[header_body, kes_signature, extra]");
  }

  @Test
  void anIndefiniteHeaderBodyWithAnExtraFieldIsRefused() {
    assertRefused(
        signed(array(INDEFINITE, with(tenFields(), EXTRA)), 2),
        "an indefinite header_body carrying 11 fields");
  }

  // ──────────────────────────────── (+) every accepted shape ─────────────────────────────────

  @Test
  void theTenFieldPraosHeaderIsAccepted() {
    assertAccepted(signed(array(10, tenFields()), 2), "the 10-field Praos header");
  }

  @Test
  void theTwelveFieldLeiosHeaderIsAccepted() {
    byte[] body = array(12, with(tenFields(), LEIOS_EXTENSION.toArray(byte[][]::new)));
    assertAccepted(signed(body, 2), "the 12-field Leios header");
  }

  @Test
  void bothBlockForgeEncodersStillProduceAcceptedHeaders() {
    // bean's own forge output — both generations — must keep verifying (no self-rejection).
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(SLOT, NONCE, VRF.secretKey());
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, Sum6Kes.verificationKey(KES), 0, 0);
    byte[] coldVkey = Ed25519.derivePublicKey(COLD_SECRET);
    byte[] v1 =
        BlockForge.headerBody(
            1, SLOT, null, coldVkey, VRF.verificationKey(), cert, 4, bytes(0, 32), opcert, 10, 0);
    byte[] v2 =
        BlockForge.headerBodyV2(
            1,
            SLOT,
            null,
            coldVkey,
            VRF.verificationKey(),
            cert,
            4,
            bytes(0, 32),
            opcert,
            10,
            0,
            false,
            java.util.Optional.empty());
    assertAccepted(BlockForge.forgeHeader(v1, KES, 0), "BlockForge.headerBody");
    assertAccepted(BlockForge.forgeHeader(v2, KES, 0), "BlockForge.headerBodyV2");
  }

  @Test
  void indefiniteLengthRecordsWithTheRightCountAreAccepted() {
    // decodeRecordNamed (cardano-ledger's HeaderRaw / HeaderBody / CBORGroup) accepts the
    // indefinite
    // form with exactly N items. vrf_result is the exception: below decoder version 12 it is
    // `enforceSize "CertifiedVRF" 2`, a definite array only (DecCBOR.hs:632-644), so it stays
    // definite here; the indefinite record and the indefinite 12-field body are refused (the Leios
    // node's header_body decoder is definite-only, Protocol/Praos/Header.hs:250-266).
    byte[] body =
        array(
            INDEFINITE,
            fields(
                array(2, vrfCertItems()),
                array(INDEFINITE, ocertItems()),
                array(INDEFINITE, PROTOCOL_VERSION)));
    // An indefinite outer header is `decodeRecordNamed` for the ledger's Conway Praos.Header; the
    // Leios node's RecD form for Dijkstra takes only `82 body sig` or `9f ff body sig`.
    // Upstream signs the canonical (definite) re-encoding of the decoded body, not these wire
    // bytes (M5), so the signature covers that form.
    byte[] indefiniteOuter = signedOver(body, array(10, tenFields()), INDEFINITE);
    assertTrue(verifies(indefiniteOuter), "indefinite records of the right arity");
    assertEquals(SLOT, assertDoesNotThrow(() -> BlockHeader.decodeConway(indefiniteOuter)).slot());
    assertThrows(RuntimeException.class, () -> BlockHeader.decodeDijkstra(indefiniteOuter));
    byte[] indefiniteVrf =
        array(
            INDEFINITE,
            fields(
                array(INDEFINITE, vrfCertItems()),
                array(INDEFINITE, ocertItems()),
                array(INDEFINITE, PROTOCOL_VERSION)));
    assertRefused(signed(indefiniteVrf, INDEFINITE), "an indefinite vrf_result at version 9");
    byte[] twelve = array(INDEFINITE, with(tenFields(), LEIOS_EXTENSION.toArray(byte[][]::new)));
    assertRefused(signed(twelve, 2), "an indefinite 12-field header_body");
  }

  // ─────────────────────────── (+) every real header still decodes ───────────────────────────

  private static byte[] resource(String path) throws IOException {
    try (InputStream in =
        Regression_d_hdrarity_praos_header_exact_arity.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + path);
      }
      return in.readAllBytes();
    }
  }

  private static void assertRealHeaderDecodes(byte[] header, String what) {
    assertTrue(HeaderValidator.isWellFormed(header), what + " must stay well-formed");
    assertDoesNotThrow(() -> BlockHeader.decodeConway(header), what);
    assertDoesNotThrow(() -> BlockHeader.decodeDijkstra(header), what);
  }

  @Test
  void everyRealHeaderFixtureStillDecodes() throws IOException {
    // Bare [header_body, kes_signature]: the Preview Conway header and both magic-164 generations.
    for (String bare :
        List.of(
            "/header/preview-conway-header.cbor",
            "/leios/header-dijkstra-10field.cbor",
            "/leios/header-dijkstra-12field.cbor")) {
      assertRealHeaderDecodes(resource(bare), bare);
    }
    // The ns8-wrapped ChainSync form of the 12-field generation.
    BlockHeader ns8 = BlockHeader.decode(resource("/leios/header-dijkstra-12field-ns8.cbor"));
    assertTrue(ns8.isDijkstra() && ns8.hasLeiosHeaderExtension());
    assertRealHeaderDecodes(ns8.rawHeader(), "the ns8 12-field header");
    // Real blocks: a Preview Conway block and a magic-164 Dijkstra ranking block.
    for (String block :
        List.of("/block/preview-conway-block.cbor", "/leios/rb-81117-dijkstra.cbor")) {
      BlockView view = BlockView.decode(resource(block));
      assertTrue(view.header() != null, block + " must parse its header");
      assertRealHeaderDecodes(view.headerCbor(), block);
    }
  }
}
