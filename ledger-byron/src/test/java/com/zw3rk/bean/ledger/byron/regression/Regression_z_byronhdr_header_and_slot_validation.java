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
package com.zw3rk.bean.ledger.byron.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronBlock;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code Z-BYRONHDR}:
 *
 * <ul>
 *   <li>{@link ByronBlock#decode(byte[])} must validate structural invariants: {@code prevHash}
 *       must be 32 bytes, {@code issuerPubkey} on a main block must be 64 bytes, {@code epoch} and
 *       {@code slotInEpoch} must be non-negative (rejecting wire uint64 values with the high bit
 *       set), inner block / consensus arrays must have the CDDL-mandated arity, and no trailing
 *       bytes may follow the outer {@code [tag, block]} envelope.
 *   <li>{@link ByronBlock#absoluteSlot(long)} must use checked arithmetic ({@link
 *       Math#multiplyExact(long, long)} / {@link Math#addExact(long, long)}) and reject
 *       non-positive {@code byronSlotsPerEpoch} or negative {@code epoch}/{@code slotInEpoch}.
 * </ul>
 */
class Regression_z_byronhdr_header_and_slot_validation {

  private static byte[] buildMainBlockBytes(
      byte[] prevHash, long rawEpoch, long rawSlotInEpoch, byte[] issuerPubkey, int innerArity) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeUInt(1); // main block tag
    w.writeArrayHeader(innerArity); // [header, body, extra]
    // header = [protocolMagic, prevBlock(32), bodyProof, consensusData, extraData]
    w.writeArrayHeader(5);
    w.writeUInt(1); // protocolMagic
    w.writeBytes(prevHash);
    w.writeBytes(new byte[32]); // bodyProof stub
    // consensusData = [[epoch, slot], issuerPubkey, difficulty, blocksig]
    w.writeArrayHeader(4);
    w.writeArrayHeader(2);
    w.writeUInt(rawEpoch);
    w.writeUInt(rawSlotInEpoch);
    w.writeBytes(issuerPubkey);
    w.writeArrayHeader(1);
    w.writeUInt(1); // difficulty
    w.writeBytes(new byte[64]); // blocksig stub
    w.writeArrayHeader(4); // extraData: BlockVersions (ZD121)
    w.writeArrayHeader(3).writeUInt(0).writeUInt(0).writeUInt(0);
    w.writeArrayHeader(2).writeText("x").writeUInt(0);
    w.writeMapHeader(0);
    w.writeBytes(new byte[32]);
    for (int i = 1; i < innerArity; i++) {
      w.writeArrayHeader(0); // body, extra
    }
    return w.toByteArray();
  }

  private static byte[] buildEbbBytes(byte[] prevHash, long rawEpoch) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeUInt(0); // EBB tag
    w.writeArrayHeader(3); // [header, body, extra]
    w.writeArrayHeader(5);
    w.writeUInt(1);
    w.writeBytes(prevHash);
    w.writeBytes(new byte[32]); // bodyProof
    w.writeArrayHeader(2); // [epoch, difficulty]
    w.writeUInt(rawEpoch);
    w.writeArrayHeader(1);
    w.writeUInt(0);
    w.writeArrayHeader(0); // extraData
    w.writeArrayHeader(0); // body
    w.writeArrayHeader(0); // extra
    return w.toByteArray();
  }

  @Test
  void rejectsWrongLengthPrevHashAndIssuerPubkeyAndMalformedEnvelope() {
    byte[] shortPrevHash = new byte[31];
    byte[] validPrevHash = new byte[32];
    byte[] shortIssuer = new byte[32];
    byte[] validIssuer = new byte[64];

    byte[] badPrevBlock = buildMainBlockBytes(shortPrevHash, 0L, 1L, validIssuer, 3);
    assertThrows(
        IllegalArgumentException.class,
        () -> ByronBlock.decode(badPrevBlock),
        "ByronBlock.decode must reject prevHash with length != 32");

    byte[] badIssuerBlock = buildMainBlockBytes(validPrevHash, 0L, 1L, shortIssuer, 3);
    assertThrows(
        IllegalArgumentException.class,
        () -> ByronBlock.decode(badIssuerBlock),
        "ByronBlock.decode must reject main block issuerPubkey with length != 64");

    byte[] badInnerArityBlock = buildMainBlockBytes(validPrevHash, 0L, 1L, validIssuer, 1);
    assertThrows(
        IllegalArgumentException.class,
        () -> ByronBlock.decode(badInnerArityBlock),
        "ByronBlock.decode must reject inner block array with arity != 3");

    byte[] validMain = buildMainBlockBytes(validPrevHash, 0L, 1L, validIssuer, 3);
    byte[] withTrailingBytes = Arrays.copyOf(validMain, validMain.length + 1);
    assertThrows(
        IllegalArgumentException.class,
        () -> ByronBlock.decode(withTrailingBytes),
        "ByronBlock.decode must reject trailing bytes after outer [tag, block]");
  }

  @Test
  void rejectsUint64HighBitEpochOrSlotAndAbsoluteSlotOverflow() {
    byte[] validPrevHash = new byte[32];
    byte[] validIssuer = new byte[64];

    byte[] negEpochMain = buildMainBlockBytes(validPrevHash, -1L, 1L, validIssuer, 3);
    assertThrows(
        IllegalArgumentException.class,
        () -> ByronBlock.decode(negEpochMain),
        "ByronBlock.decode must reject main block epoch with uint64 high bit set (-1L signed)");

    byte[] negSlotMain = buildMainBlockBytes(validPrevHash, 0L, -1L, validIssuer, 3);
    assertThrows(
        IllegalArgumentException.class,
        () -> ByronBlock.decode(negSlotMain),
        "ByronBlock.decode must reject main block slotInEpoch with uint64 high bit set (-1L"
            + " signed)");

    byte[] negEpochEbb = buildEbbBytes(validPrevHash, -1L);
    assertThrows(
        IllegalArgumentException.class,
        () -> ByronBlock.decode(negEpochEbb),
        "ByronBlock.decode must reject EBB epoch with uint64 high bit set (-1L signed)");

    ByronBlock hugeEpochBlock =
        new ByronBlock(
            false,
            1L,
            validPrevHash,
            Long.MAX_VALUE / 100L,
            5L,
            Optional.of(validIssuer),
            new byte[32]);
    assertThrows(
        ArithmeticException.class,
        () -> hugeEpochBlock.absoluteSlot(21_600L),
        "ByronBlock.absoluteSlot must throw ArithmeticException on long overflow");

    ByronBlock normalBlock =
        new ByronBlock(false, 1L, validPrevHash, 2L, 5L, Optional.of(validIssuer), new byte[32]);
    assertThrows(
        IllegalArgumentException.class,
        () -> normalBlock.absoluteSlot(0L),
        "ByronBlock.absoluteSlot must reject non-positive byronSlotsPerEpoch");
  }

  @Test
  void positiveControlValidEbbAndMainBlockDecodeAndComputeAbsoluteSlot() {
    byte[] validPrevHash = new byte[32];
    validPrevHash[0] = 0x42;
    byte[] validIssuer = new byte[64];
    validIssuer[0] = 0x07;

    ByronBlock ebb = ByronBlock.decode(buildEbbBytes(validPrevHash, 2L));
    assertTrue(ebb.ebb());
    assertEquals(2L, ebb.epoch());
    assertEquals(43_200L, ebb.absoluteSlot(21_600L));

    ByronBlock main =
        ByronBlock.decode(buildMainBlockBytes(validPrevHash, 2L, 15L, validIssuer, 3));
    assertFalse(main.ebb());
    assertEquals(2L, main.epoch());
    assertEquals(15L, main.slotInEpoch());
    assertEquals(43_215L, main.absoluteSlot(21_600L));
  }
}
