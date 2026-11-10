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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Adversarial contract for the bounded, implementation-opaque ledger snapshot facade. */
final class LedgerSnapshotReaderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] PPARAMS =
      new CborWriter().writeArrayHeader(2).writeUInt(44).writeUInt(155_381).toByteArray();
  private static final LedgerSnapshotReader.Limits LIMITS =
      new LedgerSnapshotReader.Limits(
          1 << 20, 1 << 20, 100, 1 << 16, 1 << 16, 100, 1 << 16, 1 << 16);

  private static final String ENTERPRISE =
      "1d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf";
  private static final String ADA_VALUE = "0200eedd01";
  private static final byte[] TAG0 = HEX.parseHex("00" + ENTERPRISE + ADA_VALUE);
  private static final byte[] TAG1 =
      HEX.parseHex(
          "01"
              + ENTERPRISE
              + ADA_VALUE
              + "1111111111111111111111111111111111111111111111111111111111111111");
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");
  private static final byte[] TAG3 =
      concat(
          withFirst(TAG2, 3),
          HEX.parseHex("2222222222222222222222222222222222222222222222222222222222222222"));
  private static final byte[] TAG4 =
      HEX.parseHex("04" + ENTERPRISE + ADA_VALUE + "0180"); // inline datum: uint(0)
  private static final byte[] TAG5_NATIVE =
      HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "00" + "00" + "03" + "820000");
  private static final byte[] TAG5_V1 =
      HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "01" + "33".repeat(32) + "010002aabb");
  private static final byte[] TAG5_V2 =
      HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "02" + "0180" + "010102aabb");
  private static final byte[] TAG5_V3 =
      HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "00" + "010202aabb");

  @TempDir Path temp;

  @Test
  void opensValidatedSnapshotAndStreamsDefiniteTableWithExactHeader() throws Exception {
    byte[] hash = filled(0xA5, 32);
    byte[] state = stateAt(42, hash, 0, PPARAMS);
    Path snapshot = writeSnapshot(temp, state, table(false, List.of(TAG0, TAG1)), true);

    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, 0, LIMITS)) {
      LedgerSnapshotReader.Header header = reader.header();
      LedgerSnapshotReader.At at =
          assertInstanceOf(LedgerSnapshotReader.At.class, header.frontier());
      assertEquals(42, at.slot());
      assertEquals(0, at.blockNo(), "block zero is a valid frontier");
      assertArrayEquals(hash, at.hash());
      assertArrayEquals(PPARAMS, header.rawProtocolParametersCbor());

      byte[] callerCopy = header.rawProtocolParametersCbor();
      callerCopy[0] ^= 0x7F;
      assertArrayEquals(PPARAMS, header.rawProtocolParametersCbor(), "header owns its raw pparams");

      try (LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
        assertEquals(OptionalLong.of(2), cursor.declaredCount());
        assertEquals(0, cursor.consumed());
        LedgerSnapshotReader.Output first = cursor.next();
        assertEquals(1, cursor.consumed());
        assertArrayEquals(filled(1, 32), first.reference().transactionId());
        assertEquals(0, first.reference().index());
        assertEquals(29, first.address().length);
        assertEquals(0, first.address()[0] & 0x0F);
        assertTrue(first.lovelace() > 0);
        assertEquals(new LedgerSnapshotReader.NoDatum(), first.datum());
        assertTrue(first.referenceScript().isEmpty());

        LedgerSnapshotReader.Output second = cursor.next();
        assertInstanceOf(LedgerSnapshotReader.DatumHash.class, second.datum());
        assertFalse(cursor.hasNext());
        assertEquals(2, cursor.consumed());
        assertThrows(java.util.NoSuchElementException.class, cursor::next);
      }
    }
  }

  @Test
  void supportsOriginAndLegacyFlatIndefiniteTable() throws Exception {
    byte[] state = stateOrigin(PPARAMS);
    Path snapshot = writeSnapshot(temp, state, table(true, List.of(TAG0)), false);

    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, 1, LIMITS);
        LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
      assertInstanceOf(LedgerSnapshotReader.Origin.class, reader.header().frontier());
      assertEquals(OptionalLong.empty(), cursor.declaredCount());
      LedgerSnapshotReader.Output output = cursor.next();
      assertEquals(0, output.address()[0] & 0x0F, "full addresses retain their own network nibble");
      assertFalse(cursor.hasNext());
    }
  }

  @Test
  void decodesAllTxOutDatumAndReferenceScriptConstructors() throws Exception {
    List<byte[]> values =
        List.of(TAG0, TAG1, TAG2, TAG3, TAG4, TAG5_NATIVE, TAG5_V1, TAG5_V2, TAG5_V3);
    Path snapshot =
        writeSnapshot(temp, stateAt(7, filled(7, 32), 9, PPARAMS), table(false, values), true);

    List<LedgerSnapshotReader.Output> outputs = new ArrayList<>();
    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, 0, LIMITS);
        LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
      while (cursor.hasNext()) {
        outputs.add(cursor.next());
      }
    }

    assertEquals(values.size(), outputs.size());
    assertInstanceOf(LedgerSnapshotReader.NoDatum.class, outputs.get(0).datum());
    assertInstanceOf(LedgerSnapshotReader.DatumHash.class, outputs.get(1).datum());
    assertInstanceOf(LedgerSnapshotReader.NoDatum.class, outputs.get(2).datum());
    assertInstanceOf(LedgerSnapshotReader.DatumHash.class, outputs.get(3).datum());
    assertInstanceOf(LedgerSnapshotReader.InlineDatum.class, outputs.get(4).datum());
    assertInstanceOf(
        LedgerSnapshotReader.NativeScript.class, outputs.get(5).referenceScript().orElseThrow());
    assertEquals(
        LedgerSnapshotReader.PlutusLanguage.V1,
        assertInstanceOf(
                LedgerSnapshotReader.PlutusScript.class,
                outputs.get(6).referenceScript().orElseThrow())
            .language());
    assertInstanceOf(LedgerSnapshotReader.DatumHash.class, outputs.get(6).datum());
    assertEquals(
        LedgerSnapshotReader.PlutusLanguage.V2,
        assertInstanceOf(
                LedgerSnapshotReader.PlutusScript.class,
                outputs.get(7).referenceScript().orElseThrow())
            .language());
    assertInstanceOf(LedgerSnapshotReader.InlineDatum.class, outputs.get(7).datum());
    assertEquals(
        LedgerSnapshotReader.PlutusLanguage.V3,
        assertInstanceOf(
                LedgerSnapshotReader.PlutusScript.class,
                outputs.get(8).referenceScript().orElseThrow())
            .language());
    assertInstanceOf(LedgerSnapshotReader.NoDatum.class, outputs.get(8).datum());

    assertEquals(57, outputs.get(2).address().length);
    assertEquals(0, outputs.get(2).address()[0] & 0x0F);
  }

  /**
   * A reconstructed tag-2/3 address takes its network from bit 1 of the Addr28Extra's last word
   * (set for Mainnet), not from the caller's id: cardano-ledger 9df9f98c, Alonzo/TxOut.hs:132
   * {@code network = if d testBit 1 then Mainnet else Testnet} and :265-268 {@code
   * encodeAddress28} (ZD140).
   */
  @Test
  void compactAddressesTakeTheirNetworkFromTheAddr28Extra() throws Exception {
    byte[] state = stateAt(7, filled(7, 32), 9, PPARAMS);
    int w3Low = 2 + 28 + 24; // tag, stake tag + hash, w0..w2: the low byte of w3
    byte[] testnetOut = TAG2.clone();
    testnetOut[w3Low] &= ~0x02;
    byte[] mainnetOut = TAG2.clone();
    mainnetOut[w3Low] |= 0x02;
    Path testnetSnap =
        writeSnapshot(temp.resolve("testnet"), state, table(false, List.of(testnetOut)), true);
    Path mainnetSnap =
        writeSnapshot(temp.resolve("mainnet"), state, table(false, List.of(mainnetOut)), true);

    byte[][] testnet = new byte[2][];
    byte[][] mainnet = new byte[2][];
    for (int caller = 0; caller <= 1; caller++) {
      try (LedgerSnapshotReader r = LedgerSnapshotReader.open(testnetSnap, caller, LIMITS);
          LedgerSnapshotReader.OutputCursor c = r.openOutputs()) {
        testnet[caller] = c.next().address();
      }
      try (LedgerSnapshotReader r = LedgerSnapshotReader.open(mainnetSnap, caller, LIMITS);
          LedgerSnapshotReader.OutputCursor c = r.openOutputs()) {
        mainnet[caller] = c.next().address();
      }
    }
    byte[] body = Arrays.copyOfRange(testnet[0], 1, testnet[0].length);
    for (int caller = 0; caller <= 1; caller++) {
      assertEquals(0, testnet[caller][0] & 0x0F);
      assertEquals(1, mainnet[caller][0] & 0x0F);
      assertArrayEquals(body, Arrays.copyOfRange(testnet[caller], 1, testnet[caller].length));
      assertArrayEquals(body, Arrays.copyOfRange(mainnet[caller], 1, mainnet[caller].length));
    }
    assertNotEquals(testnet[0][0], mainnet[0][0]);
  }

  /**
   * ZD127 follow-up: a Conway snapshot's reference script carries Plutus Language 0..2 only
   * (cardano-ledger 9df9f98c, Conway/Scripts.hs:193-200); Language 3 (PlutusV4) is a Dijkstra tag.
   */
  @Test
  void aConwaySnapshotRefusesAPlutusV4ReferenceScriptLanguage() throws Exception {
    byte[] state = stateAt(7, filled(7, 32), 9, PPARAMS);
    byte[] v4 = HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "00" + "010302aabb");
    Path snapshot = writeSnapshot(temp.resolve("v4"), state, table(false, List.of(v4)), true);
    assertCursorFormat(snapshot, LIMITS, 0);
    // (+) the same output with Language 2 (PlutusV3) still opens
    byte[] v3 = HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "00" + "010202aabb");
    Path ok = writeSnapshot(temp.resolve("v3"), state, table(false, List.of(v3)), true);
    try (LedgerSnapshotReader r = LedgerSnapshotReader.open(ok, 0, LIMITS);
        LedgerSnapshotReader.OutputCursor c = r.openOutputs()) {
      assertEquals(
          LedgerSnapshotReader.PlutusLanguage.V3,
          assertInstanceOf(
                  LedgerSnapshotReader.PlutusScript.class, c.next().referenceScript().orElseThrow())
              .language());
    }
  }

  @Test
  void reconstructsAllCompactBaseAddressCredentialCombinations() throws Exception {
    byte[] state = stateOrigin(PPARAMS);
    List<byte[]> packed = new ArrayList<>();
    List<Integer> expectedHeaders = new ArrayList<>();
    for (int stakeTag = 0; stakeTag <= 1; stakeTag++) {
      for (boolean paymentScript : List.of(false, true)) {
        byte[] output = TAG2.clone();
        output[1] = (byte) stakeTag;
        int packedPaymentStart = 2 + 28;
        if (paymentScript) {
          output[packedPaymentStart + 24] &= (byte) 0xFE;
        } else {
          output[packedPaymentStart + 24] |= 0x01;
        }
        packed.add(output);
        expectedHeaders.add((stakeTag == 0 ? 0x20 : 0) | (paymentScript ? 0x10 : 0));
      }
    }
    Path snapshot = writeSnapshot(temp, state, table(false, packed), true);
    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, 0, LIMITS);
        LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
      for (int expected : expectedHeaders) {
        assertEquals(expected, cursor.next().address()[0] & 0xF0);
      }
      assertFalse(cursor.hasNext());
    }
  }

  @Test
  void enforcesSingleActiveCursorLifecycleAndCreatorThread() throws Exception {
    Path snapshot = writeSnapshot(temp, stateOrigin(PPARAMS), table(false, List.of(TAG0)), true);
    LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, 0, LIMITS);
    LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs();
    assertThrows(IllegalStateException.class, reader::openOutputs);

    try (var executor = Executors.newSingleThreadExecutor()) {
      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> executor.submit(cursor::hasNext).get());
      assertInstanceOf(IllegalStateException.class, failure.getCause());
      ExecutionException readerFailure =
          assertThrows(ExecutionException.class, () -> executor.submit(reader::header).get());
      assertInstanceOf(IllegalStateException.class, readerFailure.getCause());
    }

    cursor.close();
    assertThrows(IllegalStateException.class, cursor::hasNext);
    try (LedgerSnapshotReader.OutputCursor reopened = reader.openOutputs()) {
      assertTrue(reopened.hasNext());
    }

    LedgerSnapshotReader.OutputCursor active = reader.openOutputs();
    reader.close();
    assertThrows(IllegalStateException.class, active::hasNext);
    assertThrows(IllegalStateException.class, reader::openOutputs);
  }

  @Test
  void nonCreatorReaderCloseSerializesWithCursorUseAndIsIdempotent() throws Exception {
    Path snapshot = writeSnapshot(temp, stateOrigin(PPARAMS), table(false, List.of(TAG0)), true);
    LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, 0, LIMITS);
    LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs();
    try (var executor = Executors.newSingleThreadExecutor()) {
      Future<?> close;
      synchronized (cursor) {
        close =
            executor.submit(
                () -> {
                  reader.close();
                  return null;
                });
        assertThrows(TimeoutException.class, () -> close.get(100, TimeUnit.MILLISECONDS));
      }
      close.get();
      executor
          .submit(
              () -> {
                reader.close();
                return null;
              })
          .get();
    }
    assertThrows(IllegalStateException.class, cursor::hasNext);
  }

  @Test
  void rejectsMetadataAndFilesystemBoundaryFailuresWithoutHidingIo() throws Exception {
    Path missing = temp.resolve("missing");
    Files.createDirectories(missing);
    assertThrows(NoSuchFileException.class, () -> LedgerSnapshotReader.open(missing, 0, LIMITS));

    byte[] state = stateOrigin(PPARAMS);
    Path wrongBackend =
        writeSnapshot(temp.resolve("backend"), state, table(false, List.of()), true);
    Files.writeString(wrongBackend.resolve("meta"), meta("rocksdb", 1, crc32(state)));
    assertFormatAt(
        wrongBackend.resolve("meta"), () -> LedgerSnapshotReader.open(wrongBackend, 0, LIMITS));

    Path wrongCodec = writeSnapshot(temp.resolve("codec"), state, table(false, List.of()), true);
    Files.writeString(wrongCodec.resolve("meta"), meta("utxohd-mem", 2, crc32(state)));
    assertFormatAt(
        wrongCodec.resolve("meta"), () -> LedgerSnapshotReader.open(wrongCodec, 0, LIMITS));

    Path wrongCrc = writeSnapshot(temp.resolve("crc"), state, table(false, List.of()), true);
    Files.writeString(wrongCrc.resolve("meta"), meta("utxohd-mem", 1, crc32(state) + 1));
    assertFormatAt(wrongCrc.resolve("state"), () -> LedgerSnapshotReader.open(wrongCrc, 0, LIMITS));

    Path link = temp.resolve("link");
    Files.createDirectories(link);
    Files.write(link.resolve("actual-state"), state);
    try {
      Files.createSymbolicLink(link.resolve("state"), Path.of("actual-state"));
    } catch (UnsupportedOperationException | IOException e) {
      Assumptions.abort("symbolic links unavailable: " + e);
    }
    Files.writeString(link.resolve("meta"), meta("utxohd-mem", 1, crc32(state)));
    Files.write(link.resolve("tables"), table(false, List.of()));
    assertFormatAt(link.resolve("state"), () -> LedgerSnapshotReader.open(link, 0, LIMITS));

    for (String member : List.of("meta", "tables/tvar")) {
      Path symlinked =
          writeSnapshot(
              temp.resolve("link-" + member.replace('/', '-')),
              state,
              table(false, List.of()),
              true);
      Path target = symlinked.resolve(member);
      Path actual = target.resolveSibling(target.getFileName() + "-actual");
      Files.move(target, actual);
      try {
        Files.createSymbolicLink(target, actual.getFileName());
      } catch (UnsupportedOperationException | IOException e) {
        Assumptions.abort("symbolic links unavailable: " + e);
      }
      assertFormatAt(target, () -> LedgerSnapshotReader.open(symlinked, 0, LIMITS));
    }
  }

  @Test
  void appliesFileOutputAndPerValueBounds() throws Exception {
    byte[] state = stateOrigin(PPARAMS);
    Path snapshot =
        writeSnapshot(temp.resolve("state"), state, table(false, List.of(TAG0, TAG1)), true);
    LedgerSnapshotReader.Limits stateLimit =
        new LedgerSnapshotReader.Limits(
            state.length - 1L, 1 << 20, 100, 1 << 16, 1 << 16, 100, 1 << 16, 1 << 16);
    assertFormatAt(
        snapshot.resolve("state"), () -> LedgerSnapshotReader.open(snapshot, 0, stateLimit));

    LedgerSnapshotReader.Limits tableLimit =
        new LedgerSnapshotReader.Limits(1 << 20, 1, 100, 1 << 16, 1 << 16, 100, 1 << 16, 1 << 16);
    assertFormatAt(
        snapshot.resolve("tables/tvar"), () -> LedgerSnapshotReader.open(snapshot, 0, tableLimit));

    LedgerSnapshotReader.Limits outputLimit =
        new LedgerSnapshotReader.Limits(
            1 << 20, 1 << 20, 1, 1 << 16, 1 << 16, 100, 1 << 16, 1 << 16);
    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, 0, outputLimit)) {
      assertFormatAt(snapshot.resolve("tables/tvar"), reader::openOutputs);
    }

    Path perValue =
        writeSnapshot(temp.resolve("value"), state, table(false, List.of(TAG5_V2)), true);
    LedgerSnapshotReader.Limits memPackLimit =
        new LedgerSnapshotReader.Limits(1 << 20, 1 << 20, 1, 8, 1 << 16, 100, 1 << 16, 1 << 16);
    assertCursorFormat(perValue, memPackLimit, 0);

    LedgerSnapshotReader.Limits datumLimit =
        new LedgerSnapshotReader.Limits(1 << 20, 1 << 20, 1, 1 << 16, 1 << 16, 100, 0, 1 << 16);
    assertCursorFormat(perValue, datumLimit, 0);

    LedgerSnapshotReader.Limits scriptLimit =
        new LedgerSnapshotReader.Limits(1 << 20, 1 << 20, 1, 1 << 16, 1 << 16, 100, 1 << 16, 1);
    assertCursorFormat(perValue, scriptLimit, 0);
  }

  @Test
  void rejectsMalformedTableFramingKeysValuesAndTrailingDataAtOrdinal() throws Exception {
    byte[] state = stateOrigin(PPARAMS);
    List<byte[]> malformedTables =
        List.of(
            new CborWriter().writeArrayHeader(0).toByteArray(),
            concat(table(false, List.of()), new byte[] {0}),
            rawTable(new byte[32], TAG0),
            rawTable(new byte[41], TAG0),
            rawTable(txIn(1, 0), new byte[] {6}),
            rawTable(txIn(1, 0), Arrays.copyOf(TAG0, TAG0.length - 1)),
            rawTable(concat(filled(1, 32), HEX.parseHex("ffffffffffffffff")), TAG0));
    for (int i = 0; i < malformedTables.size(); i++) {
      Path snapshot = writeSnapshot(temp.resolve("bad-" + i), state, malformedTables.get(i), true);
      try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, 0, LIMITS)) {
        if (i == 1) {
          try (LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
            LedgerSnapshotReader.SnapshotFormatException failure =
                assertThrows(LedgerSnapshotReader.SnapshotFormatException.class, cursor::hasNext);
            assertEquals(OptionalLong.empty(), failure.ordinal());
          }
        } else if (i < 2) {
          assertFormatAt(snapshot.resolve("tables/tvar"), reader::openOutputs);
        } else {
          assertCursorFormat(reader, snapshot.resolve("tables/tvar"), 0);
        }
      }
    }
  }

  @Test
  void enforcesIndefiniteOutputBoundAndTxInCanonicalUnsignedRange() throws Exception {
    byte[] state = stateOrigin(PPARAMS);
    LedgerSnapshotReader.Limits oneOutput =
        new LedgerSnapshotReader.Limits(
            1 << 20, 1 << 20, 1, 1 << 16, 1 << 16, 100, 1 << 16, 1 << 16);
    Path tooMany =
        writeSnapshot(
            temp.resolve("indefinite-limit"), state, table(true, List.of(TAG0, TAG0)), true);
    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(tooMany, 0, oneOutput);
        LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
      cursor.next();
      LedgerSnapshotReader.SnapshotFormatException failure =
          assertThrows(LedgerSnapshotReader.SnapshotFormatException.class, cursor::hasNext);
      assertEquals(OptionalLong.of(1), failure.ordinal());
    }

    byte[] multiByte = concat(filled(1, 32), HEX.parseHex("0100"));
    byte[] maximum = concat(filled(2, 32), HEX.parseHex("ffff"));
    Path valid =
        writeSnapshot(
            temp.resolve("txin-range"),
            state,
            rawTableEntries(List.of(multiByte, maximum), List.of(TAG0, TAG0)),
            true);
    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(valid, 0, LIMITS);
        LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
      assertEquals(256, cursor.next().reference().index());
      assertEquals(65_535, cursor.next().reference().index()); // Word16 TxIx maximum
      assertFalse(cursor.hasNext());
    }

    Path leadingZero =
        writeSnapshot(
            temp.resolve("txin-leading-zero"),
            state,
            // The old variable-length 1-byte index: not the reference 2-byte BigEndianTxIx.
            rawTable(concat(filled(3, 32), HEX.parseHex("01")), TAG0),
            true);
    assertCursorFormat(leadingZero, LIMITS, 0);
  }

  @Test
  void decodeFailureReleasesCursorForASecondBoundedAttempt() throws Exception {
    byte[] state = stateOrigin(PPARAMS);
    Path malformed =
        writeSnapshot(
            temp.resolve("decode-reopen"),
            state,
            rawTable(txIn(1, 0), Arrays.copyOf(TAG0, TAG0.length - 1)),
            true);
    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(malformed, 0, LIMITS)) {
      assertCursorFormat(reader, malformed.resolve("tables/tvar"), 0);
      assertCursorFormat(reader, malformed.resolve("tables/tvar"), 0);
    }
  }

  @Test
  void publicSurfaceIsClosedOverFacadeAndJdkTypes() {
    Set<String> forbidden =
        Set.of(
            "SnapshotLoader",
            "MemPackTxOut",
            "Transaction",
            "UtxoEntry",
            "MultiAsset",
            "AssetId",
            "WitnessSet",
            "CborReader",
            "CborWriter",
            "MemorySegment",
            "Arena",
            "FileChannel");
    List<String> exposed = new ArrayList<>();
    for (Class<?> type : facadeTypes()) {
      for (Method method : type.getMethods()) {
        if (method.getDeclaringClass() != Object.class) {
          exposed.add(method.getGenericReturnType().getTypeName());
          for (Type parameter : method.getGenericParameterTypes()) {
            exposed.add(parameter.getTypeName());
          }
        }
      }
      for (Executable constructor : type.getConstructors()) {
        for (Type parameter : constructor.getGenericParameterTypes()) {
          exposed.add(parameter.getTypeName());
        }
      }
    }
    forbidden.forEach(
        name ->
            assertTrue(
                exposed.stream().noneMatch(signature -> signature.contains(name)),
                () -> name + " leaked through " + exposed));
    assertFalse(Modifier.isPublic(LedgerSnapshotCodec.class.getModifiers()));
  }

  private static List<Class<?>> facadeTypes() {
    return List.of(
        LedgerSnapshotReader.class,
        LedgerSnapshotReader.Limits.class,
        LedgerSnapshotReader.Header.class,
        LedgerSnapshotReader.Frontier.class,
        LedgerSnapshotReader.Origin.class,
        LedgerSnapshotReader.At.class,
        LedgerSnapshotReader.InputRef.class,
        LedgerSnapshotReader.Asset.class,
        LedgerSnapshotReader.Datum.class,
        LedgerSnapshotReader.NoDatum.class,
        LedgerSnapshotReader.DatumHash.class,
        LedgerSnapshotReader.InlineDatum.class,
        LedgerSnapshotReader.ReferenceScript.class,
        LedgerSnapshotReader.NativeScript.class,
        LedgerSnapshotReader.PlutusScript.class,
        LedgerSnapshotReader.PlutusLanguage.class,
        LedgerSnapshotReader.Output.class,
        LedgerSnapshotReader.OutputCursor.class,
        LedgerSnapshotReader.SnapshotFormatException.class);
  }

  private void assertCursorFormat(Path snapshot, LedgerSnapshotReader.Limits limits, long ordinal)
      throws Exception {
    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, 0, limits)) {
      assertCursorFormat(reader, snapshot.resolve("tables/tvar"), ordinal);
    }
  }

  private static void assertCursorFormat(LedgerSnapshotReader reader, Path table, long ordinal)
      throws Exception {
    try (LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
      LedgerSnapshotReader.SnapshotFormatException failure =
          assertThrows(LedgerSnapshotReader.SnapshotFormatException.class, cursor::next);
      assertEquals(table, failure.path());
      assertEquals(OptionalLong.of(ordinal), failure.ordinal());
    }
  }

  private static void assertFormatAt(Path path, ThrowingCall call) {
    LedgerSnapshotReader.SnapshotFormatException failure =
        assertThrows(LedgerSnapshotReader.SnapshotFormatException.class, call::run);
    assertEquals(path, failure.path());
    assertTrue(failure.getMessage().contains(path.toString()), failure.getMessage());
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private static Path writeSnapshot(Path root, byte[] state, byte[] table, boolean nestedTable)
      throws IOException {
    Files.createDirectories(root);
    Files.write(root.resolve("state"), state);
    Files.writeString(root.resolve("meta"), meta("utxohd-mem", 1, crc32(state)));
    if (nestedTable) {
      Files.createDirectories(root.resolve("tables"));
      Files.write(root.resolve("tables/tvar"), table);
    } else {
      Files.write(root.resolve("tables"), table);
    }
    return root;
  }

  private static String meta(String backend, int codec, long checksum) {
    return "{\"backend\":\""
        + backend
        + "\",\"checksum\":"
        + checksum
        + ",\"tablesCodecVersion\":"
        + codec
        + "}";
  }

  private static long crc32(byte[] bytes) {
    CRC32 crc = new CRC32();
    crc.update(bytes);
    return crc.getValue();
  }

  private static byte[] table(boolean indefinite, List<byte[]> values) {
    CborWriter writer = new CborWriter().writeArrayHeader(1);
    if (indefinite) {
      writer.beginIndefiniteMap();
    } else {
      writer.writeMapHeader(values.size());
    }
    for (int i = 0; i < values.size(); i++) {
      writer.writeBytes(txIn(i + 1, i)).writeBytes(values.get(i));
    }
    if (indefinite) {
      writer.writeBreak();
    }
    return writer.toByteArray();
  }

  private static byte[] rawTable(byte[] key, byte[] value) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeMapHeader(1)
        .writeBytes(key)
        .writeBytes(value)
        .toByteArray();
  }

  private static byte[] rawTableEntries(List<byte[]> keys, List<byte[]> values) {
    CborWriter writer = new CborWriter().writeArrayHeader(1).writeMapHeader(keys.size());
    for (int i = 0; i < keys.size(); i++) {
      writer.writeBytes(keys.get(i)).writeBytes(values.get(i));
    }
    return writer.toByteArray();
  }

  /** A 34-byte {@code BigEndianTxIn} key: the tx id ‖ the 2-byte big-endian index. */
  private static byte[] txIn(int fill, long index) {
    return concat(filled(fill, 32), new byte[] {(byte) (index >>> 8), (byte) index});
  }

  private static byte[] stateOrigin(byte[] pparams) {
    return state(pparams, new CborWriter().writeArrayHeader(0).toByteArray());
  }

  private static byte[] stateAt(long slot, byte[] hash, long blockNo, byte[] pparams) {
    byte[] tip =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(6)
            .writeArrayHeader(3)
            .writeUInt(slot)
            .writeBytes(hash)
            .writeUInt(blockNo)
            .toByteArray();
    return state(pparams, tip);
  }

  private static byte[] state(byte[] pparams, byte[] tip) {
    byte[] ledger =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeMapHeader(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeEncoded(pparams)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeEncoded(ledger)
        .writeArrayHeader(2)
        .writeEncoded(tip)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] filled(int value, int length) {
    byte[] result = new byte[length];
    Arrays.fill(result, (byte) value);
    return result;
  }

  private static byte[] withFirst(byte[] source, int first) {
    byte[] result = source.clone();
    result[0] = (byte) first;
    return result;
  }

  private static byte[] concat(byte[]... arrays) {
    int length = Arrays.stream(arrays).mapToInt(a -> a.length).sum();
    byte[] result = new byte[length];
    int offset = 0;
    for (byte[] array : arrays) {
      System.arraycopy(array, 0, result, offset, array.length);
      offset += array.length;
    }
    return result;
  }

  @SuppressWarnings("unused")
  private static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }
}
