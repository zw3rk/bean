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
package com.zw3rk.bean.index.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.IndexPoint;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Provider-opaque checkpoint store contract, including strict legacy classification. */
final class AccountingCheckpointStoreTest {

  private static final HexFormat HEX = HexFormat.of();

  @TempDir Path dir;

  @Test
  void providerV3IsTheOnlyWritableFormatAndRoundTripsOpaqueBytes() throws Exception {
    byte[] checkpoint = providerCheckpoint(3, new byte[] {1, 2, 3, 4});
    ProjectionSnapshot written = AccountingCheckpointStore.write(dir, tip(), checkpoint);
    AccountingCheckpointStore.Loaded loaded = AccountingCheckpointStore.read(dir).orElseThrow();

    assertEquals(AccountingCheckpointStore.FORMAT_VERSION, written.version());
    assertEquals(AccountingCheckpointStore.Format.PROVIDER_V3, loaded.format());
    assertEquals(tip(), loaded.tip());
    assertArrayEquals(checkpoint, loaded.providerCheckpoint().orElseThrow());
    assertTrue(loaded.legacyImport().isEmpty());

    checkpoint[0] ^= 0x7f;
    assertArrayEquals(
        providerCheckpoint(3, new byte[] {1, 2, 3, 4}),
        loaded.providerCheckpoint().orElseThrow(),
        "store and loaded records own their bytes");
  }

  @Test
  void providerV2IsReadableForConversionButNeverWritable() throws Exception {
    byte[] checkpoint = providerCheckpoint(2, new byte[] {9, 8, 7});
    assertThrows(
        IllegalArgumentException.class,
        () -> AccountingCheckpointStore.write(dir, tip(), checkpoint));

    writeStoreEnvelope(checkpoint, AccountingCheckpointStore.FORMAT_VERSION, tip());
    AccountingCheckpointStore.Loaded loaded = AccountingCheckpointStore.read(dir).orElseThrow();
    assertEquals(AccountingCheckpointStore.Format.PROVIDER_V2, loaded.format());
    assertArrayEquals(checkpoint, loaded.providerCheckpoint().orElseThrow());
  }

  @Test
  void providerPayloadChecksumAndTrailingBytesFailClosed() throws Exception {
    byte[] checkpoint = providerCheckpoint(3, new byte[] {4, 5, 6});
    checkpoint[checkpoint.length - 1] ^= 0x01;
    assertThrows(
        IllegalArgumentException.class,
        () -> AccountingCheckpointStore.write(dir, tip(), checkpoint));

    byte[] trailing =
        Arrays.copyOf(providerCheckpoint(3, new byte[] {4, 5, 6}), checkpoint.length + 1);
    assertThrows(
        IllegalStateException.class, () -> AccountingCheckpointStore.write(dir, tip(), trailing));
  }

  @Test
  void manifestNamePathVersionDigestAndTipAreAllAuthoritative() throws Exception {
    byte[] checkpoint = providerCheckpoint(3, new byte[] {1});
    for (String key : new String[] {"name", "path", "version", "sha256", "tipSlot", "tipHash"}) {
      Path caseDir = dir.resolve(key);
      AccountingCheckpointStore.write(caseDir, tip(), checkpoint);
      Path manifest = caseDir.resolve("accounting.properties");
      Properties properties = load(manifest);
      properties.setProperty(
          key,
          switch (key) {
            case "name" -> "other";
            case "path" -> "other.cbor";
            case "version" -> "2";
            case "sha256" -> "00".repeat(32);
            case "tipSlot" -> "999";
            case "tipHash" -> "ff".repeat(32);
            default -> throw new AssertionError(key);
          });
      store(manifest, properties);
      assertThrows(
          RuntimeException.class,
          () -> AccountingCheckpointStore.read(caseDir),
          "manifest field " + key + " must be checked");
    }
  }

  @Test
  void missingPairIsEmptyOnlyWhenBothFilesAreAbsent() throws Exception {
    assertTrue(AccountingCheckpointStore.read(dir).isEmpty());

    Files.write(dir.resolve("accounting.cbor"), new byte[] {1});
    assertThrows(IllegalStateException.class, () -> AccountingCheckpointStore.read(dir));
    Files.delete(dir.resolve("accounting.cbor"));

    Files.writeString(dir.resolve("accounting.properties"), "schemaVersion=1\n");
    assertThrows(IllegalStateException.class, () -> AccountingCheckpointStore.read(dir));
  }

  @Test
  void loadOrEmptyDropsACompletelyVerifiedButNowCorruptOptimization() throws Exception {
    AccountingCheckpointStore.write(dir, tip(), providerCheckpoint(3, new byte[] {1, 2}));
    Path file = dir.resolve("accounting.cbor");
    Files.write(file, Arrays.copyOf(Files.readAllBytes(file), 7));

    assertThrows(RuntimeException.class, () -> AccountingCheckpointStore.read(dir));
    assertTrue(AccountingCheckpointStore.loadOrEmpty(dir).isEmpty());
  }

  private void writeStoreEnvelope(byte[] checkpoint, int version, IndexPoint point)
      throws Exception {
    Files.createDirectories(dir);
    CborWriter writer =
        new CborWriter()
            .writeArrayHeader(5)
            .writeText("bean-index-accounting")
            .writeUInt(version)
            .writeText("accounting")
            .writeArrayHeader(2)
            .writeUInt(point.slot())
            .writeBytes(point.hash())
            .writeBytes(checkpoint);
    Path file = dir.resolve("accounting.cbor");
    Files.write(file, writer.toByteArray());
    Properties properties = new Properties();
    properties.setProperty("schemaVersion", "1");
    properties.setProperty("name", "accounting");
    properties.setProperty("version", Integer.toString(version));
    properties.setProperty("tipSlot", Long.toString(point.slot()));
    properties.setProperty("tipHash", point.hashHex());
    properties.setProperty("sha256", HEX.formatHex(sha256(Files.readAllBytes(file))));
    properties.setProperty("path", "accounting.cbor");
    store(dir.resolve("accounting.properties"), properties);
  }

  private static byte[] providerCheckpoint(int version, byte[] payload) throws Exception {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeText("bean-ledger-accounting-provider")
        .writeUInt(version)
        .writeBytes(payload)
        .writeBytes(sha256(payload))
        .toByteArray();
  }

  private static IndexPoint tip() {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0x5c);
    return new IndexPoint(7_777L, hash);
  }

  private static byte[] sha256(byte[] bytes) throws Exception {
    return MessageDigest.getInstance("SHA-256").digest(bytes);
  }

  private static Properties load(Path path) throws Exception {
    Properties properties = new Properties();
    try (var input = Files.newInputStream(path)) {
      properties.load(input);
    }
    return properties;
  }

  private static void store(Path path, Properties properties) throws Exception {
    try (var output = Files.newOutputStream(path)) {
      properties.store(output, "test");
    }
  }
}
