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
package com.zw3rk.bean.observability.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Golden test: a fixed clock/host/thread plus one event per core-subset namespace must render
 * byte-identically to {@code locli-trace-golden.jsonl}. The fixture pins the envelope
 * ({@code at}/{@code ns} as string/{@code data} with {@code kind}/{@code thread}/{@code host},
 * no {@code sev}) and every DNormal field of the subset.
 */
final class LocliTraceEmitterTest {

  static final Instant FIXED_AT = Instant.parse("2026-10-29T12:34:56.123456789Z");
  static final String HASH = "0123456789abcdef".repeat(4);
  static final String PREV_HASH = "aa".repeat(32);
  static final String ISSUER_HASH = "ef".repeat(28);
  static final String TXID = "11".repeat(32);

  static Map<String, Object> peer() {
    return TraceEvents.peer("127.0.0.1:3001 10.0.0.2:4002");
  }

  static Map<String, Object> fixedResources() {
    Map<String, Object> data = new TreeMap<>();
    data.put("kind", "ResourceStats");
    // Upstream keys verbatim (CentiCpu 900 = 9000 ms CPU; CentiGC 1 = 12 ms GC wall / 10;
    // CentiMut 899 = 900 - 1; Live/Heap/RSS in bytes): the fixture mirrors snapshotMap's shape
    // with fixed numbers.
    data.put("Alloc", 0L);
    data.put("CentiBlkIO", 0L);
    data.put("CentiCpu", 900L);
    data.put("CentiGC", 1L);
    data.put("CentiMut", 899L);
    data.put("FsRd", 0L);
    data.put("FsWr", 0L);
    data.put("GcsMajor", 0L);
    data.put("GcsMinor", 0L);
    data.put("Heap", 134217728L);
    data.put("Live", 12345678L);
    data.put("NetRd", 0L);
    data.put("NetWr", 0L);
    data.put("RSS", 234567890L);
    data.put("Threads", 17L);
    // Bean-only extras under their historic names.
    data.put("gcCountTotal", 7L);
    data.put("gcTimeMsTotal", 12L);
    data.put("heapCommittedBytes", 134217728L);
    data.put("heapMaxBytes", 2147483648L);
    data.put("heapUsedBytes", 12345678L);
    data.put("nonHeapUsedBytes", 8765432L);
    data.put("processCpuTimeMs", 9000L);
    data.put("rssBytes", 234567890L);
    data.put("threadCount", 17L);
    return data;
  }

