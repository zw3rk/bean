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
package com.zw3rk.bean.sentry.event;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.sentry.event.ClaimRequest.ClaimItem;
import com.zw3rk.bean.sentry.event.ClaimResponse.ClaimResult;
import com.zw3rk.bean.sentry.event.ClaimResponse.Decision;
import com.zw3rk.bean.sentry.event.SentryPayload.VerifyStatus;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Deterministic repository-boundary fixtures for the sentry event formats.
 *
 * <p>{@link SentryEvent} and {@link IngestBatch} are JVM-only contracts today. Claim, Bloom, and
 * body-key strings are the formats independently implemented by the coordinator Worker, so those
 * vectors are copied byte-for-byte into both test trees. Set {@code
 * REPOSITORY_BOUNDARY_REGENERATE=1} to rewrite the reviewed fixtures; an ordinary test run only
 * verifies them and fails on drift.
 */
final class RepositoryBoundaryWireContractTest {

  private static final String BASELINE_SHA = "dc1bfe7fce4d3b0f243eb7406f7234302fd83a2f";
  private static final String RESOURCE_DIR = "contracts/repository-boundary";
  private static final String EVENT_FIXTURE = "jvm-sentry-event-v2.cbor";
  private static final String BATCH_FIXTURE = "jvm-ingest-batch-v1.cbor";
  private static final String JVM_MANIFEST = "jvm-event-batch-v1.properties";
  private static final String SHARED_WIRE = "shared-claim-bloom-bodykeys-v1.properties";
  private static final HexFormat HEX = HexFormat.of();

  private static Path repositoryRoot;
  private static Path eventFixtureRoot;
  private static Path workerFixtureRoot;

