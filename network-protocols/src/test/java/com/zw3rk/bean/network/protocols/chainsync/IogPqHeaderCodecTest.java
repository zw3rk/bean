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
import com.zw3rk.bean.crypto.pq.PqProfile;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Context-free decode of IOG-profile Praos headers ({@code HeaderOCert} at {@code 783c92ef}):
 * introduction and reuse forms, canonical re-encoding stability, profile-armed dispatch in
 * {@link BlockHeader}, and the whole-header identity hash.
 */
final class IogPqHeaderCodecTest {

  @AfterEach
  void disarmDispatch() {
    PqHeaderCodec.usePqHeaders(false);
  }

  private static byte[] fill(int n, byte b) {
    byte[] out = new byte[n];
    Arrays.fill(out, b);
    return out;
  }

  /** Body in the IOG form; {@code introduced} selects the StrictMaybe auth arm. */
  private static byte[] buildBody(boolean introduced) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(10);
    w.writeUInt(7).writeUInt(42).writeBytes(fill(32, (byte) 0xaa));
    w.writeBytes(fill(28, (byte) 0xbb)).writeBytes(fill(32, (byte) 0xcc));
    w.writeArrayHeader(2).writeBytes(fill(64, (byte) 0xdd)).writeBytes(fill(6080, (byte) 0x00));
    w.writeUInt(99).writeBytes(fill(32, (byte) 0xee));
    w.writeArrayHeader(4).writeBytes(fill(32, (byte) 0x11)).writeUInt(3).writeUInt(5);
    if (introduced) {
      w.writeArrayHeader(1).writeArrayHeader(2).writeBytes(fill(1312, (byte) 0x22)).writeBytes(fill(2420, (byte) 0x33));
    } else {
      w.writeArrayHeader(0);
    }
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
    return w.toByteArray();
  }

  private static byte[] buildHeader(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeEncoded(body)
        .writeBytes(fill(3924, (byte) 0x44))
        .toByteArray();
  }

  private static IogPqHeaderCodec.Header read(byte[] header) {
    return IogPqHeaderCodec.read(new CborReader(MemorySegment.ofArray(header)));
  }

  @Test
  void introductionFormDecodesWithColdAuth() {
    byte[] body = buildBody(true);
    IogPqHeaderCodec.Header h = read(buildHeader(body));
    assertTrue(h.introduced());
    assertFalse(h.reuse());
    assertEquals(7, h.blockNo());
    assertEquals(42, h.slot());
    assertArrayEquals(fill(32, (byte) 0xaa), h.prevHash());
    assertArrayEquals(fill(28, (byte) 0xbb), h.issuerHash());
    assertArrayEquals(fill(28, (byte) 0xbb), h.poolKeyHash());
    assertEquals(1312, h.coldVkey().length);
    assertEquals(2420, h.ocertSigma().length);
    assertEquals(3, h.counter());
    assertEquals(5, h.kesPeriod());
    assertEquals(6080, h.vrfProof().length);
    assertEquals(3924, h.kesSignature().length);
    assertEquals(10, h.protocolMajor());
    assertArrayEquals(body, h.canonicalBody());
    assertArrayEquals(buildHeader(body), h.encode());
  }

  @Test
  void reuseFormDecodesWithEmptyAuth() {
    byte[] body = buildBody(false);
    IogPqHeaderCodec.Header h = read(buildHeader(body));
    assertFalse(h.introduced());
    assertTrue(h.reuse());
    assertNull(h.coldVkey());
    assertNull(h.ocertSigma());
    // The hot key, counter and start period are retained in every header.
    assertArrayEquals(fill(32, (byte) 0x11), h.hotVkey());
    assertArrayEquals(body, h.canonicalBody());
  }

  @Test
  void nullPrevHashDecodesAsGenesis() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(10);
    w.writeUInt(0).writeUInt(0).writeNull();
    w.writeBytes(fill(28, (byte) 1)).writeBytes(fill(32, (byte) 2));
    w.writeArrayHeader(2).writeBytes(fill(64, (byte) 3)).writeBytes(fill(80, (byte) 4));
    w.writeUInt(0).writeBytes(fill(32, (byte) 5));
    w.writeArrayHeader(4).writeBytes(fill(32, (byte) 6)).writeUInt(0).writeUInt(0);
    w.writeArrayHeader(0);
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
    IogPqHeaderCodec.Header h = read(buildHeader(w.toByteArray()));
    assertEquals(0, h.prevHash().length);
    assertArrayEquals(w.toByteArray(), h.canonicalBody());
  }

  @Test
  void wrongArityAndBadAuthAreRefused() {
    CborWriter nine = new CborWriter();
    nine.writeArrayHeader(2).writeArrayHeader(9);
    for (int i = 0; i < 9; i++) {
      nine.writeUInt(i);
    }
    nine.writeBytes(fill(3924, (byte) 0x44));
    assertThrows(CborException.class, () -> read(nine.toByteArray()));

    // cold_auth with two elements is neither SNothing nor SJust(OCertAuth).
    CborWriter badAuth = new CborWriter();
    badAuth.writeArrayHeader(10);
    badAuth.writeUInt(1).writeUInt(2).writeNull();
    badAuth.writeBytes(fill(28, (byte) 1)).writeBytes(fill(32, (byte) 2));
    badAuth.writeArrayHeader(2).writeBytes(fill(64, (byte) 3)).writeBytes(fill(80, (byte) 4));
    badAuth.writeUInt(0).writeBytes(fill(32, (byte) 5));
    badAuth.writeArrayHeader(4).writeBytes(fill(32, (byte) 6)).writeUInt(0).writeUInt(0);
    badAuth.writeArrayHeader(2);
    badAuth.writeArrayHeader(2).writeUInt(12).writeUInt(0);
    assertThrows(CborException.class, () -> read(buildHeader(badAuth.toByteArray())));
  }

  @Test
  void armedIogDispatchReadsThroughBlockHeader() {
    byte[] headerBytes = buildHeader(buildBody(true));
    PqHeaderCodec.usePqHeaders(true, PqProfile.IOG);
    assertTrue(PqHeaderCodec.iogHeaders());
    assertEquals(PqProfile.IOG, PqHeaderCodec.pqProfile());

    BlockHeader summary = BlockHeader.decodeConway(headerBytes);
    assertEquals(7, summary.blockNo());
    assertEquals(42, summary.slot());
    assertArrayEquals(fill(28, (byte) 0xbb), summary.issuerVkeyHash());
    assertArrayEquals(headerBytes, summary.rawHeader());
    // IOG identity: whole-header Blake2b-256.
    assertArrayEquals(
        com.zw3rk.bean.crypto.Blake2b.hash256(headerBytes), summary.headerHash());
    EraHeaderPoint point = EraHeaderPoint.fromSegwitHeader(5, headerBytes);
    assertArrayEquals(summary.headerHash(), point.headerHash());
  }

  @Test
  void dingoArmingIsTheDefaultAndUnchanged() {
    assertEquals(PqProfile.DINGO, PqHeaderCodec.pqProfile());
    assertFalse(PqHeaderCodec.iogHeaders());
    PqHeaderCodec.usePqHeaders(true);
    assertEquals(PqProfile.DINGO, PqHeaderCodec.pqProfile());
    assertFalse(PqHeaderCodec.iogHeaders());
    PqHeaderCodec.usePqHeaders(true, null);
    assertEquals(PqProfile.DINGO, PqHeaderCodec.pqProfile());
  }
}