  static void emitGolden(LocliTraceEmitter emitter) {
    Map<String, Object> peer = peer();
    emitter.emit(TraceEvents.resources(fixedResources()));
    emitter.emit(TraceEvents.ledgerMetrics(123456L, 7654321L, 0.987));
    emitter.emit(TraceEvents.forgeStartLeadershipCheck(123456L, 7654321L, 0.987));
    emitter.emit(TraceEvents.forgedBlock(123456L, HASH, 9876L, "GenesisHash"));
    emitter.emit(TraceEvents.adoptedBlock(123456L, HASH, 873L));
    emitter.emit(TraceEvents.forgeBlockContext(123456L, HASH + "@123456", 9875L));
    emitter.emit(TraceEvents.downloadedHeader(peer, 123455L, PREV_HASH, 9875L));
    emitter.emit(TraceEvents.sendFetchRequest(peer, PREV_HASH, 3L));
    emitter.emit(TraceEvents.completedBlockFetch(peer, PREV_HASH, 870L, 0.234));
    emitter.emit(TraceEvents.blockFetchServerSendBlock(peer, PREV_HASH));
    emitter.emit(
        TraceEvents.addedToCurrentChain(
            HASH + "@123456",
            TraceEvents.praosTiebreakerView(
                9876L, 0L, 123456L, ISSUER_HASH, 3L, "00".repeat(32))));
    emitter.emit(TraceEvents.txInboundCollected(peer, 5L));
    emitter.emit(TraceEvents.txInboundProcessed(peer, 4L, 1L));
    emitter.emit(TraceEvents.mempoolAddedTx(TXID, 42L, 10240L));
    emitter.emit(TraceEvents.mempoolRemoveTxs(List.of(TXID, PREV_HASH), 40L, 9000L));
    emitter.emit(TraceEvents.mempoolRejectedTx(TXID, 41L, 9500L));
    emitter.emit(TraceEvents.forgeNodeIsLeader(123456L));
    emitter.emit(TraceEvents.forgeNodeNotLeader(123456L));
    emitter.emit(TraceEvents.forgeLedgerState(123456L));
    emitter.emit(TraceEvents.forgeLedgerView(123456L));
    emitter.emit(TraceEvents.forgeTickedLedgerState(123456L, PREV_HASH + "@123455"));
    emitter.emit(
        TraceEvents.forgingMempoolSnapshot(123456L, PREV_HASH + "@123455", PREV_HASH, 123455L));
    emitter.emit(TraceEvents.forgeNoLedgerState(123456L));
    emitter.emit(TraceEvents.forgeNoLedgerView(123456L));
    emitter.emit(TraceEvents.didntAdoptBlock(123456L));
    emitter.emit(TraceEvents.slotIsImmutable(123456L, 123400L, 9870L));
    emitter.emit(TraceEvents.nodeCannotForge(123456L, "no leader credentials"));
    emitter.emit(TraceEvents.forgedInvalidBlock(123456L, "block failed validation"));
    emitter.emit(TraceEvents.forgeStateUpdateError(123456L, "ledger update failed"));
    emitter.emit(TraceEvents.adoptionThreadDied(123456L, HASH, 873L));
    emitter.emit(TraceEvents.blockFromFuture(123456L, 123500L));
    emitter.emit(TraceEvents.blockFetchBatchEvent("AddedFetchRequest", peer));
    emitter.emit(TraceEvents.blockFetchBatchEvent("AcknowledgedFetchRequest", peer));
    emitter.emit(TraceEvents.blockFetchBatchEvent("StartedFetchBatch", peer));
    emitter.emit(TraceEvents.blockFetchBatchEvent("CompletedFetchBatch", peer));
    emitter.emit(TraceEvents.blockFetchBatchEvent("RejectedFetchBatch", peer));
    emitter.emit(TraceEvents.blockFetchClientTerminating(peer, 2L));
    Map<String, Object> decision = new TreeMap<>();
    decision.put("peer", peer());
    emitter.emit(TraceEvents.peersFetch(List.of(decision)));
    emitter.emit(TraceEvents.peerStarvedUs(peer));
    emitter.emit(TraceEvents.txInboundMempoolDecision(true, peer, 4L, 0.012));
    emitter.emit(TraceEvents.txInboundMempoolDecision(false, peer, 1L, 0.003));
    emitter.emit(TraceEvents.txInboundRequestMore(true, 3L));
    emitter.emit(TraceEvents.txInboundRequestMore(false, 0L));
    emitter.emit(TraceEvents.txInboundError("peer disconnected"));
    emitter.emit(TraceEvents.txInboundDecision("accept"));
    emitter.emit(TraceEvents.txInboundTerminated());
    emitter.emit(TraceEvents.mempoolManuallyRemovedTxs(2L, 1L, 39L, 8900L));
    emitter.emit(TraceEvents.mempoolSynced(123456L));
    emitter.emit(TraceEvents.mempoolSyncNotNeeded(TraceEvents.realPoint(123455L, PREV_HASH)));
    emitter.emit(TraceEvents.mempoolAttemptAdd(TXID));
    emitter.emit(TraceEvents.mempoolTipMovedBetweenSTMBlocks());
  }

  @Test
  void goldenFixtureMatchesByteForByte() throws Exception {
    StringBuilder sink = new StringBuilder();
    LocliTraceEmitter emitter =
        new LocliTraceEmitter(sink, () -> FIXED_AT, "testhost", () -> "42");
    emitGolden(emitter);

    assertEquals(
        readGolden(), sink.toString(), "emitter output must match the golden fixture");
  }

  /**
   * Reads the golden fixture, skipping {@code #} header-comment lines (provenance and the
   * self-referential limitation note, which are documentation, not trace output).
   */
  static String readGolden() throws Exception {
    String raw;
    try (var stream =
        Objects.requireNonNull(
            LocliTraceEmitterTest.class.getResourceAsStream("locli-trace-golden.jsonl"),
            "golden fixture missing")) {
      raw = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }
    // The emitter writes one '\n'-terminated line per event and no blank lines; split drops
    // the trailing empty part, so re-joining with '\n' reproduces the byte stream exactly.
    StringBuilder kept = new StringBuilder();
    for (String line : raw.split("\n")) {
      if (!line.startsWith("#") && !line.isEmpty()) {
        kept.append(line).append('\n');
      }
    }
    return kept.toString();
  }

