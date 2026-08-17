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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression #167 / LX1 — the Dijkstra {@code header_body} 10→12-field change (cardano-ledger #5889
 * "Fix Dijkstra CDDL for Leios changes to header_body" + ouroboros-consensus #2102 "Update Praos
 * header encoding"). After {@code protocol_version} the {@code header_body} gains two trailing
 * fields — {@code leios_certified : bool} then {@code leios_announcement : [announced_eb(hash32),
 * announced_eb_size(uint32)] / nil} — era-unconditional for Dijkstra. Both upstreams keep the
 * 10-field form backwards-compatible by array length (10 ⇒ no Leios ext, 12 ⇒ present); the two new
 * fields are part of the KES-signed {@code header_body}, so they change the header hash.
 *
 * <p>This pins the <b>safe-prep</b> contract:
 *
 * <ul>
 *   <li>(a) the decoder accepts BOTH the live-testnet 10-field header AND the #2102 12-field
 *       golden;
 *   <li>(b) the 12-field {@code header_body} re-encodes byte-exact vs the #2102 golden;
 *   <li>(c) FLAG OFF (the default): a forged Dijkstra header is a 10-field header, byte-identical
 *       to today's live forge — no regression;
 *   <li>(d) FLAG ON: a forged Dijkstra header is a 12-field header ({@code leios_certified =
 *       false}, {@code leios_announcement = nil} ⇒ trailing {@code 0xf4 0xf6}); the two new fields
 *       are in the KES-signed bytes (a valid Praos header) and the header hash differs from the
 *       10-field forge.
 * </ul>
 *
 * <p>Goldens: {@code header-dijkstra-10field.cbor} (the live testnet {@code rb-81117}
 * ranking-block header) and {@code header-dijkstra-12field*.cbor} (ported from the
 * ouroboros-consensus #2102
 * {@code CardanoNodeToNodeVersion2/Header_Dijkstra} golden — {@code leios_certified = true}, a
 * present {@code leios_announcement = [hash32, 123]}).
 */
