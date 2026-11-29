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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Babbage outputs at decoder version 7 ({@code cardano.bean.ledger.babbageOutputsAtV7}).
 *
 * <p>Upstream decodes a Babbage block with {@code eraDecoder @BabbageEra}, at {@code ProtVerLow
 * BabbageEra = 7} (cardano-ledger {@code a8202cd7f3} {@code Core/Era.hs:259-265}, {@code
 * Internal/Definition/Era.hs:124}; {@code 226b002d5} {@code :123}; ouroboros-consensus {@code
 * 0ce94ef21} {@code Shelley/Ledger/Block.hs:322-329}). Its outputs are {@code decodeBabbageTxOut
 * fromCborBothAddr} ({@code Babbage/TxOut.hs:512-513}), which at 7 or 8 is {@code
 * fromCborRigorousBothAddr True} ({@code Address.hs:459-476}): the whole address must be consumed
 * ({@code decodeAddrStateLenientT _ False}, {@code ensureBufIsConsumed}, {@code :672-673}) while
 * the pointer stays unbounded ({@code decodePtrLenient}). Below 7 ({@code
 * fromCborBackwardsBothAddr}, {@code :495-503}) trailing bytes are dropped. bean read every
 * pre-Conway output at 6, so it decoded a Babbage block whose output address carries trailing
 * bytes, a block every upstream node refuses at deserialisation.
 *
 * <p>The fix reads a Babbage block's outputs at 7 when the caller decodes the block at its era's
 * own version (the era arm, {@code TxPartGrammar.decoderVersionOfBlockArm(6) = 7}), under the
 * switch. (-) cases fail before the fix and pass after with the switch on; (+) cases hold on both.
 */
final class Regression_babbage_output_address_decodes_at_version_7 {

  private static final HexFormat HEX = HexFormat.of();
  private static final String SWITCH = "cardano.bean.ledger.babbageOutputsAtV7";

  /** The Babbage block's decoder version; Alonzo's; the era-neutral one. */
  private static final int BABBAGE = 7;

  private static final int ALONZO = 5;
  private static final int UNKNOWN = 9;

  /** CIP-19 {@code addr_test1gz2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer5pnz75xxcrzqf96k}. */
  private static final byte[] CIP19_POINTER =
      HEX.parseHex("409493315cd92eb5d8c4304e67b7e16ae36d61d34502694657811a2c8e8198bd431b03");

  /** Mainnet tx 8205754272baa439…#0 (Mary, epoch 264): tx index 526450 does not fit 16 bits. */
  private static final byte[] MARY_WIDE_POINTER =
      HEX.parseHex("412813b99a80cfb3f1cf95653b169b17035963544837b7ce33d30710a8e710a09072c78ccf01");

  /** A real Preview Babbage block (era arm 6): phase-2 invalid, with collateral. */
  private static final String REAL_BLOCK = "/babbage/preview-babbage-block-invalid.cbor";

