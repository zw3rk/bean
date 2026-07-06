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
package com.zw3rk.bean.index.anchor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * {@link AnchorRetryMain}: arg-parsing, wiring, and single-pass contract. Tests call
 * {@link AnchorRetryMain#run(String[], AnchorRetryMain.JobFactory)} directly — it returns an exit
 * code without calling {@code System.exit}, so no live ClickHouse or network is required.
 *
 * <p>TDD sequence: written before {@link AnchorRetryMain} was implemented; each test defines
 * a behavioural expectation the implementation must satisfy.
 */
final class AnchorRetryMainTest {

  // ── Helpers ───────────────────────────────────────────────────────────────────────────────────

  /** Stub {@link MetadataAnchorSink} that collects rows; no-op flush. */
  private static final class RecordingSink implements MetadataAnchorSink {
    final List<MetadataArchive.ArchiveRow> rows = new CopyOnWriteArrayList<>();

    @Override
    public void accept(MetadataArchive.ArchiveRow row) {
      rows.add(row);
    }

    @Override
    public void flush() {}
  }

  /** No-op sink for tests that don't care about emitted rows. */
  private static final MetadataAnchorSink NOOP_SINK =
      new MetadataAnchorSink() {
        @Override public void accept(MetadataArchive.ArchiveRow row) {}
        @Override public void flush() {}
      };

  /** A no-op archive (fetcher always OK, blob store drops bytes). */
  private static MetadataArchive noopArchive() {
    return new MetadataArchive(
        (url, hash) -> new AnchorResolver.Result(AnchorResolver.Verdict.OK, new byte[0]),
        (k, v) -> {});
  }

  private static AnchorRetryJob.FailedAnchor fa(String subject, String url, byte[] hash) {
    return new AnchorRetryJob.FailedAnchor(
        "mainnet", "pool", subject, url, HexFormat.of().formatHex(hash), 1000L);
  }

  // ── Positive: arg parsing ─────────────────────────────────────────────────────────────────────

  @Test
  void parseExtractsKeyValueAndBareFlags() {
    Map<String, String> opts =
        AnchorRetryMain.parse(
            new String[] {
              "--network=mainnet",
              "--anchor-archive-clickhouse=http://localhost:8123",
              "--anchor-archive-db=sentry",
              "--anchor-retry-concurrency=4",
              "--anchor-retry-all-networks"
            });

    assertEquals("mainnet", opts.get("--network"));
    assertEquals("http://localhost:8123", opts.get("--anchor-archive-clickhouse"));
    assertEquals("sentry", opts.get("--anchor-archive-db"));
    assertEquals("4", opts.get("--anchor-retry-concurrency"));
    assertTrue(opts.containsKey("--anchor-retry-all-networks"), "bare flag present as key");
  }

  @Test
  void parseHandlesEmptyArgs() {
    Map<String, String> opts = AnchorRetryMain.parse(new String[0]);
    assertTrue(opts.isEmpty());
  }

  // ── Positive: full one-pass wiring with a stub factory ────────────────────────────────────────

  /**
   * The main positive test: verifies that {@code run()} parses flags correctly, passes them to the
   * factory, builds a real {@link AnchorRetryJob} from the stub source/fetcher/sink, and exits 0.
   */
  @Test
  void runOncePassCompletesAndReturnsExitZero() {
    byte[] doc = "{\"ticker\":\"BEAN\"}".getBytes(StandardCharsets.UTF_8);
    byte[] hash = Blake2b.hash256(doc);
    String hashHex = HexFormat.of().formatHex(hash);

    // A single UNFETCHABLE anchor that the stub fetcher now resolves to OK.
    AnchorRetryJob.FailedAnchorSource stubSource =
        () ->
            List.of(
                new AnchorRetryJob.FailedAnchor(
                    "mainnet", "pool", "poolA", "https://example.com/meta.json", hashHex, 100L));

    AnchorFetcher stubFetcher =
        (url, h) ->
            new AnchorResolver.Result(
                AnchorResolver.Verdict.OK, doc, AnchorResolver.FailReason.NONE, 200, url);

    RecordingSink sink = new RecordingSink();

    // Capture the params run() hands to the factory.
    AtomicReference<String> capturedNetwork = new AtomicReference<>();
    AtomicReference<String> capturedClickhouse = new AtomicReference<>();
    AtomicInteger capturedConcurrency = new AtomicInteger();
    AtomicReference<Long> capturedJitter = new AtomicReference<>();
    AtomicBoolean jobBuilt = new AtomicBoolean(false);

    AnchorRetryMain.JobFactory stubFactory =
        (clickhouse, db, user, password, blobDir, retryNetwork, concurrency, jitterMs) -> {
          capturedClickhouse.set(clickhouse);
          capturedNetwork.set(retryNetwork);
          capturedConcurrency.set(concurrency);
          capturedJitter.set(jitterMs);
          jobBuilt.set(true);
          // Build a real AnchorRetryJob wired to the stub source/fetcher/sink (no network I/O).
          MetadataArchive archive = new MetadataArchive(stubFetcher, (k, v) -> {});
          return new AnchorRetryJob(stubSource, archive, sink, concurrency, jitterMs);
        };

    int exitCode =
        AnchorRetryMain.run(
            new String[] {
              "--network=mainnet",
              "--anchor-archive-clickhouse=http://ch:8123",
              "--anchor-archive-db=sentry",
              "--anchor-retry-concurrency=3",
              "--anchor-retry-jitter-ms=0"
            },
            stubFactory);

    assertEquals(0, exitCode, "successful pass returns exit code 0");
    assertTrue(jobBuilt.get(), "factory was invoked to build the job");
    assertEquals("http://ch:8123", capturedClickhouse.get(), "clickhouse URL forwarded");
    assertEquals("mainnet", capturedNetwork.get(), "network scoped correctly");
    assertEquals(3, capturedConcurrency.get(), "--anchor-retry-concurrency forwarded");
    assertEquals(0L, capturedJitter.get(), "--anchor-retry-jitter-ms forwarded");
    assertFalse(sink.rows.isEmpty(), "the stub source's anchor was re-archived");
    assertEquals("OK", sink.rows.get(0).hashVerified(), "the revived anchor flips to OK");
    assertEquals(100L, sink.rows.get(0).firstSeenOnchain(), "first_seen_onchain preserved");
  }

  @Test
  void allNetworksFlagScopesToEmptyRetryNetwork() {
    AtomicReference<String> capturedNetwork = new AtomicReference<>("unset");

    AnchorRetryMain.JobFactory factory =
        (clickhouse, db, user, password, blobDir, retryNetwork, concurrency, jitterMs) -> {
          capturedNetwork.set(retryNetwork);
          return new AnchorRetryJob(List::of, noopArchive(), NOOP_SINK, 1, 0L);
        };

    int exitCode =
        AnchorRetryMain.run(
            new String[] {
              "--network=preprod",
              "--anchor-archive-clickhouse=http://ch:8123",
              "--anchor-retry-all-networks"
            },
            factory);

    assertEquals(0, exitCode);
    assertEquals(
        "",
        capturedNetwork.get(),
        "--anchor-retry-all-networks passes empty retryNetwork (all-networks filter)");
  }

  @Test
  void defaultsAreAppliedWhenFlagsAbsent() {
    AtomicInteger capturedConcurrency = new AtomicInteger(-1);
    AtomicReference<Long> capturedJitter = new AtomicReference<>(-1L);
    AtomicReference<String> capturedDb = new AtomicReference<>();

    AnchorRetryMain.JobFactory factory =
        (clickhouse, db, user, password, blobDir, retryNetwork, concurrency, jitterMs) -> {
          capturedConcurrency.set(concurrency);
          capturedJitter.set(jitterMs);
          capturedDb.set(db);
          return new AnchorRetryJob(List::of, noopArchive(), NOOP_SINK, concurrency, jitterMs);
        };

    AnchorRetryMain.run(
        new String[] {
          "--network=mainnet",
          "--anchor-archive-clickhouse=http://ch:8123"
          // concurrency, jitter-ms, and db intentionally omitted
        },
        factory);

    assertEquals(6, capturedConcurrency.get(), "default concurrency is 6");
    assertEquals(250L, capturedJitter.get(), "default jitter is 250 ms");
    assertEquals("sentry", capturedDb.get(), "default db is sentry");
  }

  // ── Negative: missing required args ───────────────────────────────────────────────────────────

  @Test
  void missingClickhouseArgReturnsExitOne() {
    AtomicBoolean factoryCalled = new AtomicBoolean(false);
    AnchorRetryMain.JobFactory factory =
        (c, d, u, p, b, n, conc, j) -> {
          factoryCalled.set(true);
          throw new AssertionError("factory must not be called when required arg is missing");
        };

    int exitCode = AnchorRetryMain.run(new String[] {"--network=mainnet"}, factory);

    assertEquals(1, exitCode, "missing --anchor-archive-clickhouse → exit code 1");
    assertFalse(factoryCalled.get(), "factory is not invoked on bad args");
  }

  @Test
  void missingNetworkArgReturnsExitOne() {
    int exitCode =
        AnchorRetryMain.run(
            new String[] {"--anchor-archive-clickhouse=http://ch:8123"},
            (c, d, u, p, b, n, conc, j) -> {
              throw new AssertionError("factory must not be called when --network is missing");
            });

    assertEquals(1, exitCode, "missing --network → exit code 1");
  }

  @Test
  void hardRuntimeFailureFromJobReturnsExitTwo() {
    // Stub source throws to simulate a ClickHouse connectivity failure during runOnce.
    AnchorRetryJob.FailedAnchorSource failingSource =
        () -> { throw new RuntimeException("connection refused"); };

    AnchorRetryMain.JobFactory factory =
        (c, d, u, p, b, n, conc, j) ->
            new AnchorRetryJob(failingSource, noopArchive(), NOOP_SINK, 1, 0L);

    int exitCode =
        AnchorRetryMain.run(
            new String[] {
              "--network=mainnet",
              "--anchor-archive-clickhouse=http://ch:8123"
            },
            factory);

    assertEquals(2, exitCode, "hard runtime failure from runOnce → exit code 2");
  }

  // ── Positive: mixed outcomes are still exit 0 ─────────────────────────────────────────────────

  @Test
  void emptyFailedSetCompletesWithExitZero() {
    // An empty source → no work, still exits 0 ("nothing to do" is not an error).
    int exitCode =
        AnchorRetryMain.run(
            new String[] {
              "--network=preview",
              "--anchor-archive-clickhouse=http://ch:8123"
            },
            (c, d, u, p, b, n, conc, j) ->
                new AnchorRetryJob(List::of, noopArchive(), NOOP_SINK, conc, j));

    assertEquals(0, exitCode, "empty failed set is not a hard failure");
  }

  @Test
  void mixedOutcomesExitZero() {
    // OK + MISMATCH + UNFETCHABLE in the same pass — still exit 0.
    byte[] doc = "{}".getBytes(StandardCharsets.UTF_8);
    byte[] okHash = Blake2b.hash256(doc);
    byte[] mismatchHash = Blake2b.hash256("other".getBytes(StandardCharsets.UTF_8));
    byte[] deadHash = Blake2b.hash256("dead".getBytes(StandardCharsets.UTF_8));

    AnchorRetryJob.FailedAnchorSource source =
        () ->
            List.of(
                fa("poolOk", "https://ok/", okHash),
                fa("poolMismatch", "https://mismatch/", mismatchHash),
                fa("poolDead", "https://dead/", deadHash));

    AnchorFetcher fetcher =
        (url, hash) -> {
          if (url.contains("ok")) {
            return new AnchorResolver.Result(
                AnchorResolver.Verdict.OK, doc, AnchorResolver.FailReason.NONE, 200, url);
          } else if (url.contains("mismatch")) {
            return new AnchorResolver.Result(
                AnchorResolver.Verdict.MISMATCH, null, AnchorResolver.FailReason.HASH_MISMATCH,
                200, url);
          } else {
            return new AnchorResolver.Result(
                AnchorResolver.Verdict.UNFETCHABLE, null, AnchorResolver.FailReason.HTTP_ERROR,
                404, url);
          }
        };

    List<String> verdicts = new ArrayList<>();
    MetadataAnchorSink collectingSink =
        new MetadataAnchorSink() {
          @Override public void accept(MetadataArchive.ArchiveRow r) { verdicts.add(r.hashVerified()); }
          @Override public void flush() {}
        };

    int exitCode =
        AnchorRetryMain.run(
            new String[] {
              "--network=mainnet",
              "--anchor-archive-clickhouse=http://ch:8123"
            },
            (c, d, u, p, b, n, conc, j) ->
                new AnchorRetryJob(source, new MetadataArchive(fetcher, (k, v) -> {}),
                    collectingSink, conc, j));

    assertEquals(0, exitCode, "mixed outcomes are still exit 0 — not a hard failure");
    assertEquals(3, verdicts.size(), "all three anchors produced a row");
    assertTrue(verdicts.contains("OK"), "revived anchor emits OK row");
    assertTrue(verdicts.contains("MISMATCH"), "hash-mismatch anchor emits MISMATCH row");
    assertTrue(verdicts.contains("UNFETCHABLE"), "dead anchor emits UNFETCHABLE row");
  }
}
