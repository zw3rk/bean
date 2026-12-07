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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AdmissionMode;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.TxObserver;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.DiffusionObserver;
import com.zw3rk.bean.node.relay.LoggingChainReader;
import com.zw3rk.bean.observability.trace.LocliTraceEmitter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The locli hookup attaches to real node seams: env-gated sink selection, the mempool admit seam
 * (every verdict becomes one {@code Mempool.*} line and the chained observer still runs), and the
 * live {@code Resources} loop.
 */
final class LocliTraceHookupTest {

  private static LocliTraceEmitter fixedEmitter(StringBuilder sink) {
    return new LocliTraceEmitter(
        sink, () -> Instant.parse("2026-10-29T12:34:56.123456789Z"), "testhost", () -> "42");
  }

  @Test
  void disabledSpecOpensNothing() throws Exception {
    assertNull(LocliTraceHookup.openEmitter(null));
    assertNull(LocliTraceHookup.openEmitter(""));
    assertNull(LocliTraceHookup.openEmitter("  "));
    assertNull(LocliTraceHookup.openEmitter("off"));
    assertNull(LocliTraceHookup.openEmitter("none"));
  }

  @Test
  void mempoolRejectBecomesRejectedTxAndNextStillRuns() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    StringBuilder sink = new StringBuilder();
    List<TxObserver.Observation> seen = new ArrayList<>();
    LocliTraceHookup.attachMempool(mempool, fixedEmitter(sink), seen::add);

    mempool.admit(new byte[] {0x01, 0x02, 0x03});

