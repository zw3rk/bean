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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Immutable production-serializer fixtures for the two bean-owned checkpoint formats the
 * provider-backed restore path may import but must never emit.
 */
final class LegacyAccountingCheckpointFixturesTest {

  private static final String SOURCE_COMMIT = "6391ed9eb3288f003e59f5a693731066f2ee6500";
  private static final String STORE_BLOB = "a9109f03545a7e6ee9ca96a335617e392ba580d6";
  private static final String LEDGER_CODEC_BLOB = "644223d6451e6cac8de66cadc6cc2f86b841fd27";
  private static final HexFormat HEX = HexFormat.of();

  @TempDir Path dir;

  @Test
  void beanV1FixtureHasExactProvenanceHeaderDigestAndLoads() throws Exception {
    verify("bean-v1", 1, 5, false);
  }

  @Test
  void beanV2FixtureHasExactProvenanceHeaderDigestAndLoads() throws Exception {
    verify("bean-v2", 2, 7, true);
  }

  private void verify(String fixture, int expectedVersion, int expectedArity, boolean complete)
      throws Exception {
    Properties manifest = resourceProperties(fixture + ".properties");
    byte[] bytes = HEX.parseHex(resourceText(fixture + ".cbor.hex").strip());

    assertEquals(SOURCE_COMMIT, manifest.getProperty("sourceCommit"));
    assertEquals(STORE_BLOB, manifest.getProperty("accountingCheckpointStoreBlob"));
    assertEquals(LEDGER_CODEC_BLOB, manifest.getProperty("ledgerStateCheckpointCodecBlob"));
    assertEquals("bean-index-accounting", manifest.getProperty("magic"));
    assertEquals(Integer.toString(expectedVersion), manifest.getProperty("version"));
    assertEquals(Integer.toString(expectedArity), manifest.getProperty("arity"));
    assertEquals(Boolean.toString(complete), manifest.getProperty("completeStake"));
    assertEquals(Integer.toString(bytes.length), manifest.getProperty("byteLength"));
    assertEquals(manifest.getProperty("sha256"), HEX.formatHex(sha256(bytes)));

    CborReader reader = new CborReader(MemorySegment.ofArray(bytes));
    assertEquals(expectedArity, reader.readArrayHeader());
    assertEquals("bean-index-accounting", reader.readTextString());
    assertEquals(expectedVersion, reader.readUInt());
    assertEquals("accounting", reader.readTextString());
    assertEquals(2, reader.readArrayHeader());
    assertEquals(Long.parseLong(manifest.getProperty("tipSlot")), reader.readUInt());
    assertArrayEquals(
        HEX.parseHex(manifest.getProperty("tipHash")),
        reader.readByteString().toArray(ValueLayout.JAVA_BYTE));
    byte[] legacyLedgerCheckpoint = reader.readByteString().toArray(ValueLayout.JAVA_BYTE);
    if (expectedVersion == 2) {
      reader.skipValue(); // LiveStake.
      reader.skipValue(); // Accumulators.
    }
    assertFalse(reader.hasRemaining(), "fixture must contain exactly one complete checkpoint");

    Path fixtureDir = dir.resolve(fixture);
    Files.createDirectories(fixtureDir);
    Files.write(fixtureDir.resolve("accounting.cbor"), bytes);
    try (InputStream in = resource(fixture + ".properties")) {
      Files.copy(in, fixtureDir.resolve("accounting.properties"));
    }
    AccountingCheckpointStore.Loaded loaded =
        AccountingCheckpointStore.read(fixtureDir).orElseThrow();
    assertEquals(Long.parseLong(manifest.getProperty("tipSlot")), loaded.tip().slot());
    assertArrayEquals(HEX.parseHex(manifest.getProperty("tipHash")), loaded.tip().hash());
    assertEquals(
        expectedVersion == 1
            ? AccountingCheckpointStore.Format.BEAN_V1
            : AccountingCheckpointStore.Format.BEAN_V2,
        loaded.format());
    assertTrue(loaded.providerCheckpoint().isEmpty(), "Bean formats are conversion-only inputs");
    AccountingCheckpointStore.LegacyImport legacy = loaded.legacyImport().orElseThrow();
    assertArrayEquals(legacyLedgerCheckpoint, legacy.ledgerCheckpoint());
    if (expectedVersion == 1) {
      assertEquals(0L, legacy.accumulators().txThisEpoch());
      assertTrue(legacy.accumulators().lifetimeBlocks().isEmpty());
      assertTrue(legacy.accumulators().lifetimePoolRewards().isEmpty());
    }
  }

  private static Properties resourceProperties(String name) throws Exception {
    Properties properties = new Properties();
    try (InputStream in = resource(name)) {
      properties.load(in);
    }
    return properties;
  }

  private static String resourceText(String name) throws Exception {
    try (InputStream in = resource(name)) {
      return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
    }
  }

  private static InputStream resource(String name) {
    InputStream in =
        LegacyAccountingCheckpointFixturesTest.class.getResourceAsStream(
            "/accounting-checkpoints/" + name);
    if (in == null) {
      throw new IllegalStateException("missing accounting fixture resource " + name);
    }
    return in;
  }

  private static byte[] sha256(byte[] bytes) throws Exception {
    return MessageDigest.getInstance("SHA-256").digest(bytes);
  }
}
