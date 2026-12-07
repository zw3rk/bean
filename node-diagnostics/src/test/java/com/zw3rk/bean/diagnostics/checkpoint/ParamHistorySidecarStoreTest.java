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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * PARAM-RESTORE (phase 2): {@link ParamHistorySidecarStore}, in the shape of the pulser sidecar's
 * tests. The file is bound to the checkpoint's settled point, is hash-checked, and every way of
 * being unusable is an empty load with a reason; none of them throws.
 */
final class ParamHistorySidecarStoreTest {

  private static final byte[] PAYLOAD = {1, 2, 3, 4, 5};

  @TempDir Path dir;

  private static Point point(long slot, int fill) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) fill);
    return new Point(slot, hash);
  }

  @Test
  void aWrittenSidecarLoadsForItsOwnPoint() throws IOException {
    ParamHistorySidecarStore.write(dir, point(500, 7), PAYLOAD);
    assertArrayEquals(PAYLOAD, ParamHistorySidecarStore.load(dir, point(500, 7)).orElseThrow());
    assertTrue(ParamHistorySidecarStore.probe(dir, point(500, 7)).present());
  }

  @Test
  void aMissingFileIsEmptyWithAReason() {
    ParamHistorySidecarStore.Probe probe = ParamHistorySidecarStore.probe(dir, point(500, 7));
    assertFalse(probe.present());
    assertTrue(probe.reason().contains("no ledger-checkpoint.params"), probe.reason());
  }

  @Test
  void anotherSlotOrAnotherHashIsEmpty() throws IOException {
    ParamHistorySidecarStore.write(dir, point(500, 7), PAYLOAD);
    ParamHistorySidecarStore.Probe otherSlot = ParamHistorySidecarStore.probe(dir, point(501, 7));
    assertFalse(otherSlot.present());
    assertTrue(otherSlot.reason().contains("slot 500"), otherSlot.reason());
    assertTrue(ParamHistorySidecarStore.load(dir, point(500, 8)).isEmpty());
  }

  @Test
  void aFlippedByteFailsTheHash() throws IOException {
    ParamHistorySidecarStore.write(dir, point(500, 7), PAYLOAD);
    Path file = ParamHistorySidecarStore.defaultPath(dir);
    byte[] bytes = Files.readAllBytes(file);
    bytes[bytes.length / 2] ^= 0x01;
    Files.write(file, bytes);
    ParamHistorySidecarStore.Probe probe = ParamHistorySidecarStore.probe(dir, point(500, 7));
    assertFalse(probe.present());
    assertTrue(probe.reason().contains("sha256"), probe.reason());
  }

  @Test
  void aTruncatedFileIsEmpty() throws IOException {
    ParamHistorySidecarStore.write(dir, point(500, 7), PAYLOAD);
    Path file = ParamHistorySidecarStore.defaultPath(dir);
    byte[] bytes = Files.readAllBytes(file);
    Files.write(file, Arrays.copyOf(bytes, bytes.length - 5));
    assertTrue(ParamHistorySidecarStore.load(dir, point(500, 7)).isEmpty());
    Files.write(file, new byte[10]);
    ParamHistorySidecarStore.Probe tiny = ParamHistorySidecarStore.probe(dir, point(500, 7));
    assertFalse(tiny.present());
    assertTrue(tiny.reason().contains("truncated"), tiny.reason());
  }

  @Test
  void anotherFormatVersionWithAValidHashIsRefused() throws IOException {
    ParamHistorySidecarStore.writeWithVersion(dir, 2, point(500, 7), PAYLOAD);
    ParamHistorySidecarStore.Probe probe = ParamHistorySidecarStore.probe(dir, point(500, 7));
    assertFalse(probe.present());
    assertTrue(probe.reason().contains("format version 2"), probe.reason());
    // The same writer at version 1 is accepted, so the refusal is the version and nothing else.
    ParamHistorySidecarStore.writeWithVersion(dir, 1, point(500, 7), PAYLOAD);
    assertTrue(ParamHistorySidecarStore.probe(dir, point(500, 7)).present());
  }

  @Test
  void garbageThatIsNotCborIsEmptyNotAnException() throws IOException {
    byte[] junk = new byte[200];
    Arrays.fill(junk, (byte) 0x5A);
    Files.write(ParamHistorySidecarStore.defaultPath(dir), junk);
    assertFalse(ParamHistorySidecarStore.probe(dir, point(500, 7)).present());
  }

  @Test
  void aSymlinkIsNotFollowed() throws IOException {
    Path real = dir.resolve("elsewhere");
    ParamHistorySidecarStore.write(dir, point(500, 7), PAYLOAD);
    Files.move(ParamHistorySidecarStore.defaultPath(dir), real);
    Files.createSymbolicLink(ParamHistorySidecarStore.defaultPath(dir), real);
    assertFalse(ParamHistorySidecarStore.probe(dir, point(500, 7)).present());
  }

  /** AD154: the read itself refuses a symlink (swapped in after the probe's check) and reads a file. */
  @Test
  void ad154_boundedReadRefusesASymlinkAndReadsARegularFile() throws IOException {
    Path real = dir.resolve("real.bin");
    Files.write(real, PAYLOAD);
    assertArrayEquals(PAYLOAD, ParamHistorySidecarStore.readBoundedNoFollow(real)); // (+)
    Path link = dir.resolve("link.bin");
    Files.createSymbolicLink(link, real);
    org.junit.jupiter.api.Assertions.assertThrows(
        IOException.class, () -> ParamHistorySidecarStore.readBoundedNoFollow(link)); // (-)
  }

  @Test
  void aSecondWriteReplacesTheFirstAndLeavesNoTempFile() throws IOException {
    ParamHistorySidecarStore.write(dir, point(500, 7), PAYLOAD);
    ParamHistorySidecarStore.write(dir, point(900, 9), new byte[] {9});
    assertTrue(ParamHistorySidecarStore.load(dir, point(500, 7)).isEmpty());
    assertArrayEquals(
        new byte[] {9}, ParamHistorySidecarStore.load(dir, point(900, 9)).orElseThrow());
    try (Stream<Path> files = Files.list(dir)) {
      assertEquals(1L, files.count(), "only the sidecar is left in the directory");
    }
  }

  @Test
  void nullArgumentsAreEmpty() {
    assertFalse(ParamHistorySidecarStore.probe(null, point(1, 1)).present());
    assertFalse(ParamHistorySidecarStore.probe(dir, null).present());
  }
}