final class Regression_167_dijkstra_header_body_12field {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview
  private static final int DIJKSTRA_MAJOR = 12; // Era.DIJKSTRA selects the arm-8 Leios forge path

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in =
        Regression_167_dijkstra_header_body_12field.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture " + path + " not found");
      }
      return in.readAllBytes();
    }
  }

  // ---- (a) the decoder accepts BOTH 10-field and 12-field Dijkstra headers
  // ------------------------

  @Test
  void decodesBothTheOld10FieldAndTheNew12FieldDijkstraHeader() throws IOException {
    // 10-field — the live testnet rb-81117 ranking-block header. No Leios extension.
    PraosHeader h10 = PraosHeader.decode(fixture("/leios/header-dijkstra-10field.cbor"));
    assertEquals(448, h10.kesSignature().length, "Sum6KES signature is 448 bytes");
    assertFalse(h10.leiosCertified(), "10-field header has no leios_certified (default false)");
    assertTrue(h10.leiosAnnouncement().isEmpty(), "10-field header has no leios_announcement");

    // 12-field — the ouroboros-consensus #2102 golden: leios_certified=true, present announcement.
    PraosHeader h12 = PraosHeader.decode(fixture("/leios/header-dijkstra-12field.cbor"));
    assertEquals(448, h12.kesSignature().length, "Sum6KES signature is 448 bytes");
    // The 10 base fields still parse (golden: block_no=3, slot=9, body_size=2345, protver=[2,0]).
    assertEquals(3, h12.blockNo());
    assertEquals(9, h12.slot());
    assertEquals(2345, h12.blockBodySize());
    assertEquals(2, h12.protocolMajor());
    assertEquals(64, h12.vrfResult().output().length);
    assertEquals(80, h12.vrfResult().proof().length);
    // The two new Leios fields decode: certified=true, announcement present.
    assertTrue(h12.leiosCertified(), "golden leios_certified is true");
    assertTrue(h12.leiosAnnouncement().isPresent(), "golden leios_announcement is present");
    // leios_announcement = [announced_eb(hash32), announced_eb_size(uint32=123)].
    CborReader ann = new CborReader(MemorySegment.ofArray(h12.leiosAnnouncement().get()));
    assertEquals(2, ann.readArrayHeader(), "leios_announcement is a 2-tuple");
    assertEquals(32, ann.readByteString().byteSize(), "announced_eb is a 32-byte hash");
    assertEquals(123, ann.readUInt(), "announced_eb_size = 123");

    // The follow-path decoder (ns8 [7, #6.24(header)]) also parses the 12-field Dijkstra header and
    // hashes it over the verbatim wrapped bytes (the CBOR-in-CBOR original-bytes invariant).
    BlockHeader bh = BlockHeader.decode(fixture("/leios/header-dijkstra-12field-ns8.cbor"));
    assertTrue(bh.isDijkstra(), "ns8 telescope index 7 ⇒ Dijkstra");
    assertEquals(3, bh.blockNo());
    assertEquals(9, bh.slot());
    assertEquals(32, bh.headerHash().length, "a parsed header hashes to a 32-byte id");
  }

  @Test
  void rejectsAHeaderBodyThatIsNeither10Nor12Fields() {
    // A bare [header_body, kes] whose header_body is an 11-field array (0x8b) — not a valid Praos
    // length. It must fail loudly rather than mis-parse (mirrors the upstream length switch).
    byte[] bad = {(byte) 0x82, (byte) 0x8b, 0x00};
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> PraosHeader.decode(bad));
  }

  // ---- (b) the 12-field header_body re-encodes byte-exact vs the #2102 golden
  // --------------------

  @Test
  void reEncodesThe12FieldHeaderBodyByteExactVsTheGolden() throws IOException {
    byte[] innerHeader =
        fixture("/leios/header-dijkstra-12field.cbor"); // [header_body(12), kes_sig]
    byte[] goldenHeaderBody = firstArrayElement(innerHeader); // the header_body array bytes
    assertEquals(0x8c, goldenHeaderBody[0] & 0xFF, "golden header_body is a 12-element array");

    PraosHeader h = PraosHeader.decode(innerHeader);
    byte[] reEncoded =
        BlockForge.headerBodyV2(
            h.blockNo(),
            h.slot(),
            h.prevHash().orElse(null),
            h.issuerVkey(),
            h.vrfVkey(),
            new BlockForge.VrfCert(h.vrfResult().output(), h.vrfResult().proof()),
            h.blockBodySize(),
            h.blockBodyHash(),
            new OperationalCert(h.ocertHotVkey(), h.ocertN(), h.ocertKesPeriod(), h.ocertSigma()),
            h.protocolMajor(),
            h.protocolMinor(),
            h.leiosCertified(),
            h.leiosAnnouncement());

    assertArrayEquals(
        goldenHeaderBody,
        reEncoded,
        "bean's 12-field header_body encoder is byte-exact vs the o-consensus #2102 golden");
  }

  // ---- (c) FLAG OFF: the forged header is byte-identical to today's 10-field forge
  // ---------------

  @Test
  void flagOffForgesAByteIdentical10FieldHeaderAsToday(@TempDir Path dir) throws IOException {
    ForgeLoop off = dijkstraLoop(dir, /* leiosHeaderV2 */ false);
    ForgeLoop.Forged forged = leadAndForge(off);

    // The forged header_body is a 10-field array — exactly today's Dijkstra forge.
    byte[] hb = firstArrayElement(forged.header());
    assertEquals(0x8a, hb[0] & 0xFF, "flag OFF ⇒ 10-field header_body (0x8a), unchanged");
    assertEquals(10, headerBodyFieldCount(forged.header()));

    // Pin byte-for-byte: the forged header_body equals BlockForge.headerBody (the pre-#167 encoder)
    // over the forge's own field values — proving flag OFF routes through the identical 10-field
    // path. (The forge changed ONLY the header_body encoder selection; DijkstraBlock.encode + the
    // KES sign are untouched, so a flag-OFF forge is byte-identical to the deployed forge.)
    PraosHeader h = PraosHeader.decode(forged.header());
    assertFalse(h.leiosCertified());
    assertTrue(h.leiosAnnouncement().isEmpty());
    byte[] reEncoded10 =
        BlockForge.headerBody(
            h.blockNo(),
            h.slot(),
            h.prevHash().orElse(null),
            h.issuerVkey(),
            h.vrfVkey(),
            new BlockForge.VrfCert(h.vrfResult().output(), h.vrfResult().proof()),
            h.blockBodySize(),
            h.blockBodyHash(),
            new OperationalCert(h.ocertHotVkey(), h.ocertN(), h.ocertKesPeriod(), h.ocertSigma()),
            h.protocolMajor(),
            h.protocolMinor());
    assertArrayEquals(
        reEncoded10, hb, "flag OFF forged header_body == the 10-field encoder output");

    // And the forged Dijkstra header is a valid Praos header.
    assertTrue(
        HeaderValidator.verify(
            forged.header(), NONCE, Ratio.of(1, 1), Ratio.of(1, 1), SLOTS_PER_KES_PERIOD),
        "the flag-OFF Dijkstra header verifies");
  }

  // ---- (d) FLAG ON: the forged header is the 12-field header, new fields KES-signed
  // --------------

  @Test
  void flagOnForgesA12FieldHeaderWithTheLeiosFieldsInTheKesSignedBytes(@TempDir Path dir)
      throws IOException {
    // Two independent forges of the SAME slot with the SAME (deterministic) keys — flag OFF vs ON —
    // so everything is identical except the header_body encoder.
    ForgeLoop.Forged on = leadAndForge(dijkstraLoop(dir.resolve("on"), /* v2 */ true));
    ForgeLoop.Forged off = leadAndForge(dijkstraLoop(dir.resolve("off"), /* v2 */ false));

    byte[] hbOn = firstArrayElement(on.header());
    byte[] hbOff = firstArrayElement(off.header());

    // 12-field, ending in the two Leios fields: leios_certified=false (0xf4), announcement=nil
    // (0xf6).
    assertEquals(0x8c, hbOn[0] & 0xFF, "flag ON ⇒ 12-field header_body (0x8c)");
    assertEquals(12, headerBodyFieldCount(on.header()));
    assertEquals((byte) 0xf4, hbOn[hbOn.length - 2], "leios_certified = false (0xf4)");
    assertEquals((byte) 0xf6, hbOn[hbOn.length - 1], "leios_announcement = nil (0xf6)");
    PraosHeader h = PraosHeader.decode(on.header());
    assertFalse(h.leiosCertified(), "bean's RB does not certify a previous EB");
    assertTrue(h.leiosAnnouncement().isEmpty(), "bean's RB announces no EB (pre-#115)");

    // The two new fields are inside the KES-signed header_body, so it DIFFERS from the flag-OFF
    // body and the header hash differs accordingly.
    assertFalse(
        Arrays.equals(hbOn, hbOff), "the 12-field header_body differs from the 10-field one");
    assertEquals(0x8a, hbOff[0] & 0xFF);
    // The shared identity fields are unchanged (same forge inputs). NB (Leios-testnet respin,
    // lode/research/leios/respin-wire-2026-07.md): the 12-field header now PAIRS with the
    // 4-element non-segwit block_body — so block_body_size and block_body_hash legitimately
    // differ from the flag-OFF (segwit) forge; compare the remaining fields structurally.
    PraosHeader hOff = PraosHeader.decode(off.header());
    assertEquals(hOff.blockNo(), h.blockNo());
    assertEquals(hOff.slot(), h.slot());
    assertArrayEquals(hOff.issuerVkey(), h.issuerVkey());
    assertArrayEquals(hOff.vrfVkey(), h.vrfVkey());
    assertArrayEquals(hOff.vrfResult().output(), h.vrfResult().output());
    assertArrayEquals(hOff.vrfResult().proof(), h.vrfResult().proof());
    assertArrayEquals(hOff.ocertHotVkey(), h.ocertHotVkey());
    assertEquals(hOff.protocolMajor(), h.protocolMajor());
    assertEquals(hOff.protocolMinor(), h.protocolMinor());
    assertFalse(
        Arrays.equals(hOff.blockBodyHash(), h.blockBodyHash()),
        "v2 commits to the non-segwit flat body hash — not the segwit merkle (respin pairing)");
    assertFalse(
        Arrays.equals(Blake2b.hash256(on.header()), Blake2b.hash256(off.header())),
        "the header hash changes because the 2 new fields are in the signed bytes");

    // The 12-field header is a VALID Praos header — the KES signature covers the 12-field body
    // (HeaderValidator re-derives the signed bytes from the verbatim header_body, field-count
    // agnostic), which proves the two new fields are genuinely part of the KES-signed message.
    assertTrue(
        HeaderValidator.verify(
            on.header(), NONCE, Ratio.of(1, 1), Ratio.of(1, 1), SLOTS_PER_KES_PERIOD),
        "the 12-field header's KES signature validates over the extended header_body");
  }

  // ---- helpers
  // -----------------------------------------------------------------------------------

  private static final byte[] NONCE = bytes(4, 32);

  /** A Dijkstra (protocol major 12) forge loop with deterministic keys; the flag selects 10/12. */
  private static ForgeLoop dijkstraLoop(Path dir, boolean leiosHeaderV2) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, DIJKSTRA_MAJOR, 0);
    loop.setLeiosHeaderV2(leiosHeaderV2);
    return loop;
  }

  /** Forge slot 100 with f = σ = 1 (leads every slot). */
  private static ForgeLoop.Forged leadAndForge(ForgeLoop loop) {
    return loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
  }

  /**
   * The first element (the {@code header_body} array) of a {@code [header_body, kes_sig]} header.
   */
  private static byte[] firstArrayElement(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader();
    return r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }

  /**
   * The number of fields in the {@code header_body} array of a {@code [header_body, kes]} header.
   */
  private static int headerBodyFieldCount(byte[] header) {
    CborReader h = new CborReader(MemorySegment.ofArray(firstArrayElement(header)));
    return (int) h.readArrayHeader();
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }
}
