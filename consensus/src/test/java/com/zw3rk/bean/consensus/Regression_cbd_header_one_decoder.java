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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Regression (CBOR dataset triage, cluster header-decoder-skips-fields): the three header decoders
 * of the node ({@code BlockHeader.decode*}, {@code HeaderValidator}'s structural decode, {@code
 * PraosHeader.decode}) read one header three ways and agreed neither with each other nor with the
 * Haskell decoder; the KES signature was checked over the wire slice of the body, where upstream
 * checks the canonical re-encoding of the decoded body ({@code getSignableRepresentation =
 * serialize'}, cardano-ledger {@code a8202cd7f3} {@code Praos/BlockHeader.hs:115-119}).
 *
 * <p>All four now read through {@code PraosHeaderCodec}. Inputs are built here from the rule's
 * shape, with valid cryptography from bean's test keys; none comes from the dataset.
 */
final class Regression_cbd_header_one_decoder {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final long SLOT = 5000;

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

  private static byte[] enc(Consumer<CborWriter> item) {
    CborWriter w = new CborWriter();
    item.accept(w);
    return w.toByteArray();
  }

  private static byte[] chunked(byte[] b) {
    int cut = b.length / 2;
    return new CborWriter()
        .writeEncoded(new byte[] {0x5f})
        .writeBytes(java.util.Arrays.copyOfRange(b, 0, cut))
        .writeBytes(java.util.Arrays.copyOfRange(b, cut, b.length))
        .writeBreak()
        .toByteArray();
  }

  private static byte[] array(boolean indefinite, List<byte[]> items) {
    CborWriter w = new CborWriter();
    if (indefinite) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(items.size());
    }
    items.forEach(w::writeEncoded);
    if (indefinite) {
      w.writeBreak();
    }
    return w.toByteArray();
  }

  private static byte[] bstr(byte[] b) {
    return enc(w -> w.writeBytes(b));
  }

  private static byte[] uint(long v) {
    return enc(w -> w.writeUInt(v));
  }

  private static final BlockForge.VrfCert CERT =
      BlockForge.evaluateVrf(SLOT, NONCE, VRF.secretKey());

  /** The ten header_body fields of a header that verifies, with every encoding canonical. */
  private static List<byte[]> fields() {
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, Sum6Kes.verificationKey(KES), 0, 0);
    List<byte[]> f = new ArrayList<>();
    f.add(uint(1));
    f.add(uint(SLOT));
    f.add(enc(CborWriter::writeNull));
    f.add(bstr(Ed25519.derivePublicKey(COLD_SECRET)));
    f.add(bstr(VRF.verificationKey()));
    f.add(array(false, List.of(bstr(CERT.output()), bstr(CERT.proof()))));
    f.add(uint(4));
    f.add(bstr(bytes(0, 32)));
    f.add(
        array(
            false,
            List.of(
                bstr(opcert.hotKesVKey()),
                uint(opcert.counter()),
                uint(opcert.kesPeriod()),
                bstr(opcert.coldSignature()))));
    f.add(array(false, List.of(uint(10), uint(0))));
    return f;
  }

  private static List<byte[]> leios(List<byte[]> ten, long minor) {
    List<byte[]> f = new ArrayList<>(ten);
    f.set(9, array(false, List.of(uint(12), uint(minor))));
    f.add(enc(w -> w.writeBool(false)));
    f.add(enc(CborWriter::writeNull));
    return f;
  }

  private static List<byte[]> with(List<byte[]> base, int i, byte[] item) {
    List<byte[]> f = new ArrayList<>(base);
    f.set(i, item);
    return f;
  }

  private static byte[] body(List<byte[]> fields) {
    return array(false, fields);
  }

  /** The header: {@code body} as given, signed by the hot KES key over {@code signedBytes}. */
  private static byte[] header(byte[] body, byte[] signedBytes) {
    byte[] sig = bstr(Sum6Kes.sign(KES, 0, signedBytes));
    return array(false, List.of(body, sig));
  }

  private static boolean verifies(byte[] header) {
    return HeaderValidator.verify(header, NONCE, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD);
  }

  private static boolean decodes(byte[] header, int era) {
    try {
      if (era == BlockHeader.CONWAY_ERA) {
        BlockHeader.decodeConway(header);
      } else {
        BlockHeader.decodeDijkstra(header);
      }
      return true;
    } catch (RuntimeException refused) {
      return false;
    }
  }

  private static boolean praosDecodes(byte[] header, int era) {
    try {
      PraosHeader.decode(header, era);
      return true;
    } catch (IllegalArgumentException refused) {
      return false;
    }
  }

  /** The four decoders give one answer for {@code header} read as an {@code era} header. */
  private static void assertOneAnswer(byte[] header, int era, boolean accepted, String what) {
    assertEquals(accepted, decodes(header, era), "BlockHeader: " + what);
    assertEquals(accepted, HeaderValidator.isWellFormed(header, era), "HeaderValidator: " + what);
    assertEquals(accepted, praosDecodes(header, era), "PraosHeader: " + what);
  }

  private static byte[] signedOverItsBody(List<byte[]> fields) {
    byte[] body = body(fields);
    return header(body, body);
  }

  // ─────────────────────────────── one decoder, four entry points ───────────────────────────────

  @Test
  void theThreeDecodersAgreeOnAConwayTable() {
    int conway = BlockHeader.CONWAY_ERA;
    assertOneAnswer(signedOverItsBody(fields()), conway, true, "the canonical header");
    assertOneAnswer(
        signedOverItsBody(with(fields(), 3, chunked(Ed25519.derivePublicKey(COLD_SECRET)))),
        conway,
        false,
        "a chunked issuer_vkey (mirrors conway:header/invalid-zap-0/00001-56f2f2e4c1c116eb)");
    assertOneAnswer(
        signedOverItsBody(
            with(fields(), 5, array(true, List.of(bstr(CERT.output()), bstr(CERT.proof()))))),
        conway,
        false,
        "an indefinite vrf_result at decoder version 9");
    assertOneAnswer(
        signedOverItsBody(with(fields(), 9, array(false, List.of(uint(14), uint(0))))),
        conway,
        false,
        "protocol major 14");
    assertOneAnswer(
        signedOverItsBody(with(fields(), 9, array(false, List.of(uint(10), uint(1L << 32))))),
        conway,
        false,
        "protocol minor 2^32");
    assertOneAnswer(
        signedOverItsBody(with(fields(), 6, uint(1L << 32))), conway, false, "body size 2^32");
    assertOneAnswer(
        signedOverItsBody(with(fields(), 4, bstr(bytes(0, 31)))),
        conway,
        false,
        "a 31-byte VRF key");
    byte[] indefiniteBody = array(true, fields());
    byte[] indefiniteHeader = header(indefiniteBody, indefiniteBody);
    assertOneAnswer(
        indefiniteHeader, conway, true, "an indefinite header_body (decodeRecordNamed)");
  }

  @Test
  void theThreeDecodersAgreeOnADijkstraTable() {
    int dijkstra = BlockHeader.DIJKSTRA_ERA;
    List<byte[]> twelve = leios(fields(), 0);
    assertOneAnswer(signedOverItsBody(twelve), dijkstra, true, "the canonical 12-field header");
    assertOneAnswer(
        signedOverItsBody(with(twelve, 3, chunked(Ed25519.derivePublicKey(COLD_SECRET)))),
        dijkstra,
        true,
        "a chunked issuer_vkey is read at decoder version 12");
    assertOneAnswer(
        signedOverItsBody(
            with(twelve, 5, array(true, List.of(bstr(CERT.output()), bstr(CERT.proof()))))),
        dijkstra,
        true,
        "an indefinite vrf_result is a record at decoder version 12");
    byte[] indefiniteBody = array(true, twelve);
    assertOneAnswer(
        header(indefiniteBody, indefiniteBody),
        dijkstra,
        false,
        "an indefinite header_body (the Leios consensus decoder is definite-only)");
    assertOneAnswer(
        signedOverItsBody(leios(fields(), 1L << 31)),
        dijkstra,
        true,
        "protocol minor 2^31 is a valid Word32");
    assertOneAnswer(
        signedOverItsBody(leios(fields(), 1L << 32)), dijkstra, false, "protocol minor 2^32");
  }

  @Test
  void theCanonicalBodyOfAnUnmodifiedHeaderIsItsWireSlice() {
    byte[] body = body(leios(fields(), 7));
    byte[] h = header(body, body);
    var decoded =
        com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec.read(
            new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(h)),
            BlockHeader.DIJKSTRA_ERA);
    assertArrayEquals(body, decoded.canonicalBody());
    assertArrayEquals(body, decoded.bodyBytes());
    assertTrue(verifies(h));
  }
}
