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
package com.zw3rk.bean.sentry.forktracker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ForkTrackerTest {

  private static byte[] h(int b) {
    byte[] out = new byte[32];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static SentryEvent envelope(SentryPayload payload) {
    return envelope("preview", 2L, payload);
  }

  private static SentryEvent envelope(String network, long magic, SentryPayload payload) {
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "id",
        "sensor",
        "boot",
        0,
        1,
        1,
        0,
        "c",
        "hmac",
        "k",
        network,
        magic,
        "light-body",
        "v",
        payload);
  }

  private static SentryEvent header(byte[] hash, byte[] prev, long slot, long blockNo) {
    return envelope(new SentryPayload.BlockHeaderSeen(hash, prev, slot, blockNo, h(0xEE), h(0xDD), 0L));
  }

  private static SentryEvent header(
      String network, long magic, byte[] hash, byte[] prev, long slot) {
    return envelope(
        network, magic, new SentryPayload.BlockHeaderSeen(hash, prev, slot, 10, h(0xEE), h(0xDD), 0L));
  }

  @Test
  void detectsForkAndRollbackFromTheEventFeed(@TempDir Path dataDir, @TempDir Path outDir)
      throws IOException {
    Path log = dataDir.resolve("events.cbor.log");
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      byte[] parent = h(0x01);
      // Two competing children of the same parent → a fork.
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x0A), parent, 100, 10)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x0B), parent, 100, 10)));
      // A peer rolled back from tip 0x0A (slot 100) to a point at slot 99 → depth 1 slot.
      CborEventLog.append(
          ch,
          SentryEventCodec.encode(
              envelope(new SentryPayload.ChainRollback(h(0x09), 99, h(0x0A), 100))));
      ch.force(true);
    }

    ForkTracker tracker = new ForkTracker(dataDir, outDir);
    assertEquals(2, tracker.run(), "one fork + one rollback");

    List<String> lines = Files.readAllLines(outDir.resolve("fork_events.jsonl"));
    assertEquals(2, lines.size());
    assertTrue(
        lines.stream().anyMatch(l -> l.contains("\"kind\":\"fork_created\"")), lines.toString());
    assertTrue(
        lines.stream().anyMatch(l -> l.contains("\"kind\":\"rollback_observed\"")),
        lines.toString());
    assertTrue(
        lines.stream().anyMatch(l -> l.contains("\"rollback_depth_slots\":1")), lines.toString());

    // Idempotent: a re-run over the same feed yields the same output.
    assertEquals(2, tracker.run());
    assertEquals(2, Files.readAllLines(outDir.resolve("fork_events.jsonl")).size());
  }

  @Test
  void resolvesAWinnerPastSettleDepthAndWritesBranchRows(
      @TempDir Path dataDir, @TempDir Path outDir) throws IOException {
    Path log = dataDir.resolve("events.cbor.log");
    byte[] anchor = h(0x01);
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      // anchor 0x01 → competing children A (0x0A) and B (0x0B). A extends to a lead of 2 (>= K=2).
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x0A), anchor, 100, 10)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x0B), anchor, 100, 10)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x1A), h(0x0A), 101, 11)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x2A), h(0x1A), 102, 12)));
      ch.force(true);
    }

    ForkTracker tracker = new ForkTracker(dataDir, outDir, 2);
    int events = tracker.run();
    assertEquals(2, events, "one fork_created + one fork_resolved");

    List<String> forkLines = Files.readAllLines(outDir.resolve("fork_events.jsonl"));
    assertTrue(
        forkLines.stream().anyMatch(l -> l.contains("\"kind\":\"fork_resolved\"")),
        forkLines.toString());
    assertTrue(
        forkLines.stream().anyMatch(l -> l.contains("\"settle_depth\":2")), forkLines.toString());

    List<String> branchLines = Files.readAllLines(outDir.resolve("fork_branch.jsonl"));
    assertEquals(2, branchLines.size(), "one winner + one loser branch");
    assertTrue(
        branchLines.stream().anyMatch(l -> l.contains("\"role\":\"winner\"")),
        branchLines.toString());
    assertTrue(
        branchLines.stream().anyMatch(l -> l.contains("\"role\":\"loser\"")),
        branchLines.toString());
    // The winner's tip is the furthest-ahead block (0x2A); the loser is B's tip (0x0B).
    assertTrue(
        branchLines.stream()
            .anyMatch(
                l ->
                    l.contains("\"role\":\"winner\"")
                        && l.contains("\"branch_tip\":\"" + ("2a".repeat(32)) + "\"")),
        branchLines.toString());

    // Idempotent re-run yields the same outputs.
    assertEquals(2, tracker.run());
    assertEquals(2, Files.readAllLines(outDir.resolve("fork_branch.jsonl")).size());
  }

  @Test
  void undecidedForkBelowSettleDepthEmitsNoResolvedEvent(
      @TempDir Path dataDir, @TempDir Path outDir) throws IOException {
    Path log = dataDir.resolve("events.cbor.log");
    byte[] anchor = h(0x01);
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      // Two competing children, neither extends → lead 0 < K=3 → undecided.
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x0A), anchor, 100, 10)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x0B), anchor, 100, 10)));
      ch.force(true);
    }

    ForkTracker tracker = new ForkTracker(dataDir, outDir, 3);
    assertEquals(1, tracker.run(), "only the fork_created event — no resolution yet");

    List<String> forkLines = Files.readAllLines(outDir.resolve("fork_events.jsonl"));
    assertTrue(forkLines.stream().noneMatch(l -> l.contains("\"kind\":\"fork_resolved\"")));
    // Both competing branches are recorded as 'undecided'.
    List<String> branchLines = Files.readAllLines(outDir.resolve("fork_branch.jsonl"));
    assertEquals(2, branchLines.size());
    assertTrue(branchLines.stream().allMatch(l -> l.contains("\"role\":\"undecided\"")));
  }

  @Test
  void forksDoNotCrossNetworks(@TempDir Path dataDir, @TempDir Path outDir) throws IOException {
    Path log = dataDir.resolve("events.cbor.log");
    byte[] parent = h(0x01);
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      // Same parent + same child hash, but on TWO different networks. If the DAGs were shared this
      // parent would (wrongly) show two children → a phantom fork. Per-network DAGs keep them
      // apart.
      CborEventLog.append(ch, SentryEventCodec.encode(header("preview", 2L, h(0x0A), parent, 100)));
      CborEventLog.append(
          ch, SentryEventCodec.encode(header("mainnet", 764824073L, h(0x0B), parent, 100)));
      ch.force(true);
    }

    ForkTracker tracker = new ForkTracker(dataDir, outDir);
    assertEquals(0, tracker.run(), "one child each on two networks is not a fork");
  }

  @Test
  void parsesBlockHashAndTxIdsFromAnEnricherLine() {
    String line =
        "{\"block_hash\":\"aa11\",\"block_cbor_sha256\":\"bb22\",\"tx_count\":2,"
            + "\"tx_ids\":[\"cc33\",\"dd44\"]}";
    assertEquals("aa11", ForkTracker.jsonStr(line, "block_hash"));
    assertEquals(List.of("cc33", "dd44"), ForkTracker.jsonStrArray(line, "tx_ids"));
    assertTrue(ForkTracker.jsonStrArray("{\"tx_ids\":[]}", "tx_ids").isEmpty());
    assertTrue(ForkTracker.jsonStrArray(line, "missing").isEmpty());
  }

  @Test
  void classifiesLostTxFateForAResolvedFork(@TempDir Path dataDir, @TempDir Path outDir)
      throws IOException {
    Path log = dataDir.resolve("events.cbor.log");
    byte[] anchor = h(0x01);
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x0A), anchor, 100, 10)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x0B), anchor, 100, 10))); // loser
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x1A), h(0x0A), 101, 11)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x2A), h(0x1A), 102, 12)));
      ch.force(true);
    }
    // The enricher's block_contents: the loser block 0x0B carried two txs; the winner re-includes
    // one.
    String hex0B = java.util.HexFormat.of().formatHex(h(0x0B));
    String hex1A = java.util.HexFormat.of().formatHex(h(0x1A));
    String txLost = "ab".repeat(32);
    String txReinc = "cd".repeat(32);
    Path blockContents = dataDir.resolve("block_contents.jsonl");
    Files.write(
        blockContents,
        List.of(
            "{\"block_hash\":\""
                + hex0B
                + "\",\"tx_ids\":[\""
                + txLost
                + "\",\""
                + txReinc
                + "\"]}",
            "{\"block_hash\":\"" + hex1A + "\",\"tx_ids\":[\"" + txReinc + "\"]}"));

    new ForkTracker(dataDir, outDir, 2, blockContents).run();

    List<String> fates = Files.readAllLines(outDir.resolve("tx_lost_fate.jsonl"));
    assertTrue(
        fates.stream()
            .anyMatch(
                l ->
                    l.contains("\"tx_id\":\"" + txReinc + "\"")
                        && l.contains("\"fate\":\"reincluded\"")),
        fates.toString());
    assertTrue(
        fates.stream()
            .anyMatch(
                l ->
                    l.contains("\"tx_id\":\"" + txLost + "\"")
                        && l.contains("\"fate\":\"orphaned\"")),
        fates.toString());
  }
}
