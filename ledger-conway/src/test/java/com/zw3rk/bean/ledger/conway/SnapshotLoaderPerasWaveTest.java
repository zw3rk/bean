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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Wave P0 snapshot shapes, built byte-by-byte from the upstream serialisations: HardFork {@code
 * Bound} arity 3|4 ({@code History/Summary.hs}), {@code ExtLedgerState} arity 2|3 with {@code
 * PerasState} ({@code Ledger/Extended.hs} + {@code Ledger/Peras.hs}), and PraosState field 6
 * {@code previousEpochNonce} ({@code PolyPraos.hs}).
 */
final class SnapshotLoaderPerasWaveTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] nonceBytes(int fill) {
    byte[] b = new byte[32];
    Arrays.fill(b, (byte) fill);
    return b;
  }

  private static void writeNonce(CborWriter w, int fill) {
    if (fill < 0) {
      w.writeArrayHeader(1).writeUInt(0); // neutral
    } else {
      w.writeArrayHeader(2).writeUInt(1).writeBytes(nonceBytes(fill));
    }
  }

  private static void writeBound(CborWriter w, int arity) {
    w.writeArrayHeader(arity);
    w.writeUInt(10); // boundTime
    w.writeUInt(20); // boundSlot
    if (arity >= 3) {
      w.writeUInt(30); // boundEpoch
    }
    if (arity >= 4) {
      w.writeUInt(40); // boundNextPerasRound
    }
    if (arity >= 5) {
      w.writeUInt(50); // (only for the arity-5 refusal probe)
    }
  }

  /**
   * A minimal snapshot carrying a real headerState: {@code [1, [ledgerStub, headerState,
   * perasState?]]} where headerState's current arm is {@code [bound, [0, praosFields]]} with
   * evolving=0x11, candidate=neutral, epoch=0x22, previous=0x33, lab=0x44, lastEpochBlock=0x55.
   */
  private static byte[] snapshotWithHeader(int extArity, int boundArity) {
    CborWriter w = new CborWriter(256);
    w.writeArrayHeader(2).writeUInt(1); // [snapshotVersion, ExtLedgerState]
    w.writeArrayHeader(extArity);
    w.writeUInt(0); // ledgerState stub (skipped by the nonce walk)
    w.writeArrayHeader(2); // headerState = [tip, chainDep]
    w.writeUInt(0); // tip stub
    w.writeArrayHeader(1); // chainDep telescope: one (current) arm
    w.writeArrayHeader(2); // Current = [bound, praosState]
    writeBound(w, boundArity);
    w.writeArrayHeader(2).writeUInt(0); // praosState = [version, fields]
    w.writeArrayHeader(8);
    w.writeUInt(0); // 1 lastSlot (skipped)
    w.writeMapHeader(0); // 2 ocert counters (skipped)
    writeNonce(w, 0x11); // 3 evolving
    writeNonce(w, -1); // 4 candidate (neutral)
    writeNonce(w, 0x22); // 5 epoch
    writeNonce(w, 0x33); // 6 previousEpochNonce
    writeNonce(w, 0x44); // 7 lab
    writeNonce(w, 0x55); // 8 lastEpochBlock
    if (extArity >= 3) {
      writePerasState(w, OptionalLong.of(42));
    }
    if (extArity >= 4) {
      w.writeUInt(0); // (only for the arity-4 refusal probe)
    }
    return w.toByteArray();
  }

  private static void writePerasState(CborWriter w, OptionalLong latestRound) {
    w.writeArrayHeader(2);
    w.writeEncoded(HEX.parseHex("83018080")); // resolver [1, [], []]
    // StrictMaybe via encodeMaybe: SNothing = [], SJust r = [r].
    w.writeArrayHeader(latestRound.isPresent() ? 1 : 0);
    if (latestRound.isPresent()) {
      w.writeUInt(latestRound.getAsLong());
    }
  }

  @Test
  void boundArityThreeDefaultsNextPerasRoundToZero() {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(
                new CborWriter().writeArrayHeader(3).writeUInt(10).writeUInt(20).writeUInt(30)
                    .toByteArray()));
    assertEquals(new HardForkBound(10, 20, 30, 0), HardForkBound.readBound(r));
  }

  @Test
  void boundArityFourRoundTripsThroughTheCanonicalEncoding() {
    HardForkBound bound = new HardForkBound(10, 20, 30, 40);
    // [10, 20, 30, 40]: 30 and 40 take the one-byte argument form (0x18-prefixed).
    assertEquals("840a14181e1828", HEX.formatHex(bound.encode()));
    CborReader r = new CborReader(MemorySegment.ofArray(bound.encode()));
    assertEquals(bound, HardForkBound.readBound(r));
  }

  @Test
  void boundArityTwoAndFiveAreRefusedLoudly() {
    for (int arity : new int[] {0, 2, 5}) {
      byte[] bad = snapshotWithHeader(2, arity);
      assertThrows(RuntimeException.class, () -> SnapshotLoader.loadNonces(bad), "arity " + arity);
    }
  }

  @Test
  void previousEpochNonceIsDecodedNotSkipped() {
    PraosNonces nonces = SnapshotLoader.loadNonces(snapshotWithHeader(2, 3));
    assertArrayEquals(nonceBytes(0x11), nonces.evolving().value());
    assertEquals(Nonce.NEUTRAL, nonces.candidate());
    assertArrayEquals(nonceBytes(0x22), nonces.epoch().value());
    assertArrayEquals(
        nonceBytes(0x33),
        nonces.previousEpochNonce().value(),
        "field 6 previousEpochNonce threaded into PraosNonces");
    assertArrayEquals(nonceBytes(0x44), nonces.lab().value());
    assertArrayEquals(nonceBytes(0x55), nonces.lastEpochBlock().value());
  }

  @Test
  void loadNoncesAcceptsBoundArityFourAndExtArityThree() {
    PraosNonces nonces = SnapshotLoader.loadNonces(snapshotWithHeader(3, 4));
    assertArrayEquals(nonceBytes(0x33), nonces.previousEpochNonce().value());
  }

  @Test
  void extLedgerStateArityOtherThanTwoOrThreeIsRefused() {
    byte[] arityFour = snapshotWithHeader(4, 4);
    assertThrows(RuntimeException.class, () -> SnapshotLoader.loadNonces(arityFour));
    assertThrows(RuntimeException.class, () -> SnapshotLoader.loadPerasState(arityFour));
    assertThrows(
        RuntimeException.class, () -> SnapshotLoader.loadPerasState(snapshotWithHeader(1, 3)));
  }

  @Test
  void perasStatePresentInArityThreeAndAbsentInArityTwo() {
    assertTrue(SnapshotLoader.loadPerasState(snapshotWithHeader(2, 3)).isEmpty());
    var present = SnapshotLoader.loadPerasState(snapshotWithHeader(3, 4)).orElseThrow();
    assertArrayEquals(HEX.parseHex("83018080"), present.resolverRaw());
    assertEquals(42, present.latestPerasCertOnChainRound().getAsLong());
  }

  @Test
  void perasStateWithAbsentCertRoundDecodesAsEmptyStrictMaybe() {
    CborWriter w = new CborWriter(64);
    w.writeArrayHeader(2).writeUInt(1);
    w.writeArrayHeader(3);
    w.writeUInt(0).writeUInt(0);
    writePerasState(w, OptionalLong.empty());
    var state = SnapshotLoader.loadPerasState(w.toByteArray()).orElseThrow();
    assertTrue(state.latestPerasCertOnChainRound().isEmpty());
  }

  @Test
  void boundTimeBeyondUint64AsTag2BignumLoadsCleanly() {
    // Real Mainnet/Preprod/Preview boundTime values are ~2.19e20 / 7.05e19 / 5.62e19 ps, all
    // > 2^64, encoded as CBOR Tag-2 bignums (0xC2 <bstr>). Snapshot loading decodes the bound
    // unconditionally (with --peras OFF and ON alike), so this must never throw.
    for (String ps : new String[] {"219000000000000000000", "70500000000000000000", "56200000000000000000"}) {
      java.math.BigInteger boundTime = new java.math.BigInteger(ps);
      HardForkBound bound = new HardForkBound(boundTime, 20, 30, 40);
      byte[] encoded = bound.encode();
      assertEquals(0xC2, encoded[1] & 0xFF, "boundTime encodes as Tag-2 bignum: " + ps);
      CborReader r = new CborReader(MemorySegment.ofArray(encoded));
      assertEquals(bound, HardForkBound.readBound(r), "boundTime ps=" + ps);
      // And through the snapshot nonce walk (the unconditional default path).
      PraosNonces nonces = SnapshotLoader.loadNonces(snapshotWithBoundTime(boundTime));
      assertArrayEquals(nonceBytes(0x33), nonces.previousEpochNonce().value());
      // The Peras surface of the same snapshot also loads (the --peras ON path shares it).
      assertTrue(SnapshotLoader.loadPerasState(snapshotWithBoundTime(boundTime)).isPresent());
    }
  }

  private static byte[] snapshotWithBoundTime(java.math.BigInteger boundTime) {
    CborWriter w = new CborWriter(256);
    w.writeArrayHeader(2).writeUInt(1);
    w.writeArrayHeader(3);
    w.writeUInt(0);
    w.writeArrayHeader(2);
    w.writeUInt(0);
    w.writeArrayHeader(1);
    w.writeArrayHeader(2);
    w.writeArrayHeader(4).writeInteger(boundTime).writeUInt(20).writeUInt(30).writeUInt(40);
    w.writeArrayHeader(2).writeUInt(0);
    w.writeArrayHeader(8);
    w.writeUInt(0);
    w.writeMapHeader(0);
    writeNonce(w, 0x11);
    writeNonce(w, -1);
    writeNonce(w, 0x22);
    writeNonce(w, 0x33);
    writeNonce(w, 0x44);
    writeNonce(w, 0x55);
    writePerasState(w, OptionalLong.of(42));
    return w.toByteArray();
  }

  @Test
  void perasStateMatchesUpstreamExtLedgerStateDijkstraGoldenTrailingBytes() {
    // Verbatim trailing bytes of upstream golden ExtLedgerState_Dijkstra:
    // 82 83 01 80 80 80 = [resolver [1, [], []], StrictMaybe SNothing []].
    CborWriter w = new CborWriter(64);
    w.writeArrayHeader(2).writeUInt(1); // [snapshotVersion, ExtLedgerState]
    w.writeArrayHeader(3).writeUInt(0).writeUInt(0); // ledger/header stubs (skipped)
    w.writeEncoded(HEX.parseHex("828301808080"));
    var state = SnapshotLoader.loadPerasState(w.toByteArray()).orElseThrow();
    assertArrayEquals(HEX.parseHex("83018080"), state.resolverRaw());
    assertTrue(state.latestPerasCertOnChainRound().isEmpty());
    assertArrayEquals(HEX.parseHex("83018080"), SnapshotPerasState.DEFAULT.resolverRaw());
  }

  @Test
  void conwayBlockBodyExtractPerasCertReadsTheTrailingSlotRaw() {
    // w36 body: [[*tx], leios/nil, peras=bstr(0xDE 0xAD)] — the ledger slot form.
    byte[] certSlot = new CborWriter().writeBytes(new byte[] {(byte) 0xDE, (byte) 0xAD}).toByteArray();
    byte[] w36 =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(0)
            .writeNull()
            .writeEncoded(certSlot)
            .toByteArray();
    assertArrayEquals(certSlot, ConwayBlockBody.extractPerasCert(w36).orElseThrow());
    // w35 body with a nil peras slot reads as absent.
    byte[] w35Nil =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeArrayHeader(0)
            .writeNull()
            .writeNull()
            .toByteArray();
    assertTrue(ConwayBlockBody.extractPerasCert(w35Nil).isEmpty());
    // Any other arity is refused, never guessed at.
    byte[] bad = new CborWriter().writeArrayHeader(2).writeArrayHeader(0).writeNull().toByteArray();
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.extractPerasCert(bad));
  }
}
