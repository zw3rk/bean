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
package com.zw3rk.bean.network.protocols.chainsync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqObject;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Context-free decode of PQ Praos headers (classic and OpCert-reuse forms), with the
 * canonical re-encoding stable for a node-written (definite, minimal-head) header.
 */
final class PqHeaderCodecTest {

  private static byte[] obj(PqAlgId alg, PqObject.Kind kind, int bodyBytes, byte fill) {
    byte[] body = new byte[bodyBytes];
    Arrays.fill(body, fill);
    return PqObject.encode(alg, kind, body);
  }

  private static byte[] coldPk() {
    return obj(PqAlgId.ML_DSA_44, PqObject.Kind.PUBLIC_KEY, 1312, (byte) 0x11);
  }

  private static byte[] coldSig() {
    return obj(PqAlgId.ML_DSA_44, PqObject.Kind.SIGNATURE, 2420, (byte) 0x12);
  }

  private static byte[] vrfPk() {
    return obj(PqAlgId.LAV_128_FS, PqObject.Kind.PUBLIC_KEY, 6144, (byte) 0x13);
  }

  private static byte[] vrfProof() {
    return obj(PqAlgId.LAV_128_FS, PqObject.Kind.VRF_PROOF, 100, (byte) 0x14);
  }

  private static byte[] kesSig() {
    return obj(PqAlgId.SUM6_KES_FN_DSA_512, PqObject.Kind.SIGNATURE, 2780, (byte) 0x15);
  }

  private static byte[] hot() {
    return new byte[32];
  }

  /** Body in the classic form; {@code issuer} and the ocert tail vary per test. */
  private static byte[] buildBody(
      byte[] issuer, boolean reuseAuth, boolean introduced, boolean twelve) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(twelve ? 12 : 10);
    w.writeUInt(1).writeUInt(10).writeNull();
    w.writeBytes(issuer).writeBytes(vrfPk());
    w.writeArrayHeader(2).writeBytes(new byte[128]).writeBytes(vrfProof());
    w.writeUInt(4).writeBytes(new byte[32]);
    w.writeArrayHeader(4).writeBytes(hot()).writeUInt(0).writeUInt(0);
    if (reuseAuth) {
      if (introduced) {
        w.writeArrayHeader(1).writeArrayHeader(2).writeBytes(coldPk()).writeBytes(coldSig());
      } else {
        w.writeArrayHeader(0);
      }
    } else {
      w.writeBytes(coldSig());
    }
    w.writeArrayHeader(2).writeUInt(12).writeUInt(0);
    if (twelve) {
      w.writeBool(false).writeNull();
    }
    return w.toByteArray();
  }

  private static byte[] buildHeader(byte[] body) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeEncoded(body).writeBytes(kesSig());
    return w.toByteArray();
  }

  private static PqHeaderCodec.Header read(byte[] header) {
    return PqHeaderCodec.read(new CborReader(MemorySegment.ofArray(header)));
  }

  @Test
  void classicFormDecodesAndCanonicallyReencodes() {
    byte[] body = buildBody(coldPk(), false, false, false);
    PqHeaderCodec.Header h = read(buildHeader(body));
    assertFalse(h.compact());
    assertArrayEquals(coldPk(), h.issuerVkey());
    assertArrayEquals(coldPk(), h.issuerVkeyBytes());
    assertArrayEquals(coldSig(), h.ocertSigma());
    assertNull(h.coldVkey());
    assertEquals(128, h.vrfOutput().length);
    assertEquals(10, h.slot());
    assertArrayEquals(kesSig(), h.kesSignature());
    assertArrayEquals(body, h.canonicalBody());
    assertArrayEquals(Blake2b.hash224(coldPk()), h.poolKeyHash());
  }

  @Test
  void reuseIntroductionFormDecodes() {
    byte[] poolHash = Blake2b.hash224(coldPk());
    byte[] body = buildBody(poolHash, true, true, true);
    PqHeaderCodec.Header h = read(buildHeader(body));
    assertTrue(h.compact());
    assertTrue(h.twelveFields());
    assertArrayEquals(poolHash, h.issuerVkey());
    assertArrayEquals(poolHash, h.poolKeyHash());
    assertArrayEquals(coldPk(), h.coldVkey());
    assertArrayEquals(coldPk(), h.issuerVkeyBytes());
    assertArrayEquals(coldSig(), h.ocertSigma());
    assertArrayEquals(body, h.canonicalBody());
  }

  @Test
  void reuseEmptyAuthFormDecodes() {
    byte[] poolHash = Blake2b.hash224(coldPk());
    byte[] body = buildBody(poolHash, true, false, true);
    PqHeaderCodec.Header h = read(buildHeader(body));
    assertTrue(h.compact());
    assertNull(h.coldVkey());
    assertNull(h.ocertSigma());
    assertNull(h.issuerVkeyBytes());
    assertArrayEquals(body, h.canonicalBody());
  }

  @Test
  void wrongArityIsRefused() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeArrayHeader(9);
    for (int i = 0; i < 9; i++) {
      w.writeUInt(i);
    }
    w.writeBytes(kesSig());
    byte[] header = w.toByteArray();
    assertThrows(CborException.class, () -> read(header));
  }
}