  @Test
  void envelopeHasFiveKeysAndNoSev() {
    StringBuilder sink = new StringBuilder();
    LocliTraceEmitter emitter =
        new LocliTraceEmitter(sink, () -> FIXED_AT, "testhost", () -> "42");
    emitter.emit(TraceEvents.forgeStartLeadershipCheck(1L, 0L, 0.0));
    String line = sink.toString().trim();
    assertTrue(line.startsWith("{\"at\":\"2026-10-29T12:34:56.123456789Z\",\"ns\":\""),
        "envelope starts with at then ns, got: " + line);
    assertTrue(
        line.contains(
            "\"data\":{\"chainDensity\":0.0,\"kind\":\"TraceStartLeadershipCheck\",\"slot\":1,"
                + "\"utxoSize\":0}"),
        "data carries kind, got: " + line);
    assertTrue(line.endsWith(",\"thread\":\"42\",\"host\":\"testhost\"}"),
        "envelope ends with thread then host, got: " + line);
    assertTrue(!line.contains("\"sev\""), "locli envelope carries no sev, got: " + line);
  }

  /**
   * locli-conformance: the golden stream carries every field locli's stream interpreter requires,
   * so locli parses (not skips) our events. The tables below are transcribed from upstream, not
   * from our factories:
   *
   * <ul>
   *   <li>Resources: {@code parsePartialResourceStates} in
   *       {@code bench/locli/src/Cardano/Unlog/LogObject.hs} reads the fifteen keys asserted
   *       here (all but {@code Heap}/{@code NetRd}/{@code NetWr}/{@code FsRd}/{@code FsWr} via
   *       required {@code .:}) as {@code Word64}.
   *   <li>Leadership: the {@code TraceStartLeadershipCheck} entry reads {@code slot} (required)
   *       plus {@code utxoSize}/{@code chainDensity} (optional, honoured when positive — the
   *       residue of the former {@code Forge.Loop.StartLeadershipCheckPlus} namespace); the
   *       separate {@code LedgerMetrics} entry requires {@code slot}, {@code utxoSize} and
   *       {@code chainDensity} under namespace and kind {@code "LedgerMetrics"}.
   * </ul>
   */
  @Test
  void goldenSatisfiesLocliRequiredKeys() throws Exception {
    String golden = readGolden();

    String resources = lineFor(golden, "\"ns\":\"Resources\"");
    assertTrue(
        resources.contains("\"kind\":\"ResourceStats\""), "Resources kind, got: " + resources);
    for (String key :
        List.of(
            "CentiCpu", "CentiGC", "CentiMut", "GcsMajor", "GcsMinor", "Alloc", "Live", "Heap",
            "RSS", "CentiBlkIO", "NetRd", "NetWr", "FsRd", "FsWr", "Threads")) {
      assertTrue(
          resources.contains("\"" + key + "\":"),
          "Resources carries upstream key " + key + ", got: " + resources);
    }
    assertTrue(
        !resources.contains(":-1"),
        "no negative Resources values (locli parses Word64), got: " + resources);

    String metrics = lineFor(golden, "\"ns\":\"LedgerMetrics\"");
    assertTrue(
        metrics.contains("\"kind\":\"LedgerMetrics\""), "LedgerMetrics kind, got: " + metrics);
    for (String key : List.of("\"slot\":", "\"utxoSize\":", "\"chainDensity\":")) {
      assertTrue(metrics.contains(key), "LedgerMetrics carries " + key + ", got: " + metrics);
    }

    String check = lineFor(golden, "\"ns\":\"Forge.Loop.StartLeadershipCheck\"");
    assertTrue(
        check.contains("\"kind\":\"TraceStartLeadershipCheck\""),
        "leadership kind, got: " + check);
    for (String key : List.of("\"slot\":", "\"utxoSize\":", "\"chainDensity\":")) {
      assertTrue(check.contains(key), "leadership check carries " + key + ", got: " + check);
    }

    assertTrue(
        !golden.contains("delegMapSize"),
        "no delegMapSize anywhere: no upstream event carries it and locli never reads it");
  }

  /** The single golden line whose envelope carries the given {@code "ns"} marker. */
  private static String lineFor(String golden, String nsMarker) {
    String found = null;
    for (String line : golden.split("\n")) {
      if (line.contains(nsMarker)) {
        assertTrue(found == null, "golden carries " + nsMarker + " exactly once");
        found = line;
      }
    }
    assertTrue(found != null, "golden carries " + nsMarker);
    return found;
  }

