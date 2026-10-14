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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 batch 5), the KES half: under {@code rc-2026w41} a Dijkstra header is the ledger's
 * {@code Leios.Header}, whose body is memoized and whose KES signature is made and checked over the
 * body's <b>original bytes</b> ({@code instance SignableRepresentation (HeaderBody crypto) where
 * getSignableRepresentation = originalBytes}, cardano-ledger {@code 505fa722} {@code
 * libs/cardano-protocol/src/Cardano/Protocol/Leios/BlockHeader.hs:164-165}). The w36 rule, and the
 * Conway rule at every generation, signs the canonical re-encoding of the decoded body ({@code
 * getSignableRepresentation hb = serialize' (pvMajor (hbProtVer hb)) hb}, {@code a8202cd7f3} and
 * {@code 505fa722} {@code Praos/BlockHeader.hs:119}; at the pin the Leios header did the same,
 * {@code Leios/BlockHeader.hs:143}). So under w41 a Dijkstra body whose bytes are not canonical is
 * valid only when signed as received, and the indefinite-length body upstream tests explicitly
 * ({@code libs/cardano-protocol/test/Test/Cardano/Protocol/Leios/BlockHeaderSpec.hs:58-91}) is
 * valid signed over its received bytes.
 *
 * <p>Inputs are built here from the rule's shape, with valid cryptography from bean's test keys.
 */
final class Regression_lf4_w41_header_kes {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;

  @AfterEach
  void restoreTheProcessRules() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static final byte[] COLD_SECRET = bytes(2, Ed25519.SECRET_KEY_SIZE);
  private static final Vrf.KeyPair VRF = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
  private static final byte[] NONCE = bytes(4, 32);

  private static byte[] enc(Consumer<CborWriter> item) {
    CborWriter w = new CborWriter();
    item.accept(w);
    return w.toByteArray();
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

  /** A KES key at {@code period} (evolved from period 0) and the slot of that period. */
  private record Signer(Sum6Kes.SignKey key, int period, long slot) {
    static Signer at(int period) {
      Sum6Kes.SignKey k = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
      for (int p = 0; p < period; p++) {
        k = Sum6Kes.update(k, p);
      }
      return new Signer(k, period, period * SLOTS_PER_KES_PERIOD + 100);
    }

    byte[] sign(byte[] message) {
      return Sum6Kes.sign(key, period, message);
    }
  }

  /** The header_body fields of a header that verifies, every encoding canonical. */
  private static List<byte[]> fields(Signer s, boolean leios) {
    byte[] hot = Sum6Kes.verificationKey(Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE)));
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, hot, 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(s.slot(), NONCE, VRF.secretKey());
    List<byte[]> f = new ArrayList<>();
    f.add(uint(1));
    f.add(uint(s.slot()));
    f.add(enc(CborWriter::writeNull));
    f.add(bstr(Ed25519.derivePublicKey(COLD_SECRET)));
    f.add(bstr(VRF.verificationKey()));
    f.add(array(false, List.of(bstr(cert.output()), bstr(cert.proof()))));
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
    if (leios) {
      f.add(array(false, List.of(uint(12), uint(0))));
      f.add(enc(w -> w.writeBool(false)));
      f.add(array(false, List.of(bstr(bytes(9, 32)), uint(123))));
    } else {
      f.add(array(false, List.of(uint(10), uint(0))));
    }
    return f;
  }

  /** The slot written with a nine-byte head: the same value, a body that is not canonical. */
  private static List<byte[]> nonCanonical(List<byte[]> f, Signer s) {
    List<byte[]> g = new ArrayList<>(f);
    byte[] head = new byte[9];
    head[0] = 0x1b;
    for (int i = 0; i < 8; i++) {
      head[8 - i] = (byte) (s.slot() >>> (8 * i));
    }
    g.set(1, head);
    return g;
  }

  private static byte[] header(byte[] body, Signer s, byte[] signedBytes) {
    return array(false, List.of(body, bstr(s.sign(signedBytes))));
  }

  private static boolean verifies(byte[] header) {
    return HeaderValidator.verify(header, NONCE, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD);
  }

  private static void useW41() {
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.W41);
  }

  // ─────────────── a non-canonical w41 Dijkstra body is valid only as received ────────────────

  @Test
  void aW41DijkstraBodySignedOverItsCanonicalFormIsRefused() {
    Signer s = Signer.at(0);
    byte[] canonical = array(false, fields(s, true));
    byte[] wire = array(false, nonCanonical(fields(s, true), s));
    assertFalse(Arrays.equals(canonical, wire), "the wire body is not canonical");
    useW41();
    assertFalse(
        verifies(header(wire, s, canonical)),
        "Leios.Header signs originalBytes, so a signature over the re-encoding is not one");
  }

  @Test
  void theSameDijkstraHeaderStillVerifiesUnderW36() {
    Signer s = Signer.at(0);
    byte[] canonical = array(false, fields(s, true));
    byte[] wire = array(false, nonCanonical(fields(s, true), s));
    assertTrue(verifies(header(wire, s, canonical)), "w36 signs the canonical re-encoding");
  }

  @Test
  void aW41DijkstraBodySignedAsReceivedVerifies() {
    Signer s = Signer.at(0);
    byte[] wire = array(false, nonCanonical(fields(s, true), s));
    useW41();
    assertTrue(verifies(header(wire, s, wire)));
  }

  @Test
  void aW41ConwayBodySignedOverItsCanonicalFormStillVerifies() {
    // Conway keeps the stock Praos.Header under w41: its signable form is the re-encoding.
    Signer s = Signer.at(0);
    byte[] canonical = array(false, fields(s, false));
    byte[] wire = array(false, nonCanonical(fields(s, false), s));
    useW41();
    assertTrue(verifies(header(wire, s, canonical)));
  }

  // ─────────── the upstream "indefinite length" case (BlockHeaderSpec.hs:58-91) ───────────────

  @Test
  void anIndefiniteLengthW41DijkstraBodySignedOverItsBytesVerifies() {
    // Port of the upstream property at two KES periods: the body encoded with encodeListLenIndef,
    // decoded, then verified over the decoded body's original bytes, and the canonical encoding
    // beside it.
    useW41();
    for (int period : new int[] {0, 5}) {
      Signer s = Signer.at(period);
      byte[] indefinite = array(true, fields(s, true));
      byte[] header = header(indefinite, s, indefinite);
      PraosHeaderCodec.Header decoded =
          PraosHeaderCodec.read(
              new CborReader(MemorySegment.ofArray(header)), BlockHeader.DIJKSTRA_ERA);
      assertArrayEquals(indefinite, decoded.bodyBytes(), "period " + period);
      assertTrue(verifies(header), "indefinite length, period " + period);
      byte[] canonical = array(false, fields(s, true));
      assertTrue(verifies(header(canonical, s, canonical)), "canonical, period " + period);
    }
  }

  @Test
  void anIndefiniteLengthDijkstraBodyIsStillRefusedUnderW36() {
    // The w36 consensus decoder is definite-only; that is the w35/w36 rule and stays.
    Signer s = Signer.at(0);
    byte[] indefinite = array(true, fields(s, true));
    assertFalse(verifies(header(indefinite, s, indefinite)));
  }
}