  // ---------------------------------------------------------------------------------------------
  // fixtures
  // ---------------------------------------------------------------------------------------------

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.writeBytes(part);
    }
    return out.toByteArray();
  }

  private static byte[] plusOne(byte[] address) {
    return concat(address, new byte[] {0});
  }

  private static byte[] enterprise() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    Arrays.fill(address, 1, 29, (byte) 0xAA);
    return address;
  }

  private static byte[] base() {
    byte[] address = new byte[57];
    Arrays.fill(address, 1, 57, (byte) 0xBB);
    return address;
  }

  /** Bytes after a Shelley address: refused at 7, dropped below it. */
  private static List<byte[]> trailingBytes() {
    return List.of(plusOne(CIP19_POINTER), plusOne(base()), plusOne(enterprise()));
  }

  /** Accepted at 7 as below it: well-formed addresses and an over-wide (unbounded) pointer. */
  private static List<byte[]> admittedAtSeven() {
    return List.of(CIP19_POINTER, MARY_WIDE_POINTER, base(), enterprise());
  }

  private static byte[] mapOutput(byte[] address) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(1_000_000)
        .toByteArray();
  }

  private static byte[] legacyOutput(byte[] address) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(address)
        .writeUInt(1_000_000)
        .toByteArray();
  }

  /** {inputs: [], outputs: [output], fee: 0}. */
  private static byte[] body(byte[] output) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(output)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  /** {inputs: [], outputs: [], fee: 0, collateral return (16): output}. */
  private static byte[] collateralReturnBody(byte[] output) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(16)
        .writeEncoded(output)
        .toByteArray();
  }

  private static List<byte[]> outputForms(byte[] address) {
    return List.of(
        body(mapOutput(address)),
        body(legacyOutput(address)),
        collateralReturnBody(mapOutput(address)));
  }

  /** A four-segment Babbage block body: bodies, witness sets, auxiliary data, invalid indices. */
  private static List<byte[]> block(byte[] body) {
    return List.of(
        bodies(body),
        witnessSets(),
        new CborWriter().writeMapHeader(0).toByteArray(),
        new CborWriter().writeArrayHeader(0).toByteArray());
  }

  private static byte[] bodies(byte[] body) {
    return new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray();
  }

  private static byte[] witnessSets() {
    return new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray();
  }

  private static byte[] standalone(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static String hex(byte[] bytes) {
    return HEX.formatHex(bytes);
  }

  private static <T> T withSwitch(String value, Supplier<T> run) {
    String before = System.getProperty(SWITCH);
    try {
      if (value == null) {
        System.clearProperty(SWITCH);
      } else {
        System.setProperty(SWITCH, value);
      }
      return run.get();
    } finally {
      if (before == null) {
        System.clearProperty(SWITCH);
      } else {
        System.setProperty(SWITCH, before);
      }
    }
  }

  private static void withSwitchOn(Runnable run) {
    withSwitch(
        "true",
        () -> {
          run.run();
          return null;
        });
  }

  private static byte[] realBlock() throws IOException {
    try (InputStream in =
        Regression_babbage_output_address_decodes_at_version_7.class.getResourceAsStream(
            REAL_BLOCK)) {
      assertNotNull(in, REAL_BLOCK);
      return in.readAllBytes();
    }
  }

  /** The segwit body segments of an era-tagged Babbage block {@code [6, [header, …]]}. */
  private static List<byte[]> realSegments(byte[] tagged) {
    CborReader r = new CborReader(MemorySegment.ofArray(tagged));
    assertEquals(2, r.readArrayHeader());
    assertEquals(6, r.readUInt(), "the fixture is a Babbage block");
    long n = r.readArrayHeader();
    r.skipValue(); // header
    List<byte[]> segments = new ArrayList<>();
    for (long i = 1; i < n; i++) {
      long start = r.position();
      r.skipValue();
      segments.add(Arrays.copyOfRange(tagged, (int) start, (int) r.position()));
    }
    return segments;
  }

  /** The first Shelley output address of the real block, as its first transaction decodes it. */
  private static byte[] firstShelleyAddress(List<byte[]> segments) {
    for (ConwayBlockBody.BlockTransaction tx :
        ConwayBlockBody.decode(segments, true, BABBAGE).transactions()) {
      for (Transaction.Output output : tx.tx().outputs()) {
        byte[] address = output.address();
        if ((address[0] & 0xff) != 0x82) {
          return address;
        }
      }
    }
    throw new AssertionError("the fixture has no Shelley output address");
  }

  /**
   * The real block with one trailing byte appended to the first output whose address is {@code
   * address}: its CBOR byte-string head grows by one, nothing else moves (the enclosing map and
   * arrays count items, not bytes).
   */
  private static List<byte[]> withTrailingByte(List<byte[]> segments, byte[] address) {
    byte[] bodies = segments.get(0);
    byte[] head = {0x58, (byte) address.length};
    byte[] needle = concat(head, address);
    int at = indexOf(bodies, needle);
    assertTrue(at >= 0, "address found in the bodies segment");
    byte[] grown =
        concat(
            Arrays.copyOfRange(bodies, 0, at),
            new byte[] {0x58, (byte) (address.length + 1)},
            address,
            new byte[] {0},
            Arrays.copyOfRange(bodies, at + needle.length, bodies.length));
    List<byte[]> out = new ArrayList<>(segments);
    out.set(0, grown);
    return out;
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  // ---------------------------------------------------------------------------------------------
  // (-) refused at 7
  // ---------------------------------------------------------------------------------------------

  /** (-) A Babbage block (version 7) refuses an output address with bytes after it. */
  @Test
  void aBabbageBlockRefusesTrailingBytesAfterAnOutputAddress() {
    withSwitchOn(
        () -> {
          for (byte[] address : trailingBytes()) {
            for (byte[] body : outputForms(address)) {
              TxFieldRefused refused =
                  assertThrows(
                      TxFieldRefused.class,
                      () -> ConwayBlockBody.decode(block(body), true, BABBAGE),
                      hex(address));
              assertTrue(
                  refused.getMessage().contains("trailing bytes after Shelley address"),
                  refused.getMessage());
            }
          }
        });
  }

  /** (-) The era replay's body reader ({@code MultiEraReplay}, {@code decodeBodies}) refuses it. */
  @Test
  void theEraReplayBodyReaderRefusesThemAtSeven() {
    withSwitchOn(
        () -> {
          for (byte[] address : trailingBytes()) {
            for (byte[] body : outputForms(address)) {
              TxFieldRefused refused =
                  assertThrows(
                      TxFieldRefused.class,
                      () ->
                          ConwayTx.decodeBodies(MemorySegment.ofArray(bodies(body)), true, BABBAGE),
                      hex(address));
              assertTrue(
                  refused.getMessage().contains("trailing bytes after Shelley address"),
                  refused.getMessage());
            }
          }
        });
  }

  /**
   * (-) A Babbage-tagged submission is not a Babbage transaction when its source-era decode (the
   * block path's, {@code requireHistoricalTxDecodes}) refuses it, as upstream's {@code
   * eraDecoder @BabbageEra} does; before the fix only the tip-era decode refused it, as a wrong-era
   * tx.
   */
  @Test
  void aBabbageSubmissionIsRefusedByItsOwnEraDecode() {
    withSwitchOn(
        () -> {
          for (byte[] address : trailingBytes()) {
            Mempool mempool = Mempool.witnessesValid(1 << 20);
            Mempool.Rejected rejected =
                assertInstanceOf(
                    Mempool.Rejected.class,
                    mempool.admitFromEra(5, standalone(body(mapOutput(address))), true),
                    hex(address));
            assertTrue(
                rejected.reason().startsWith("not a Babbage transaction"),
                hex(address) + ": " + rejected.reason());
            assertTrue(
                rejected.reason().contains("trailing bytes after Shelley address"),
                hex(address) + ": " + rejected.reason());
            assertEquals(0, mempool.size());
          }
        });
  }

  /** (-) A real Babbage block with one trailing byte after an output address is refused at 7. */
  @Test
  void aRealBabbageBlockWithATrailingByteIsRefused() throws IOException {
    List<byte[]> real = realSegments(realBlock());
    byte[] address = firstShelleyAddress(real);
    List<byte[]> tampered = withTrailingByte(real, address);
    withSwitchOn(
        () -> {
          TxFieldRefused refused =
              assertThrows(
                  TxFieldRefused.class, () -> ConwayBlockBody.decode(tampered, true, BABBAGE));
          assertTrue(
              refused.getMessage().contains("trailing bytes after Shelley address"),
              refused.getMessage());
        });
  }

  // ---------------------------------------------------------------------------------------------
  // (+) unchanged
  // ---------------------------------------------------------------------------------------------

  /** (+) The real Babbage block decodes at 7 exactly as it does at the lenient reading. */
  @Test
  void theRealBabbageBlockDecodesAtSeven() throws IOException {
    List<byte[]> real = realSegments(realBlock());
    ConwayBlockBody lenient = ConwayBlockBody.decode(real, true, UNKNOWN);
    ConwayBlockBody atSeven = withSwitch("true", () -> ConwayBlockBody.decode(real, true, BABBAGE));
    assertEquals(lenient.transactions().size(), atSeven.transactions().size());
    assertTrue(atSeven.transactions().size() > 0);
    for (int i = 0; i < atSeven.transactions().size(); i++) {
      ConwayBlockBody.BlockTransaction a = lenient.transactions().get(i);
      ConwayBlockBody.BlockTransaction b = atSeven.transactions().get(i);
      assertTrue(b.decoded());
      assertEquals(a.valid(), b.valid());
      assertEquals(hex(a.tx().txId()), hex(b.tx().txId()));
      assertEquals(a.tx().outputs().size(), b.tx().outputs().size());
    }
  }

  /** (+) At 7 the pointer stays unbounded and well-formed addresses decode. */
  @Test
  void wellFormedAndOverWidePointerAddressesStayAdmittedAtSeven() {
    withSwitchOn(
        () -> {
          for (byte[] address : admittedAtSeven()) {
            for (byte[] body : outputForms(address)) {
              ConwayBlockBody decoded =
                  assertDoesNotThrow(
                      () -> ConwayBlockBody.decode(block(body), true, BABBAGE), hex(address));
              assertTrue(decoded.transactions().get(0).decoded(), hex(address));
            }
          }
        });
  }

  /**
   * (+) Only a block known to be Babbage is read at 7: an Alonzo block (5) and a pre-Conway block
   * of unknown era (9, the era-neutral entries) keep the lenient reading, and so do the re-read and
   * a stored output. The collateral-return body is the one exception: key 16 is a Babbage key, and
   * the Alonzo decoder refuses it (cardano-ledger `invalidField`), so at 5 it refuses the block.
   */
  @Test
  void otherEraVersionsAndTheRereadKeepTheLenientReading() {
    withSwitchOn(
        () -> {
          for (byte[] address : trailingBytes()) {
            for (byte[] body :
                List.of(body(mapOutput(address)), body(legacyOutput(address)))) {
              for (int version : new int[] {2, 3, 4, ALONZO, UNKNOWN}) {
                assertDoesNotThrow(
                    () -> ConwayBlockBody.decode(block(body), true, version),
                    hex(address) + " at " + version);
              }
              assertDoesNotThrow(() -> ConwayTx.decodeBody(body, true), hex(address));
            }
            byte[] collateral = collateralReturnBody(mapOutput(address));
            for (int version : new int[] {2, 3, 4, UNKNOWN}) {
              assertDoesNotThrow(
                  () -> ConwayBlockBody.decode(block(collateral), true, version),
                  hex(address) + " at " + version);
            }
            IllegalStateException refused =
                assertThrows(
                    IllegalStateException.class,
                    () -> ConwayBlockBody.decode(block(collateral), true, ALONZO),
                    hex(address) + " at " + ALONZO);
            assertTrue(refused.getMessage().contains("key 16"), refused.getMessage());
            assertDoesNotThrow(() -> ConwayTx.decodeBody(collateral, true), hex(address));
            assertDoesNotThrow(() -> ConwayTx.decodeTxOutEntry(mapOutput(address)), hex(address));
          }
        });
  }

  /** (+) With the switch off a Babbage block keeps the lenient reading (the old behaviour). */
  @Test
  void withTheSwitchOffABabbageBlockKeepsTheLenientReading() throws IOException {
    List<byte[]> real = realSegments(realBlock());
    List<byte[]> tampered = withTrailingByte(real, firstShelleyAddress(real));
    withSwitch(
        "false",
        () -> {
          for (byte[] address : trailingBytes()) {
            for (byte[] body : outputForms(address)) {
              assertDoesNotThrow(
                  () -> ConwayBlockBody.decode(block(body), true, BABBAGE), hex(address));
            }
          }
          assertDoesNotThrow(() -> ConwayBlockBody.decode(tampered, true, BABBAGE));
          return null;
        });
  }

  /** (-) The version-7 reading is the default: with no property set a Babbage block refuses it. */
  @Test
  void theVersion7ReadingIsTheDefault() {
    withSwitch(
        null,
        () -> {
          for (byte[] address : trailingBytes()) {
            assertThrows(
                TxFieldRefused.class,
                () -> ConwayBlockBody.decode(block(body(mapOutput(address))), true, BABBAGE),
                hex(address));
          }
          return null;
        });
  }

  /** (+) The switch never touches a Conway output: it is judged at 9 either way (F4). */
  @Test
  void aConwayOutputIsJudgedAtNineWhateverTheSwitch() {
    for (String value : new String[] {"true", "false"}) {
      withSwitch(
          value,
          () -> {
            for (byte[] address : trailingBytes()) {
              assertThrows(
                  TxFieldRefused.class,
                  () -> ConwayBlockBody.decode(block(body(mapOutput(address))), false, 9),
                  hex(address));
            }
            // An over-wide pointer: admitted at 7 (Babbage) but refused at 9 (Conway).
            assertThrows(
                TxFieldRefused.class,
                () -> ConwayBlockBody.decode(block(body(mapOutput(MARY_WIDE_POINTER))), false, 9));
            return null;
          });
    }
  }
}
