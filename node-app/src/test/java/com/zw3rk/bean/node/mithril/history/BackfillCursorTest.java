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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link BackfillCursor} — format round-trip, persistence, and fail-closed corruption handling. */
final class BackfillCursorTest {

  private static byte[] hash32(int fill) {
    byte[] b = new byte[32];
    Arrays.fill(b, (byte) fill);
    return b;
  }

  @Test
  void encodeDecodeRoundTrips() {
    BackfillCursor cursor = new BackfillCursor(207, 4_492_799, hash32(0x42), 0, List.of());
    BackfillCursor decoded = BackfillCursor.decode(cursor.encode());
    assertEquals(cursor.lastProcessedChunk(), decoded.lastProcessedChunk());
    assertEquals(cursor.lastBlockNo(), decoded.lastBlockNo());
    assertArrayEquals(cursor.lastBlockHash(), decoded.lastBlockHash());
  }

  @Test
  void rejectsAWrongLengthHash() {
    assertThrows(
        IllegalArgumentException.class, () -> new BackfillCursor(0, 0, new byte[31], 0, List.of()));
  }

  @Test
  void loadOfAMissingFileIsEmpty(@TempDir Path dir) throws IOException {
    assertEquals(Optional.empty(), BackfillCursor.load(dir.resolve("backfill.cursor")));
  }

  @Test
  void savesAndLoadsAcrossAFreshRead(@TempDir Path dir) throws IOException {
    Path path = dir.resolve("backfill.cursor");
    BackfillCursor cursor = new BackfillCursor(1, 21_599, hash32(0x7a), 0, List.of());
    cursor.save(path);
    BackfillCursor loaded = BackfillCursor.load(path).orElseThrow();
    assertEquals(cursor.lastProcessedChunk(), loaded.lastProcessedChunk());
    assertEquals(cursor.lastBlockNo(), loaded.lastBlockNo());
    assertArrayEquals(cursor.lastBlockHash(), loaded.lastBlockHash());
  }

  @Test
  void loadFailsClosedOnACorruptCursor(@TempDir Path dir) throws IOException {
    Path path = dir.resolve("backfill.cursor");
    new BackfillCursor(0, 0, hash32(0x01), 0, List.of()).save(path);
    byte[] bytes = Files.readAllBytes(path);
    bytes[bytes.length - 1] ^= 0xFF; // flip a CRC byte
    Files.write(path, bytes);
    assertThrows(IOException.class, () -> BackfillCursor.load(path));
  }

  @Test
  void savingOverwritesThePreviousCursorAtomically(@TempDir Path dir) throws IOException {
    Path path = dir.resolve("backfill.cursor");
    new BackfillCursor(0, 0, hash32(0x01), 0, List.of()).save(path);
    new BackfillCursor(5, 1000, hash32(0x02), 0, List.of()).save(path);
    BackfillCursor loaded = BackfillCursor.load(path).orElseThrow();
    assertEquals(5, loaded.lastProcessedChunk());
    assertTrue(
        Files.list(dir).noneMatch(p -> p.toString().endsWith(".tmp")), "no leftover temp file");
  }

  private static List<TxRangeAccumulator.TxEntry> entries() {
    return List.of(
        new TxRangeAccumulator.TxEntry(6316, hash32(0xAA)),
        new TxRangeAccumulator.TxEntry(6316, hash32(0x01)),
        new TxRangeAccumulator.TxEntry(6320, hash32(0xBB)));
  }

  @Test
  void theOpenRangeSurvivesAnEncodeDecodeRoundTrip() {
    BackfillCursor cursor = new BackfillCursor(0, 6320, hash32(0x42), 6315, entries());
    BackfillCursor decoded = BackfillCursor.decode(cursor.encode());
    assertEquals(6315, decoded.openRangeStart());
    assertEquals(3, decoded.openEntries().size());
    for (int i = 0; i < 3; i++) {
      assertEquals(entries().get(i).blockNo(), decoded.openEntries().get(i).blockNo());
      assertArrayEquals(entries().get(i).txHash(), decoded.openEntries().get(i).txHash());
    }
  }

  @Test
  void theOpenRangeSurvivesSaveAndLoad(@TempDir Path dir) throws IOException {
    Path path = dir.resolve("backfill.cursor");
    new BackfillCursor(0, 6320, hash32(0x42), 6315, entries()).save(path);
    assertEquals(3, BackfillCursor.load(path).orElseThrow().openEntries().size());
  }

  @Test
  void rejectsAnOpenRangeStartThatIsNotFifteenAligned() {
    assertThrows(
        IllegalArgumentException.class, () -> new BackfillCursor(0, 7, hash32(0x42), 7, List.of()));
  }

  @Test
  void rejectsAnEntryOutsideTheOpenRange() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new BackfillCursor(0, 6330, hash32(0x42), 6330, entries()));
  }

  @Test
  void refusesAV1Cursor() {
    byte[] v1 = new BackfillCursor(0, 0, hash32(1), 0, List.of()).encode();
    v1[11] = 1; // version field low byte (magic 8 + int 4): 2 -> 1
    assertThrows(IllegalArgumentException.class, () -> BackfillCursor.decode(v1));
  }
}
