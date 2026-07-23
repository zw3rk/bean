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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.spool.Spool;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Characterizes event-spool framing, replay, restart, retry, and acknowledgement behavior. */
final class RepositoryBoundarySpoolContractTest {

  private static final String BASELINE_SHA = "dc1bfe7fce4d3b0f243eb7406f7234302fd83a2f";
  private static final String RESOURCE_DIR = "contracts/repository-boundary";
  private static final String EVENT_FIXTURE = "jvm-sentry-event-v2.cbor";
  private static final String SPOOL_FIXTURE = "jvm-event-spool-v1.bin";
  private static final String SPOOL_MANIFEST = "jvm-event-spool-v1.properties";
  private static final HexFormat HEX = HexFormat.of();

  @Test
  void deterministicSpoolFixtureReplaysAcrossRestart(@TempDir Path temp) throws IOException {
    Path root = findRepositoryRoot();
    Path resources = root.resolve("sentry-event/src/test/resources").resolve(RESOURCE_DIR);
    byte[] event = Files.readAllBytes(resources.resolve(EVENT_FIXTURE));
    byte[] expected = createSpoolBytes(temp.resolve("generated"), event);
    Path fixturePath = resources.resolve(SPOOL_FIXTURE);

    if ("1".equals(System.getenv("REPOSITORY_BOUNDARY_REGENERATE"))) {
      Files.createDirectories(resources);
      Files.write(fixturePath, expected);
      Files.write(
          resources.resolve(SPOOL_MANIFEST),
          propertiesBytes(
              Map.ofEntries(
                  Map.entry("compat.baseline.sha", BASELINE_SHA),
                  Map.entry("fixture.schema", "repository-boundary-jvm-spool-v1"),
                  Map.entry("producer", RepositoryBoundarySpoolContractTest.class.getName()),
                  Map.entry("source", Spool.class.getName()),
                  Map.entry("source.version", "unversioned-frame-a5-crc32c"),
                  Map.entry("scope", "jvm-only"),
                  Map.entry("spool.file", SPOOL_FIXTURE),
                  Map.entry("spool.sha256", sha256(expected)))));
    }

    byte[] fixture = Files.readAllBytes(fixturePath);
    assertArrayEquals(expected, fixture, "reviewed spool frame fixture drifted");

    Path restart = temp.resolve("restart");
    Files.createDirectories(restart);
    Files.write(restart.resolve("seg-00000000000000000000.spool"), fixture);
    try (Spool spool = Spool.open(restart, 1 << 20, 1 << 20)) {
      List<byte[]> replayed = replay(spool);
      assertEquals(2, replayed.size());
      assertArrayEquals(event, replayed.get(0));
      assertArrayEquals(event, replayed.get(1));
      assertEquals(
          SentryEventCodec.decode(replayed.get(0)).eventId(),
          SentryEventCodec.decode(replayed.get(1)).eventId(),
          "the spool is intentionally at-least-once; duplicate event ids enable downstream dedup");
      assertEquals(2, spool.nextSeq());
      assertEquals(2, spool.append(event));
      spool.ackThrough(1);
    }

    try (Spool reopened = Spool.open(restart, 1 << 20, 1 << 20)) {
      assertEquals(1, replay(reopened).size(), "ack survives restart and leaves only seq 2");
      assertEquals(3, reopened.nextSeq());
      assertEquals(1, reopened.ackedThroughSeq());
    }
  }

  @Test
  void spoolManifestLabelsProducerSourceAndFixtureHash() throws IOException {
    Path resources =
        findRepositoryRoot().resolve("sentry-event/src/test/resources").resolve(RESOURCE_DIR);
    Map<String, String> manifest =
        parseProperties(Files.readAllBytes(resources.resolve(SPOOL_MANIFEST)));
    assertEquals(BASELINE_SHA, manifest.get("compat.baseline.sha"));
    assertEquals("jvm-only", manifest.get("scope"));
    assertEquals(Spool.class.getName(), manifest.get("source"));
    assertEquals(
        sha256(Files.readAllBytes(resources.resolve(SPOOL_FIXTURE))), manifest.get("spool.sha256"));
  }

  private static byte[] createSpoolBytes(Path dir, byte[] event) throws IOException {
    Files.createDirectories(dir);
    try (Spool spool = Spool.open(dir, 1 << 20, 1 << 20)) {
      assertEquals(0, spool.append(event));
      assertEquals(1, spool.append(event));
      spool.flush();
    }
    return Files.readAllBytes(dir.resolve("seg-00000000000000000000.spool"));
  }

  private static List<byte[]> replay(Spool spool) {
    List<byte[]> out = new ArrayList<>();
    spool.replayUnacked((sequence, record) -> out.add(record));
    return out;
  }

  private static Path findRepositoryRoot() {
    Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    while (current != null) {
      if (Files.isRegularFile(current.resolve("settings.gradle.kts"))
          && Files.isDirectory(current.resolve("sentry-event"))) {
        return current;
      }
      current = current.getParent();
    }
    throw new IllegalStateException(
        "repository root not found from " + System.getProperty("user.dir"));
  }

  private static byte[] propertiesBytes(Map<String, String> values) {
    StringBuilder text = new StringBuilder();
    new TreeMap<>(values)
        .forEach((key, value) -> text.append(key).append('=').append(value).append('\n'));
    return text.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static Map<String, String> parseProperties(byte[] bytes) {
    Map<String, String> values = new LinkedHashMap<>();
    for (String line : new String(bytes, StandardCharsets.UTF_8).split("\\R")) {
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      int equals = line.indexOf('=');
      if (equals < 1) {
        throw new IllegalArgumentException("bad fixture property: " + line);
      }
      values.put(line.substring(0, equals), line.substring(equals + 1));
    }
    return values;
  }

  private static String sha256(byte[] bytes) {
    try {
      return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