  @Test
  void atOmitsZeroFractionAndTrimsTrailingZeros() {
    assertAt("1970-01-01T00:00:00Z", Instant.ofEpochSecond(0));
    assertAt("2026-10-29T12:34:56.123456789Z", FIXED_AT);
    assertAt("2026-10-29T12:34:56.0012Z", Instant.parse("2026-10-29T12:34:56.0012Z"));
  }

  /** HC75: the fraction is ASCII under a default locale with non-ASCII digits. */
  @Test
  void atStaysRfc3339UnderANonAsciiDigitLocale() {
    java.util.Locale saved = java.util.Locale.getDefault();
    try {
      for (String tag : List.of("hi-IN-u-nu-deva", "ar-EG-u-nu-arab")) {
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag(tag));
        assertAt("2026-10-29T12:34:56.0012Z", Instant.parse("2026-10-29T12:34:56.0012Z"));
        assertAt("2026-10-29T12:34:56.123456789Z", FIXED_AT);
      }
    } finally {
      java.util.Locale.setDefault(saved);
    }
  }

  private static void assertAt(String expected, Instant at) {
    StringBuilder sb = new StringBuilder();
    LocliTraceEmitter.appendAt(sb, at);
    assertEquals(expected, sb.toString());
  }

  @Test
  void stringsEscapeLikeAeson() {
    StringBuilder sink = new StringBuilder();
    LocliTraceEmitter emitter =
        new LocliTraceEmitter(sink, () -> FIXED_AT, "h", () -> "1");
    emitter.emit("X.Y", Map.of("kind", "K", "reason", "q\"\\q\n\r\t\u0001é"));
    String line = sink.toString().trim();
    assertTrue(
        line.contains("\"reason\":\"q\\\"\\\\q\\n\\r\\t\\u0001é\""),
        "only aeson escapes apply; non-ASCII stays raw, got: " + line);
  }

  @Test
  void dataKeysRenderInAscendingOrder() {
    StringBuilder sink = new StringBuilder();
    LocliTraceEmitter emitter =
        new LocliTraceEmitter(sink, () -> FIXED_AT, "h", () -> "1");
    emitter.emit("X.Y", Map.of("kind", "K", "zeta", 1L, "alpha", 2L));
    assertTrue(
        sink.toString().contains("\"data\":{\"alpha\":2,\"kind\":\"K\",\"zeta\":1}"),
        "keys sort ascending like aeson, got: " + sink);
  }

  @Test
  void dataWithoutKindIsRejected() {
    LocliTraceEmitter emitter =
        new LocliTraceEmitter(new StringBuilder(), () -> FIXED_AT, "h", () -> "1");
    assertThrows(IllegalArgumentException.class, () -> emitter.emit("X.Y", Map.of("slot", 1L)));
    assertThrows(
        IllegalArgumentException.class, () -> new TraceEvent("X.Y", Map.of("slot", 1L)));
  }

  @Test
  void appendAtOmitsFractionWhenNanoIsZero() {
    StringBuilder sb = new StringBuilder();
    LocliTraceEmitter.appendAt(sb, Instant.ofEpochSecond(0));
    assertEquals("1970-01-01T00:00:00Z", sb.toString());
  }

  @Test
  void appendAtKeepsLeadingZeros() {
    StringBuilder sb = new StringBuilder();
    LocliTraceEmitter.appendAt(
        sb, Instant.parse("2026-10-29T12:34:56.000000005Z"));
    assertEquals("2026-10-29T12:34:56.000000005Z", sb.toString());
  }

  @Test
  void appendAtStripsTrailingZeros() {
    StringBuilder sb = new StringBuilder();
    LocliTraceEmitter.appendAt(sb, Instant.parse("2026-10-29T12:34:56.1234Z"));
    assertEquals("2026-10-29T12:34:56.1234Z", sb.toString());

    sb.setLength(0);
    LocliTraceEmitter.appendAt(sb, Instant.ofEpochSecond(0, 123_400_000));
    assertEquals("1970-01-01T00:00:00.1234Z", sb.toString());
  }

  @Test
  void appendAtKeepsFullNineDigits() {
    StringBuilder sb = new StringBuilder();
    LocliTraceEmitter.appendAt(sb, Instant.ofEpochSecond(0, 999_999_999));
    assertEquals("1970-01-01T00:00:00.999999999Z", sb.toString());
  }

  @Test
  void syncConstructorsStaySynchronous() {
    LocliTraceEmitter sync =
        new LocliTraceEmitter(new StringBuilder(), () -> FIXED_AT, "h", () -> "1");
    assertFalse(sync.isAsync(), "existing constructors must stay synchronous");
    assertEquals(0L, sync.droppedCount());
  }

  @Test
  void asyncMatchesSyncBytesAndStampsAtAndThread() throws Exception {
    StringBuilder syncSink = new StringBuilder();
    new LocliTraceEmitter(syncSink, () -> FIXED_AT, "testhost", () -> "42")
        .emit(TraceEvents.forgeStartLeadershipCheck(1L, 0L, 0.0));

    StringBuilder asyncSink = new StringBuilder();
    LocliTraceEmitter emitter =
        LocliTraceEmitter.async(asyncSink, () -> FIXED_AT, "testhost", () -> "42");
    try {
      assertTrue(emitter.isAsync(), "async() must background-batch writes");
      emitter.emit(TraceEvents.forgeStartLeadershipCheck(1L, 0L, 0.0));
      emitter.flush();
      assertEquals(
          syncSink.toString(), asyncSink.toString(), "async bytes must match sync bytes");
    } finally {
      emitter.close();
    }
  }

  @Test
  void asyncFlushBarrierCompletesEveryPriorEmit() throws Exception {
    StringBuilder sink = new StringBuilder();
    LocliTraceEmitter emitter =
        LocliTraceEmitter.async(sink, () -> FIXED_AT, "testhost", () -> "7");
    try {
      int events = 1_000;
      for (int i = 0; i < events; i++) {
        emitter.emit(TraceEvents.mempoolAddedTx(TXID, i, 1024L));
      }
      emitter.flush();
      int lines = sink.toString().split("\n").length;
      assertEquals(events, lines, "flush must drain every prior emit, got: " + lines);
    } finally {
      emitter.close();
    }
  }

  @Test
  void asyncCloseDrainsAndRejectsFurtherEmits() throws Exception {
    StringBuilder sink = new StringBuilder();
    LocliTraceEmitter emitter =
        LocliTraceEmitter.async(sink, () -> FIXED_AT, "testhost", () -> "9");
    int events = 200;
    for (int i = 0; i < events; i++) {
      emitter.emit(TraceEvents.mempoolAddedTx(TXID, i, 512L));
    }
    emitter.close();
    int lines = sink.toString().split("\n").length;
    assertEquals(events, lines, "close must drain every prior emit, got: " + lines);
    emitter.close();
    assertThrows(
        IllegalStateException.class,
        () -> emitter.emit(TraceEvents.mempoolAddedTx(TXID, 0L, 1L)),
        "emit after close must fail loudly, not vanish");
  }

  @Test
  void asyncNeverBlocksEightConcurrentProducers() throws Exception {
    StringBuilder sink = new StringBuilder();
    LocliTraceEmitter emitter =
        LocliTraceEmitter.async(
            sink,
            Instant::now,
            "testhost",
            () -> String.valueOf(Thread.currentThread().threadId()));
    int producers = 8;
    int perProducer = 500;
    ExecutorService pool = Executors.newFixedThreadPool(producers);
    CountDownLatch ready = new CountDownLatch(producers);
    CountDownLatch done = new CountDownLatch(producers);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    try {
      for (int p = 0; p < producers; p++) {
        pool.execute(
            () -> {
              ready.countDown();
              try {
                ready.await();
                for (int i = 0; i < perProducer; i++) {
                  emitter.emit(TraceEvents.mempoolAddedTx(TXID, i, 256L));
                }
              } catch (Throwable t) {
                failure.compareAndSet(null, t);
              } finally {
                done.countDown();
              }
            });
      }
      assertTrue(
          done.await(30, TimeUnit.SECONDS), "8 producers must finish without blocking on I/O");
      if (failure.get() != null) {
        throw new AssertionError("producer failed", failure.get());
      }
      emitter.flush();
      int lines = sink.toString().isEmpty() ? 0 : sink.toString().split("\n").length;
      long dropped = emitter.droppedCount();
      assertEquals(
          (long) producers * perProducer,
          (long) lines + dropped,
          "every emit is either written or drop-counted, lines=" + lines + " dropped=" + dropped);
      assertTrue(lines > 0, "concurrent emits must land in the sink");
    } finally {
      pool.shutdownNow();
      emitter.close();
    }
  }
}
