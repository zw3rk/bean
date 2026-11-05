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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.BlockSizeEstimate;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.observability.trace.LocliTraceEmitter;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Q5 and Q6 against the node-app translator. One {@code requested} is one {@code SendFetchRequest}
 * for the whole range: {@code length} is {@code last.blockNo - first.blockNo + 1}, which locli
 * stores as {@code boChainDelta}. A two-block range therefore has {@code boChainDelta != 1} and is
 * excluded from the peer CDF; the test asserts that field and that the range was not split into
 * length-1 requests. Completions are whatever the body-check caller passes to {@code completed}.
 */
final class LocliBlockFetchTraceTest {

  private static final String REMOTE = "10.0.0.1:3001";
  private static final Instant SYSTEM_START = Instant.parse("2022-06-20T00:00:00Z");

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BlockHeader header(long blockNo, long slot) {
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(blockNo)
            .writeUInt(slot)
            .writeNull()
            .writeBytes(filled(32, 0x11))
            .writeBytes(filled(32, (int) (0x20 + blockNo)))
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33))
            .writeBytes(filled(80, 0x44))
            .writeUInt(4)
            .writeBytes(filled(32, 0x55))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x66))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x77))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(filled(448, 0x88))
            .toByteArray();
    return BlockHeader.decodeConway(raw);
  }

  private static final class TraceCapture implements AutoCloseable {
    final StringBuilder out = new StringBuilder();
    private final LocliTraceEmitter previous;

    TraceCapture() {
      previous = LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(out));
      LocliBlockFetchTrace.setSlotClockForTests(new SlotClock(SYSTEM_START, Duration.ofSeconds(1)));
    }

    List<String> kind(String kind) {
      return out.toString().lines().filter(line -> line.contains("\"kind\":\"" + kind + "\"")).toList();
    }

    @Override
    public void close() {
      if (previous == null) {
        LocliTraceHookup.clearInstalledForTests();
      } else {
        LocliTraceHookup.setInstalledForTests(previous);
      }
      LocliBlockFetchTrace.clearSlotClockForTests();
    }
  }

  @Test
  void oneBlockRangeIsLengthOneAndTwoBlockRangeIsNotSplit() {
    BlockHeader one = header(4, 4);
    assertEquals(1L, LocliBlockFetchTrace.blockSpan(List.of(one)));

    BlockHeader first = header(10, 10);
    BlockHeader second = header(11, 11);
    long span = LocliBlockFetchTrace.blockSpan(List.of(first, second));
    assertEquals(second.blockNo() - first.blockNo() + 1, span);
    assertEquals(2L, span);
    assertTrue(span != 1L, "boChainDelta is this length, so a two-block head is not CDF-eligible");

    try (TraceCapture trace = new TraceCapture()) {
      LocliBlockFetchTrace.Observer oneObserver = new LocliBlockFetchTrace.Observer();
      oneObserver.arm(List.of(one), false, REMOTE);
      oneObserver.requested(Point.at(one.slot(), one.headerHash()), Point.at(one.slot(), one.headerHash()));
      List<String> oneLines = trace.kind("SendFetchRequest");
      assertEquals(1, oneLines.size());
      assertTrue(oneLines.get(0).contains("\"length\":1"));
      assertTrue(oneLines.get(0).contains("\"head\":\"" + LocliTraceHookup.hex(one.headerHash()) + "\""));
      assertTrue(oneLines.get(0).contains("\"connectionId\":\"" + REMOTE + "\""));

      LocliBlockFetchTrace.Observer two = new LocliBlockFetchTrace.Observer();
      two.arm(List.of(first, second), false, REMOTE);
      two.requested(
          Point.at(first.slot(), first.headerHash()), Point.at(second.slot(), second.headerHash()));
      List<String> requests = trace.kind("SendFetchRequest");
      assertEquals(2, requests.size(), "the one-block request plus this one range");
      String twoBlock = requests.get(1);
      assertTrue(twoBlock.contains("\"length\":2"));
      assertFalse(twoBlock.contains("\"length\":1"));
      assertTrue(
          twoBlock.contains("\"head\":\"" + LocliTraceHookup.hex(second.headerHash()) + "\""));
      assertEquals(1, trace.kind("SendFetchRequest").stream().filter(l -> l.contains("\"length\":2")).count());
    }
  }

  @Test
  void gapThrowsAndAnUnarmedRequestDoesNot() {
    BlockHeader first = header(4, 4);
    BlockHeader gap = header(6, 6);
    assertThrows(
        IllegalArgumentException.class,
        () -> LocliBlockFetchTrace.blockSpan(List.of(first, gap)));
    LocliBlockFetchTrace.Observer traceOff = new LocliBlockFetchTrace.Observer();
    traceOff.arm(List.of(first, gap), false, REMOTE);
    traceOff.requested(
        Point.at(first.slot(), first.headerHash()), Point.at(gap.slot(), gap.headerHash()));
    try (TraceCapture trace = new TraceCapture()) {
      LocliBlockFetchTrace.Observer armed = new LocliBlockFetchTrace.Observer();
      armed.arm(List.of(first, gap), false, REMOTE);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              armed.requested(
                  Point.at(first.slot(), first.headerHash()),
                  Point.at(gap.slot(), gap.headerHash())));
      assertEquals(List.of(), trace.kind("SendFetchRequest"));
    }

    try (TraceCapture trace = new TraceCapture()) {
      LocliBlockFetchTrace.Observer unarmed = new LocliBlockFetchTrace.Observer();
      unarmed.requested(Point.ORIGIN, Point.ORIGIN);
      unarmed.rejected();
      assertEquals(List.of(), trace.kind("SendFetchRequest"));
      assertEquals("", trace.out.toString());
    }
  }

  @Test
  void retryEmitsOneRequestPerSendAndOneCompletionForThePassingAttempt() {
    BlockHeader first = header(4, 10);
    BlockHeader second = header(5, 11);
    Instant arrived = SYSTEM_START.plusSeconds(10).plusMillis(250);
    try (TraceCapture trace = new TraceCapture()) {
      LocliBlockFetchTrace.Observer observer = new LocliBlockFetchTrace.Observer();
      observer.arm(List.of(first, second), false, REMOTE);
      observer.requested(
          Point.at(first.slot(), first.headerHash()), Point.at(second.slot(), second.headerHash()));
      observer.rejected();
      assertEquals(List.of(), trace.kind("CompletedBlockFetch"), "a rejected attempt completes nothing");

      observer.arm(List.of(first, second), false, REMOTE);
      observer.requested(
          Point.at(first.slot(), first.headerHash()), Point.at(second.slot(), second.headerHash()));
      LocliBlockFetchTrace.completed(first, arrived, REMOTE, false);
      LocliBlockFetchTrace.completed(second, arrived, REMOTE, false);

      assertEquals(2, trace.kind("SendFetchRequest").size());
      List<String> done = trace.kind("CompletedBlockFetch");
      assertEquals(2, done.size(), "one line per passing index, not per failed attempt");
      assertTrue(
          done.get(0).contains("\"block\":\"" + LocliTraceHookup.hex(first.headerHash()) + "\""));
      assertTrue(done.get(0).contains("\"delay\":0.25"));
      assertTrue(
          done.get(0).contains("\"size\":" + BlockSizeEstimate.conwayOrDijkstra(first)));
      assertTrue(done.get(0).contains("\"connectionId\":\"" + REMOTE + "\""));
    }
  }

  @Test
  void storedHeadSuppressesTheRequestAndAStoredIndexSuppressesItsCompletion() {
    BlockHeader fresh = header(8, 20);
    BlockHeader head = header(9, 21);
    Instant arrived = SYSTEM_START.plusSeconds(21);
    String forger = "{\"ns\":\"Forge.ForgedBlock\",\"data\":{\"block\":\"" + LocliTraceHookup.hex(head.headerHash()) + "\"}}\n";
    try (TraceCapture trace = new TraceCapture()) {
      trace.out.append(forger);
      LocliBlockFetchTrace.Observer observer = new LocliBlockFetchTrace.Observer();
      observer.arm(List.of(fresh, head), true, REMOTE);
      observer.requested(
          Point.at(fresh.slot(), fresh.headerHash()), Point.at(head.slot(), head.headerHash()));
      LocliBlockFetchTrace.completed(fresh, arrived, REMOTE, false);
      LocliBlockFetchTrace.completed(head, arrived, REMOTE, true);
      LocliBlockFetchTrace.completed(fresh, null, REMOTE, false);

      assertEquals(List.of(), trace.kind("SendFetchRequest"));
      List<String> done = trace.kind("CompletedBlockFetch");
      assertEquals(1, done.size());
      assertTrue(done.get(0).contains(LocliTraceHookup.hex(fresh.headerHash())));
      assertFalse(done.get(0).contains(LocliTraceHookup.hex(head.headerHash())));
      assertTrue(trace.out.toString().startsWith(forger));
      assertEquals(1.0, durationSeconds(done.get(0)));
    }
  }

  @Test
  void missingClockOmitsTheCompletion() {
    BlockHeader header = header(3, 3);
    try (TraceCapture trace = new TraceCapture()) {
      LocliBlockFetchTrace.clearSlotClockForTests();
      LocliBlockFetchTrace.noteNetwork(164L);
      LocliBlockFetchTrace.completed(header, SYSTEM_START.plusSeconds(3), REMOTE, false);
      assertEquals(List.of(), trace.kind("CompletedBlockFetch"));
    }
  }

  @Test
  void genesisBackedDevnetInstallsTheClock() throws Exception {
    BlockHeader header = header(3, 3);
    String json;
    try (InputStream in =
        LocliBlockFetchTraceTest.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      assertTrue(in != null, "leios genesis fixture");
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    ShelleyGenesis genesis = ShelleyGenesis.parse(json);
    try (TraceCapture trace = new TraceCapture()) {
      LocliBlockFetchTrace.clearSlotClockForTests();
      LocliBlockFetchTrace.installFromBoot(164L, Optional.of(genesis));
      Instant arrived = genesis.systemStartInstant().plusSeconds(3).plusMillis(250);
      LocliBlockFetchTrace.completed(header, arrived, REMOTE, false);
      List<String> done = trace.kind("CompletedBlockFetch");
      assertEquals(1, done.size());
      assertEquals(0.25, durationSeconds(done.get(0)));
    } finally {
      LocliBlockFetchTrace.clearSlotClockForTests();
    }
  }

  @Test
  void fractionalGenesisOfPointTwoSecondsDelaysFromMicros() throws Exception {
    ShelleyGenesis genesis = leiosGenesisReplacingSlotLength("0.2");
    assertEquals(200_000L, genesis.slotLengthMicros());
    assertEquals(0L, genesis.slotLengthSeconds());
    BlockHeader header = header(10, 10);
    Instant arrived =
        genesis
            .systemStartInstant()
            .plusNanos(Math.multiplyExact(genesis.slotLengthMicros(), 10L * 1_000L))
            .plusMillis(250);
    try (TraceCapture trace = new TraceCapture()) {
      LocliBlockFetchTrace.clearSlotClockForTests();
      LocliBlockFetchTrace.installFromBoot(164L, Optional.of(genesis));
      LocliBlockFetchTrace.completed(header, arrived, REMOTE, false);
      List<String> done = trace.kind("CompletedBlockFetch");
      assertEquals(1, done.size());
      assertEquals(0.25, durationSeconds(done.get(0)));
    } finally {
      LocliBlockFetchTrace.clearSlotClockForTests();
    }
  }

  @Test
  void fractionalGenesisOfOnePointFiveSecondsDelaysFromMicros() throws Exception {
    ShelleyGenesis genesis = leiosGenesisReplacingSlotLength("1.5");
    assertEquals(1_500_000L, genesis.slotLengthMicros());
    assertEquals(1L, genesis.slotLengthSeconds());
    BlockHeader header = header(2, 2);
    Instant arrived =
        genesis
            .systemStartInstant()
            .plusNanos(Math.multiplyExact(genesis.slotLengthMicros(), 2L * 1_000L))
            .plusMillis(250);
    try (TraceCapture trace = new TraceCapture()) {
      LocliBlockFetchTrace.clearSlotClockForTests();
      LocliBlockFetchTrace.installFromBoot(164L, Optional.of(genesis));
      LocliBlockFetchTrace.completed(header, arrived, REMOTE, false);
      List<String> done = trace.kind("CompletedBlockFetch");
      assertEquals(1, done.size());
      assertEquals(0.25, durationSeconds(done.get(0)));
    } finally {
      LocliBlockFetchTrace.clearSlotClockForTests();
    }
  }

  @Test
  void publicMagicIgnoresFractionalGenesisSlotLength() throws Exception {
    ShelleyGenesis genesis = leiosGenesisReplacingSlotLength("0.2");
    assertEquals(200_000L, genesis.slotLengthMicros());
    long magic = 764824073L;
    BlockHeader header = header(10, 10);
    Instant arrived =
        FullNodeMain.networkSystemStart(magic).orElseThrow().plusSeconds(10).plusMillis(250);
    try (TraceCapture trace = new TraceCapture()) {
      LocliBlockFetchTrace.clearSlotClockForTests();
      LocliBlockFetchTrace.installFromBoot(magic, Optional.of(genesis));
      LocliBlockFetchTrace.completed(header, arrived, REMOTE, false);
      List<String> done = trace.kind("CompletedBlockFetch");
      assertEquals(1, done.size());
      assertEquals(0.25, durationSeconds(done.get(0)));
    } finally {
      LocliBlockFetchTrace.clearSlotClockForTests();
    }
  }

  /** Leios fixture with {@code slotLength} rewritten to the given JSON number. */
  private static ShelleyGenesis leiosGenesisReplacingSlotLength(String slotLength) throws Exception {
    String json;
    try (InputStream in =
        LocliBlockFetchTraceTest.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      assertTrue(in != null, "leios genesis fixture");
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    String token = "\"slotLength\": 1";
    assertTrue(json.contains(token), "fixture slotLength token");
    return ShelleyGenesis.parse(json.replace(token, "\"slotLength\": " + slotLength));
  }

  /** The {@code delay} number in one completion line. */
  private static double durationSeconds(String line) {
    String key = "\"delay\":";
    int at = line.indexOf(key);
    assertTrue(at >= 0, line);
    int end = at + key.length();
    int stop = end;
    while (stop < line.length() && "0123456789.-eE".indexOf(line.charAt(stop)) >= 0) {
      stop++;
    }
    return Double.parseDouble(line.substring(end, stop));
  }
}