    assertEquals(1, seen.size(), "the chained observer still runs behind the trace");
    assertTrue(
        seen.get(0).verdict() != TxObserver.Verdict.ACCEPTED,
        "garbage is not admitted, got: " + seen.get(0).verdict());
    String line = sink.toString().trim();
    assertTrue(
        line.contains("\"ns\":\"Mempool.RejectedTx\""),
        "a reject emits RejectedTx, got: " + line);
    assertTrue(
        line.contains("\"kind\":\"TraceMempoolRejectedTx\""), "kind is set, got: " + line);
    assertTrue(line.contains("\"mempoolSize\""), "pool size rides along, got: " + line);
    assertTrue(
        line.contains("\"errdetails\":"), "rejection reason rides as errdetails, got: " + line);
    assertTrue(
        line.contains("\"tx\":{\"txid\":"),
        "tx is a txid object like AddedTx, got: " + line);
  }

  /**
   * A1: a served header announces with {@code risingEdge: true} plus the peer, immediately
   * followed by its falling-edge twin without the key — the pair locli's {@code
   * ChainSync.ServerHeader.Update} interpreter needs to count an announce.
   */
  @Test
  void servedHeaderAnnounceEmitsRisingEdgePlusFallingTwin() {
    StringBuilder sink = new StringBuilder();
    LocliTraceHookup.setInstalledForTests(fixedEmitter(sink));
    LocliN2nTrace.install();
    try {
      byte[] hash = new byte[32];
      hash[0] = 0x11;
      byte[] tipHash = new byte[32];
      tipHash[0] = 0x22;
      Point header = Point.at(10L, hash);
      Tip tip = new Tip(Point.at(9L, tipHash), 7L);
      ChainReader stub =
          new ChainReader() {
            @Override
            public Tip tip() {
              return tip;
            }

            @Override
            public Optional<Point> findIntersect(List<Point> points) {
              return Optional.empty();
            }

            @Override
            public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
              return Optional.empty();
            }

            @Override
            public Optional<byte[]> block(Point point) {
              return Optional.empty();
            }
          };
      new LoggingChainReader(stub, "test-peer:1", DiffusionObserver.NOOP)
          .onServedForward(header, true);

      List<String> updates =
          sink.toString()
              .lines()
              .filter(line -> line.contains("\"ns\":\"ChainSync.ServerHeader.Update\""))
              .toList();
      assertEquals(2, updates.size(), "rising edge plus falling-edge twin, got: " + sink);
      assertTrue(
          updates.get(0).contains("\"risingEdge\":true"),
          "rising edge is marked, got: " + updates.get(0));
      assertTrue(
          updates.get(0).contains("\"connectionId\":\"test-peer:1\""),
          "announce carries the peer, got: " + updates.get(0));
      assertTrue(
          updates.get(0).contains("\"addBlock\":\"" + LocliTraceHookup.hex(hash) + "@10\""),
          "announce carries the served header, got: " + updates.get(0));
      assertTrue(
          !updates.get(1).contains("risingEdge"), "twin omits the key, got: " + updates.get(1));
    } finally {
      LocliN2nTrace.reset();
      LocliTraceHookup.clearInstalledForTests();
    }
  }

  @Test
  void mempoolAcceptBecomesAddedTxWithTxid() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    StringBuilder sink = new StringBuilder();
    byte[] txid = new byte[32];
    txid[0] = 0x11;
    LocliTraceHookup.mempoolObserver(fixedEmitter(sink), mempool, null)
        .observed(
            new TxObserver.Observation(
                new byte[] {0x01},
                Optional.of(txid),
                TxObserver.Verdict.ACCEPTED,
                AdmissionMode.STRICT,
                "",
                Optional.empty()));

    String line = sink.toString().trim();
    assertTrue(
        line.contains("\"ns\":\"Mempool.AddedTx\""), "an accept emits AddedTx, got: " + line);
    assertTrue(
        line.contains(HexFormat.of().formatHex(txid)), "the txid renders as hex, got: " + line);
  }

  @Test
  void attachMempoolChainsPreviouslyInstalledObserver() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    List<TxObserver.Observation> previouslyInstalled = new ArrayList<>();
    // Whatever is installed when the hookup runs must keep flowing after it: the caller passes
    // the previously installed observer explicitly (the mempool exposes no getter).
    TxObserver prev = previouslyInstalled::add;
    mempool.observe(prev);

    StringBuilder sink = new StringBuilder();
    LocliTraceHookup.attachMempool(mempool, fixedEmitter(sink), prev);
    mempool.admit(new byte[] {0x01, 0x02, 0x03});

    assertEquals(1, previouslyInstalled.size(), "the previously installed observer still runs");
    assertTrue(
        sink.toString().contains("\"ns\":\"Mempool.RejectedTx\""),
        "and the trace fires too, got: " + sink);
  }

  @Test
  void maybeInstallWithExplicitObserverPreservesIt(@TempDir Path dir) throws Exception {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    BootProbe probe =
        new BootProbe(null, mempool, null, null, List.of(), null, false, null, null, null);
    List<TxObserver.Observation> previouslyInstalled = new ArrayList<>();

    Path trace = dir.resolve("node.jsonl");
    try (var install =
        LocliTraceHookup.maybeInstall(probe, trace.toString(), previouslyInstalled::add)) {
      assertNotNull(install);
      mempool.admit(new byte[] {0x05, 0x06});
      assertEquals(1, previouslyInstalled.size(), "explicit observer preserved on install");
      LocliTraceHookup.installed().flush();
      String content = Files.readString(trace, StandardCharsets.UTF_8);
      assertTrue(content.contains("Mempool.RejectedTx"), "admit seam writes, got: " + content);
    }
  }

  /**
   * AD20 (-): closing the installation detaches the trace observer and puts back the previously
   * installed one, so a later admit emits nothing into the closed writer. (+): the previous
   * observer keeps running after close, and the trace saw the admit made while installed.
   */
  @Test
  void ad20CloseDetachesTheAdmitObserverAndRestoresThePreviousOne(@TempDir Path dir)
      throws Exception {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    List<TxObserver.Observation> previous = new ArrayList<>();
    Path trace = dir.resolve("node.jsonl");
    LocliTraceHookup.clearInstalledForTests();
    var install = LocliTraceHookup.maybeInstall(mempool, trace.toString(), previous::add);
    assertNotNull(install);
    mempool.admit(new byte[] {0x01, 0x02});
    LocliTraceHookup.installed().flush();
    assertEquals(1, previous.size());
    assertEquals(
        1,
        occurrences(
            Files.readString(trace, StandardCharsets.UTF_8), "\"ns\":\"Mempool.RejectedTx\""));
    install.close();
    String afterClose = Files.readString(trace, StandardCharsets.UTF_8);
    mempool.admit(new byte[] {0x03, 0x04});
    assertEquals(2, previous.size(), "AD20: the previously installed observer runs on");
    assertEquals(afterClose, Files.readString(trace, StandardCharsets.UTF_8));
    assertNull(LocliTraceHookup.installed(), "close unpublishes the seam emitter");
  }

  @Test
  void resourcesLoopEmitsLiveSnapshot(@TempDir Path dir) throws Exception {
    StringBuilder sink = new StringBuilder();
    var loop =
        LocliTraceHookup.startResourcesLoop(fixedEmitter(sink), Duration.ofMillis(10));
    try {
      long deadline = System.currentTimeMillis() + 5_000L;
      while (!sink.toString().contains("\"ns\":\"Resources\"")
          && System.currentTimeMillis() < deadline) {
        Thread.sleep(20L);
      }
    } finally {
      loop.shutdownNow();
    }
    String out = sink.toString().trim().split("\n")[0];
    assertTrue(out.contains("\"kind\":\"ResourceStats\""), "live snapshot line, got: " + out);
  }

  @Test
  void productionSeamInstallsNothingWhenEnvOff() {
    String env = System.getenv(LocliTraceHookup.LOCLI_TRACE_ENV);
    Assumptions.assumeTrue(
        env == null
            || env.isBlank()
            || env.equalsIgnoreCase("off")
            || env.equalsIgnoreCase("none"),
        () -> "BEAN_LOCLI_TRACE is set (" + env + "); the gated-off case is not observable here");
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    BootProbe probe =
        new BootProbe(null, mempool, null, null, List.of(), null, false, null, null, null);
    assertNull(
        FullNodeMain.maybeInstallLocliTrace(probe),
        "the production install is a no-op when the env gate is off");
    assertNull(
        FullNodeMain.maybeInstallLocliTrace((BootProbe) null),
        "a null probe installs nothing when the env gate is off");
  }

  @Test
  void maybeInstallIsOffByDefaultAndWritesFileWhenEnabled(@TempDir Path dir) throws Exception {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    BootProbe probe =
        new BootProbe(null, mempool, null, null, List.of(), null, false, null, null, null);

    assertNull(
        LocliTraceHookup.maybeInstall(probe, "off"), "unset-equivalent spec installs nothing");

    Path trace = dir.resolve("node.jsonl");
    System.setProperty(LocliTraceHookup.RESOURCES_MILLIS_PROP, "10");
    try (var install = LocliTraceHookup.maybeInstall(probe, trace.toString())) {
      assertNotNull(install, "a file spec installs the hookup");
      mempool.admit(new byte[] {0x05, 0x06});
      long deadline = System.currentTimeMillis() + 5_000L;
      String content = "";
      while ((!content.contains("RejectedTx") || !content.contains("ResourceStats"))
          && System.currentTimeMillis() < deadline) {
        Thread.sleep(20L);
        content = Files.readString(trace, StandardCharsets.UTF_8);
      }
      assertTrue(content.contains("Mempool.RejectedTx"), "admit seam writes, got: " + content);
      assertTrue(content.contains("ResourceStats"), "resources loop writes, got: " + content);
    } finally {
      System.clearProperty(LocliTraceHookup.RESOURCES_MILLIS_PROP);
    }
  }

  @Test
  void aLiveEmitterMakesASecondInstallANoOp(@TempDir Path dir) throws Exception {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    BootProbe probe =
        new BootProbe(null, mempool, null, null, List.of(), null, false, null, null, null);
    Path trace = dir.resolve("node.jsonl");
    Path second = dir.resolve("second.jsonl");
    LocliTraceHookup.clearInstalledForTests();
    try (var install = LocliTraceHookup.maybeInstall(mempool, trace.toString())) {
      assertNotNull(install, "a file spec installs the hookup");
      LocliTraceEmitter first = LocliTraceHookup.installed();
      assertNotNull(first, "install publishes the seam emitter");
      mempool.admit(new byte[] {0x01, 0x02, 0x03});
      LocliTraceHookup.installed().flush();
      assertEquals(
          1,
          occurrences(
              Files.readString(trace, StandardCharsets.UTF_8), "\"ns\":\"Mempool.RejectedTx\""),
          "the first install observes the admit");
      assertNull(
          LocliTraceHookup.maybeInstall(probe, second.toString()),
          "a second install returns null while the emitter is live");
      assertSame(first, LocliTraceHookup.installed(), "the first emitter stays published");
      assertFalse(Files.exists(second), "the second spec must not open a sink");
      mempool.admit(new byte[] {0x05, 0x06});
      LocliTraceHookup.installed().flush();
      assertEquals(
          2,
          occurrences(
              Files.readString(trace, StandardCharsets.UTF_8), "\"ns\":\"Mempool.RejectedTx\""),
          "a second install must not chain another admit observer");
      LocliTraceHookup.clearInstalledForTests();
      try (var again =
          LocliTraceHookup.maybeInstall(mempool, dir.resolve("after-clear.jsonl").toString())) {
        assertNotNull(again, "clearInstalledForTests allows a later install");
        assertNotNull(LocliTraceHookup.installed(), "the later install publishes an emitter");
      }
    } finally {
      LocliTraceHookup.clearInstalledForTests();
    }
  }

  private static int occurrences(String text, String needle) {
    int count = 0;
    int from = 0;
    while (true) {
      int at = text.indexOf(needle, from);
      if (at < 0) {
        return count;
      }
      count++;
      from = at + needle.length();
    }
  }

  @Test
  void emitWithNoInstallDropsSilently() {
    LocliTraceHookup.clearInstalledForTests();
    LocliTraceHookup.emit(
        new com.zw3rk.bean.observability.trace.TraceEvent(
            "Test.Nothing", java.util.Map.of("kind", "Nothing")));
  }

  @Test
  void installedEmitterReceivesSeamLinesAndCloseUnpublishes(@TempDir Path dir) throws Exception {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    BootProbe probe =
        new BootProbe(null, mempool, null, null, List.of(), null, false, null, null, null);
    Path trace = dir.resolve("node.jsonl");
    LocliTraceHookup.clearInstalledForTests();
    try (var install = LocliTraceHookup.maybeInstall(probe, trace.toString())) {
      assertNotNull(install, "a file spec installs the hookup");
      assertNotNull(LocliTraceHookup.installed(), "install publishes the seam emitter");
      LocliTraceHookup.emit(
          new com.zw3rk.bean.observability.trace.TraceEvent(
              "Test.Seam", java.util.Map.of("kind", "Seam")));
      install.close();
      assertNull(LocliTraceHookup.installed(), "close unpublishes the seam emitter");
      String content = Files.readString(trace, StandardCharsets.UTF_8);
      assertTrue(content.contains("Test.Seam"), "seam emit lands in the file, got: " + content);
    } finally {
      LocliTraceHookup.clearInstalledForTests();
    }
  }

  @Test
  void emitNeverThrowsOnAEmitterFailure() {
    LocliTraceEmitter failing =
        new LocliTraceEmitter(
            new Appendable() {
              @Override
              public Appendable append(CharSequence csq) {
                throw new RuntimeException("sink boom");
              }

              @Override
              public Appendable append(CharSequence csq, int start, int end) {
                throw new RuntimeException("sink boom");
              }

              @Override
              public Appendable append(char c) {
                throw new RuntimeException("sink boom");
              }
            });
    LocliTraceHookup.clearInstalledForTests();
    LocliTraceHookup.setInstalledForTests(failing);
    try {
      LocliTraceHookup.emit(
          new com.zw3rk.bean.observability.trace.TraceEvent(
              "Test.Boom", java.util.Map.of("kind", "Boom")));
    } finally {
      LocliTraceHookup.clearInstalledForTests();
    }
  }

  @Test
  void hexFormatsLowercase() {
    assertEquals("00ffab", LocliTraceHookup.hex(new byte[] {0x00, (byte) 0xff, (byte) 0xab}));
  }

  @Test
  void throwingSupplierNeverPropagates(@TempDir Path dir) throws Exception {
    // The seam form must contain event-construction throws: with no install the supplier must
    // not even run; with an install its throw is logged and dropped, never propagated.
    boolean[] ran = {false};
    java.util.function.Supplier<com.zw3rk.bean.observability.trace.TraceEvent> throwing =
        () -> {
          ran[0] = true;
          throw new RuntimeException("construction boom");
        };
    LocliTraceHookup.clearInstalledForTests();
    LocliTraceHookup.emit(throwing);
    assertTrue(!ran[0], "with no install the supplier must not run");
    StringBuilder out = new StringBuilder();
    LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(out));
    try {
      LocliTraceHookup.emit(throwing);
      assertTrue(ran[0], "with an install the supplier runs");
      assertTrue(out.isEmpty(), "a thrown construction leaves no line, got: " + out);
    } finally {
      LocliTraceHookup.clearInstalledForTests();
    }
  }
}
