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
package com.zw3rk.bean.sentry.enricher;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.sentry.body.BodyFetcher;
import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The quarantined validator's orchestration: in-order processing, halt-on-unavailable, idempotency.
 */
final class SentryValidatorTest {

  private static SentryEvent blockBody(String network, int tag, String rawKey) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) tag);
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "e" + tag,
        "s",
        "b",
        tag,
        1L,
        1L,
        0L,
        "c",
        "hmac",
        "k",
        network,
        2L,
        "global-dedup",
        "v",
        new SentryPayload.BlockBodySeen(
            h, h, 100 + tag, 10 + tag, 0, rawKey, SentryPayload.VerifyStatus.OK));
  }

  private static String blockKey(String network, int tag) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) tag);
    return "raw/" + network + "/block/" + HexFormat.of().formatHex(h);
  }

  private static String blockSuffix(String network, int tag) {
    return blockKey(network, tag).substring("raw/".length());
  }

  @Test
  void processesInOrderHaltsAtAnUnavailableBodyThenResumes(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    try (FileChannel ch =
        FileChannel.open(
            data.resolve("events.cbor.log"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND)) {
      CborEventLog.append(
          ch, SentryEventCodec.encode(blockBody("preview", 1, blockKey("preview", 1))));
      CborEventLog.append(
          ch, SentryEventCodec.encode(blockBody("preview", 2, blockKey("preview", 2))));
    }

    // Body store: block 1 present (garbage — undecodable, so no result row but still 'processed');
    // block 2 absent at first, so the pass must halt after block 1 (order preserved).
    Map<String, byte[]> r2 = new HashMap<>();
    r2.put(blockSuffix("preview", 1), new byte[] {1, 2, 3});
    BodyFetcher fetcher = s -> Optional.ofNullable(r2.get(s));

    SentryValidator validator = new SentryValidator(data, tmp.resolve("out"), fetcher);

    assertEquals(1, validator.validateOnce(), "block 1 processed; halt at the unavailable block 2");
    assertEquals(1, validator.validatedCount());
    assertEquals(0, validator.validateOnce(), "block 2 still unavailable → nothing new");

    // Block 2's body appears → the next pass resumes from where it halted.
    r2.put(blockSuffix("preview", 2), new byte[] {4, 5, 6});
    assertEquals(1, validator.validateOnce(), "block 2 now processed");
    assertEquals(2, validator.validatedCount());
  }

  @Test
  void dedupsTheSameBlockSeenByManySensors(@TempDir Path tmp) throws Exception {
    // Regression: a block is seen by ~12 sensors → 12 block_body_seen events for the SAME body. The
    // validator must apply each distinct block ONCE — applying it twice would spend its own inputs
    // twice and report a spurious double-spend.
    Path data = Files.createDirectories(tmp.resolve("data"));
    try (FileChannel ch =
        FileChannel.open(
            data.resolve("events.cbor.log"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND)) {
      // Same object key (same block), three different sensors (different tags/ids).
      CborEventLog.append(
          ch, SentryEventCodec.encode(blockBody("preview", 1, blockKey("preview", 1))));
      CborEventLog.append(
          ch, SentryEventCodec.encode(blockBody("preview", 2, blockKey("preview", 1))));
      CborEventLog.append(
          ch, SentryEventCodec.encode(blockBody("preview", 3, blockKey("preview", 1))));
    }
    Map<String, byte[]> r2 = new HashMap<>();
    r2.put(blockSuffix("preview", 1), new byte[] {1, 2, 3});
    SentryValidator validator =
        new SentryValidator(data, tmp.resolve("out"), s -> Optional.ofNullable(r2.get(s)));

    assertEquals(
        1, validator.validateOnce(), "the block is processed once across all three sensors");
    assertEquals(1, validator.validatedCount());
  }

  @Test
  void resumesFromSnapshotAfterRestart(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    Path out = tmp.resolve("out");
    try (FileChannel ch =
        FileChannel.open(
            data.resolve("events.cbor.log"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND)) {
      CborEventLog.append(
          ch, SentryEventCodec.encode(blockBody("preview", 1, blockKey("preview", 1))));
      CborEventLog.append(
          ch, SentryEventCodec.encode(blockBody("preview", 2, blockKey("preview", 2))));
    }
    Map<String, byte[]> r2 = new HashMap<>();
    r2.put(blockSuffix("preview", 1), new byte[] {1, 2, 3});
    r2.put(blockSuffix("preview", 2), new byte[] {4, 5, 6});
    BodyFetcher fetcher = s -> Optional.ofNullable(r2.get(s));

    SentryValidator v1 = new SentryValidator(data, out, fetcher);
    assertEquals(2, v1.validateOnce(), "processes both blocks + snapshots the offset");
    assertEquals(2, v1.validatedCount());

    // "Restart": a fresh validator on the same dirs restores the offset instead of reprocessing.
    SentryValidator v2 = new SentryValidator(data, out, fetcher);
    assertEquals(2, v2.validatedCount(), "resumed from the snapshot, not genesis");
    assertEquals(0, v2.validateOnce(), "nothing new to process after resuming");
  }

  @Test
  void malformedRawObjectKeyDoesNotFetch(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    try (FileChannel ch =
        FileChannel.open(
            data.resolve("events.cbor.log"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND)) {
      CborEventLog.append(
          ch, SentryEventCodec.encode(blockBody("preview", 1, "raw/preview/block/aa")));
    }
    List<String> fetched = new ArrayList<>();
    SentryValidator validator =
        new SentryValidator(
            data,
            tmp.resolve("out"),
            s -> {
              fetched.add(s);
              return Optional.empty();
            });

    assertEquals(1, validator.validateOnce(), "malformed key is permanently skipped");
    assertEquals(1, validator.validatedCount());
    assertEquals(List.of(), fetched, "malformed key must not reach the coordinator fetcher");
  }
}