  @BeforeAll
  static void regenerateWhenExplicitlyRequested() {
    repositoryRoot = findRepositoryRoot();
    eventFixtureRoot =
        repositoryRoot.resolve("sentry-event/src/test/resources").resolve(RESOURCE_DIR);
    workerFixtureRoot =
        repositoryRoot.resolve("cloud/coordinator-cf/test/fixtures/repository-boundary");
    if (!"1".equals(System.getenv("REPOSITORY_BOUNDARY_REGENERATE"))) {
      return;
    }
    try {
      Files.createDirectories(eventFixtureRoot);
      Files.createDirectories(workerFixtureRoot);
      byte[] event = eventBytes();
      byte[] batch = batchBytes(event);
      Files.write(eventFixtureRoot.resolve(EVENT_FIXTURE), event);
      Files.write(eventFixtureRoot.resolve(BATCH_FIXTURE), batch);
      writeProperties(
          eventFixtureRoot.resolve(JVM_MANIFEST),
          Map.ofEntries(
              Map.entry("compat.baseline.sha", BASELINE_SHA),
              Map.entry(
                  "fixture.regenerate",
                  "REPOSITORY_BOUNDARY_REGENERATE=1 nix develop --accept-flake-config -c gradle"
                      + " :sentry-event:test :sentry-protocol:test"
                      + " --tests '*RepositoryBoundary*' --rerun-tasks --max-workers=1"),
              Map.entry("fixture.schema", "repository-boundary-jvm-v1"),
              Map.entry("producer", RepositoryBoundaryWireContractTest.class.getName()),
              Map.entry("source.event", SentryEventCodec.class.getName()),
              Map.entry("source.event.version", Integer.toString(SentryEvent.SCHEMA_VERSION)),
              Map.entry("source.batch", IngestBatchCodec.class.getName()),
              Map.entry("source.batch.version", Integer.toString(IngestBatch.SCHEMA_VERSION)),
              Map.entry("event.file", EVENT_FIXTURE),
              Map.entry("event.sha256", sha256(event)),
              Map.entry("batch.file", BATCH_FIXTURE),
              Map.entry("batch.sha256", sha256(batch)),
              Map.entry("scope", "jvm-only")));
      byte[] shared = propertiesBytes(sharedWireValues());
      Files.write(eventFixtureRoot.resolve(SHARED_WIRE), shared);
      Files.write(workerFixtureRoot.resolve(SHARED_WIRE), shared);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  void jvmEventFixtureIsCurrentAndRoundTripsByteIdentically() throws IOException {
    byte[] expected = eventBytes();
    byte[] fixture = Files.readAllBytes(eventFixtureRoot.resolve(EVENT_FIXTURE));

    assertArrayEquals(expected, fixture, "reviewed SentryEvent fixture drifted");
    SentryEvent decoded = SentryEventCodec.decode(fixture);
    assertEquals(SentryEvent.SCHEMA_VERSION, decoded.schemaVersion());
    assertEquals("repository-boundary-event-0001", decoded.eventId());
    assertEquals("tx_body_seen", decoded.eventKind());
    assertArrayEquals(fixture, SentryEventCodec.encode(decoded));
  }

  @Test
  void jvmBatchFixtureIsCurrentAndRetryPreservesTheIdempotencyKey() throws IOException {
    byte[] event = eventBytes();
    byte[] expected = batchBytes(event);
    byte[] fixture = Files.readAllBytes(eventFixtureRoot.resolve(BATCH_FIXTURE));

    assertArrayEquals(expected, fixture, "reviewed IngestBatch fixture drifted");
    IngestBatch first = IngestBatchCodec.decode(fixture);
    IngestBatch retry = IngestBatchCodec.decode(fixture);
    assertEquals(IngestBatch.SCHEMA_VERSION, first.schemaVersion());
    assertEquals(2, first.size());
    assertArrayEquals(first.eventRecords().get(0), retry.eventRecords().get(0));
    assertEquals(
        "repository-boundary-event-0001",
        SentryEventCodec.decode(retry.eventRecords().get(0)).eventId(),
        "a retried batch preserves the downstream event-id dedup key");
    assertArrayEquals(fixture, IngestBatchCodec.encode(first));
  }

  @Test
  void currentLayoutWithUnknownEventOrBatchVersionIsAcceptedAndPreserved() {
    SentryEvent unknownEvent = event(65_535);
    byte[] unknownEventBytes = SentryEventCodec.encode(unknownEvent);
    SentryEvent decodedEvent = SentryEventCodec.decode(unknownEventBytes);
    assertEquals(65_535, decodedEvent.schemaVersion());
    assertArrayEquals(unknownEventBytes, SentryEventCodec.encode(decodedEvent));

    IngestBatch unknownBatch =
        new IngestBatch(
            65_535, "boundary-sensor", "boundary-boot", List.of(eventBytes()), List.of());
    byte[] unknownBatchBytes = IngestBatchCodec.encode(unknownBatch);
    IngestBatch decodedBatch = IngestBatchCodec.decode(unknownBatchBytes);
    assertEquals(65_535, decodedBatch.schemaVersion());
    assertArrayEquals(unknownBatchBytes, IngestBatchCodec.encode(decodedBatch));
  }

  @Test
  void malformedAndTruncatedJvmEnvelopesFailClosed() {
    byte[] event = eventBytes();
    byte[] batch = batchBytes(event);

    assertThrows(
        RuntimeException.class,
        () -> SentryEventCodec.decode(Arrays.copyOf(event, event.length - 1)));
    assertThrows(
        RuntimeException.class,
        () -> IngestBatchCodec.decode(Arrays.copyOf(batch, batch.length - 1)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SentryEventCodec.decode(
                new CborWriter().writeArrayHeader(1).writeUInt(2).toByteArray()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            IngestBatchCodec.decode(
                new CborWriter().writeArrayHeader(1).writeUInt(1).toByteArray()));
  }

  @Test
  void sharedClaimBloomAndBodyKeyFixtureIsCurrent() throws IOException {
    byte[] expected = propertiesBytes(sharedWireValues());
    byte[] javaFixture = Files.readAllBytes(eventFixtureRoot.resolve(SHARED_WIRE));
    byte[] workerFixture = Files.readAllBytes(workerFixtureRoot.resolve(SHARED_WIRE));

    assertArrayEquals(expected, javaFixture, "JVM shared fixture drifted");
    assertArrayEquals(expected, workerFixture, "Worker shared fixture drifted");

    Map<String, String> fixture = parseProperties(javaFixture);
    ClaimRequest request =
        ClaimCodec.decodeRequest(HEX.parseHex(fixture.get("claim.request.cbor.hex")));
    assertEquals("preview", request.network());
    assertEquals(RawObject.Kind.TX, request.items().get(0).kind());
    assertArrayEquals(id(0xab), request.items().get(0).id());

    ClaimResponse response =
        ClaimCodec.decodeResponse(HEX.parseHex(fixture.get("claim.response.cbor.hex")));
    assertEquals(Decision.UPLOAD, response.results().get(0).decision());
    assertEquals("https://coordinator.test/v1/bodies/put", response.results().get(0).putUrl());
    assertEquals(60L, response.results().get(0).expiresEpochSec());

    BloomFilter bloom = BloomFilter.fromBytes(HEX.parseHex(fixture.get("bloom.bytes.hex")));
    assertTrue(bloom.mightContain(id(0xab)));
    assertTrue(bloom.mightContain(id(0xcd)));
    assertFalse(bloom.mightContain(id(0x11)));

    BodyKeys.Key tx = BodyKeys.forClaim("preview", RawObject.Kind.TX, id(0xab)).orElseThrow();
    assertEquals(fixture.get("bodykey.tx.store"), tx.storeKey());
    assertEquals(fixture.get("bodykey.tx.public"), tx.publicSuffix());
    BodyKeys.Key block = BodyKeys.forClaim("leios", RawObject.Kind.BLOCK, id(0xcd)).orElseThrow();
    assertEquals(fixture.get("bodykey.block.store"), block.storeKey());
  }

  @Test
  void claimAndBodyKeysAreUnversionedAndRejectMalformedValues() {
    assertThrows(
        RuntimeException.class,
        () ->
            ClaimCodec.decodeRequest(
                new CborWriter().writeArrayHeader(1).writeText("preview").toByteArray()));
    assertThrows(
        RuntimeException.class,
        () ->
            ClaimCodec.decodeRequest(
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeText("preview")
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(99)
                    .writeBytes(id(1))
                    .toByteArray()));

    assertTrue(BodyKeys.forClaim("pre-view", RawObject.Kind.TX, id(1)).isEmpty());
    assertTrue(BodyKeys.forClaim("preview", RawObject.Kind.TX, new byte[31]).isEmpty());
    assertTrue(BodyKeys.parseStoreKey("raw/preview/header/" + "ab".repeat(32)).isEmpty());
    assertTrue(BodyKeys.parseStoreKey("raw/preview/tx/" + "AB".repeat(32)).isEmpty());
    assertTrue(BodyKeys.parseStoreKey("raw/preview/tx/" + "ab".repeat(31)).isEmpty());
  }

  @Test
  void bloomRejectsUnknownVersionAndMalformedGeometry() {
    byte[] wire = BloomFilter.builder(256, 3, 7).add(id(0xab)).build().toBytes();
    byte[] unknown = wire.clone();
    unknown[4] = 2;
    assertThrows(IllegalArgumentException.class, () -> BloomFilter.fromBytes(unknown));
    assertThrows(
        IllegalArgumentException.class,
        () -> BloomFilter.fromBytes(Arrays.copyOf(wire, wire.length - 1)));
    assertThrows(
        IllegalArgumentException.class, () -> BloomFilter.fromBytes(Arrays.copyOf(wire, 17)));
  }

  @Test
  void manifestLabelsProducerSourcesVersionsAndHashes() throws IOException {
    Map<String, String> manifest =
        parseProperties(Files.readAllBytes(eventFixtureRoot.resolve(JVM_MANIFEST)));
    assertEquals(BASELINE_SHA, manifest.get("compat.baseline.sha"));
    assertEquals("jvm-only", manifest.get("scope"));
    assertEquals(
        Integer.toString(SentryEvent.SCHEMA_VERSION), manifest.get("source.event.version"));
    assertEquals(
        Integer.toString(IngestBatch.SCHEMA_VERSION), manifest.get("source.batch.version"));
    assertEquals(
        sha256(Files.readAllBytes(eventFixtureRoot.resolve(EVENT_FIXTURE))),
        manifest.get("event.sha256"));
    assertEquals(
        sha256(Files.readAllBytes(eventFixtureRoot.resolve(BATCH_FIXTURE))),
        manifest.get("batch.sha256"));
  }

  private static SentryEvent event(int schemaVersion) {
    return new SentryEvent(
        schemaVersion,
        "repository-boundary-event-0001",
        "boundary-sensor",
        "boundary-boot",
        42,
        1_800_000_000_123_456_789L,
        123_456_789L,
        250,
        "boundary-connection",
        "peer-hmac",
        "2026-07-23",
        "preview",
        2,
        "global-dedup",
        "bean-sentry/0.1.0",
        new SentryPayload.TxBodySeen(
            id(0xab), id(0xcd), 8, VerifyStatus.OK, "raw/preview/tx/" + "ab".repeat(32), "ok"));
  }

  private static byte[] eventBytes() {
    return SentryEventCodec.encode(event(SentryEvent.SCHEMA_VERSION));
  }

  private static byte[] batchBytes(byte[] event) {
    RawObject raw = new RawObject(RawObject.Kind.TX, id(0x44), new byte[] {(byte) 0x84, 0, 0, 0});
    return IngestBatchCodec.encode(
        new IngestBatch(
            IngestBatch.SCHEMA_VERSION,
            "boundary-sensor",
            "boundary-boot",
            List.of(event),
            List.of(raw.toCbor())));
  }

  private static Map<String, String> sharedWireValues() {
    ClaimRequest request =
        new ClaimRequest("preview", List.of(new ClaimItem(RawObject.Kind.TX, id(0xab))));
    ClaimResponse response =
        new ClaimResponse(
            List.of(
                new ClaimResult(
                    id(0xab), Decision.UPLOAD, "https://coordinator.test/v1/bodies/put", 60)));
    BloomFilter bloom = BloomFilter.builder(256, 3, 7).add(id(0xab)).add(id(0xcd)).build();
    Map<String, String> values = new LinkedHashMap<>();
    values.put("compat.baseline.sha", BASELINE_SHA);
    values.put("fixture.schema", "repository-boundary-shared-wire-v1");
    values.put("producer", RepositoryBoundaryWireContractTest.class.getName());
    values.put("source.claim", ClaimCodec.class.getName());
    values.put("source.claim.version", "unversioned-fixed-arity-cbor");
    values.put("source.bloom", BloomFilter.class.getName());
    values.put("source.bloom.version", "1");
    values.put("source.bodykeys", BodyKeys.class.getName());
    values.put("source.bodykeys.version", "unversioned-path-convention");
    values.put("claim.request.cbor.hex", HEX.formatHex(ClaimCodec.encodeRequest(request)));
    values.put("claim.response.cbor.hex", HEX.formatHex(ClaimCodec.encodeResponse(response)));
    values.put("bloom.bytes.hex", HEX.formatHex(bloom.toBytes()));
    values.put("bloom.present.1.hex", HEX.formatHex(id(0xab)));
    values.put("bloom.present.2.hex", HEX.formatHex(id(0xcd)));
    values.put("bloom.absent.hex", HEX.formatHex(id(0x11)));
    values.put(
        "bodykey.tx.store",
        BodyKeys.forClaim("preview", RawObject.Kind.TX, id(0xab)).orElseThrow().storeKey());
    values.put(
        "bodykey.tx.public",
        BodyKeys.forClaim("preview", RawObject.Kind.TX, id(0xab)).orElseThrow().publicSuffix());
    values.put(
        "bodykey.block.store",
        BodyKeys.forClaim("leios", RawObject.Kind.BLOCK, id(0xcd)).orElseThrow().storeKey());
    return values;
  }

  private static byte[] id(int value) {
    byte[] out = new byte[32];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static Path findRepositoryRoot() {
    Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    while (current != null) {
      if (Files.isRegularFile(current.resolve("settings.gradle.kts"))
          && Files.isDirectory(current.resolve("sentry-event"))
          && Files.isDirectory(current.resolve("cloud/coordinator-cf"))) {
        return current;
      }
      current = current.getParent();
    }
    throw new IllegalStateException(
        "repository root not found from " + System.getProperty("user.dir"));
  }

  private static void writeProperties(Path path, Map<String, String> values) throws IOException {
    Files.write(path, propertiesBytes(values));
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
