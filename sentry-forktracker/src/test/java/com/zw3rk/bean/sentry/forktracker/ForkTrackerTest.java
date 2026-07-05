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
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    return envelope(
        new SentryPayload.BlockHeaderSeen(hash, prev, slot, blockNo, h(0xEE), h(0xDD), 0L, 0, 0));
  }

  private static SentryEvent header(
      String network, long magic, byte[] hash, byte[] prev, long slot) {
    return envelope(
        network,
        magic,
        new SentryPayload.BlockHeaderSeen(hash, prev, slot, 10, h(0xEE), h(0xDD), 0L, 0, 0));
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

  // ── #52: bounded output (block_hashes cap) + bounded work (windowed replay)
  // ─────────────────────

  /** Number of entries in a JSONL row's {@code block_hashes} array. */
  private static int blockHashesCount(String line) {
    String needle = "\"block_hashes\":[";
    int open = line.indexOf(needle) + needle.length();
    int close = line.indexOf(']', open);
    String inner = line.substring(open, close);
    return inner.isBlank() ? 0 : inner.split(",").length;
  }

  private static String onlyMatching(List<String> lines, String needle) {
    return lines.stream().filter(l -> l.contains(needle)).findFirst().orElseThrow();
  }

  @Test
  void capsBlockHashesPerRowToTheConfiguredMax(@TempDir Path dataDir, @TempDir Path outDir)
      throws IOException {
    Path log = dataDir.resolve("events.cbor.log");
    byte[] anchor = h(0x01);
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      // anchor → winner start 0x0A + loser 0x0B; the winner then extends over 8 blocks total.
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x0A), anchor, 100, 10)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x0B), anchor, 100, 10))); // loser
      byte[][] winner = {h(0x1A), h(0x2A), h(0x3A), h(0x4A), h(0x5A), h(0x6A), h(0x7A)};
      byte[] prev = h(0x0A);
      long slot = 101;
      long bn = 11;
      for (byte[] blk : winner) {
        CborEventLog.append(ch, SentryEventCodec.encode(header(blk, prev, slot++, bn++)));
        prev = blk;
      }
      ch.force(true);
    }

    // settleDepth 2, huge window (no windowing here), block_hashes cap = 4.
    ForkTracker tracker =
        new ForkTracker(dataDir, outDir, 2, null, ForkTracker.DEFAULT_WINDOW_SLOTS, 4);
    tracker.run();

    List<String> branchLines = Files.readAllLines(outDir.resolve("fork_branch.jsonl"));
    String winnerRow = onlyMatching(branchLines, "\"role\":\"winner\"");
    // The winner spans 8 blocks (0x0A … 0x7A) but the emitted array is capped to 4 — while
    // length_blocks still reports the true 8, so a consumer can tell it was truncated.
    assertEquals(4, blockHashesCount(winnerRow), "block_hashes capped to the configured max of 4");
    assertTrue(winnerRow.contains("\"length_blocks\":8"), winnerRow);

    // The loser branch is short (1 block) — never truncated; its orphaned set is fully preserved
    // (the double-spend / mempool panels read exactly this).
    String loserRow = onlyMatching(branchLines, "\"role\":\"loser\"");
    assertEquals(1, blockHashesCount(loserRow));
    assertTrue(loserRow.contains("\"length_blocks\":1"), loserRow);
  }

  @Test
  void windowsOutputToRecentForksDroppingSettledOnes(@TempDir Path dataDir, @TempDir Path outDir)
      throws IOException {
    Path log = dataDir.resolve("events.cbor.log");
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      // FAR-ANCIENT resolved fork around slot 100 (anchor 0x10) — dropped by DAG pruning (2×
      // window).
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x11), h(0x10), 100, 10))); // winner
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x12), h(0x10), 100, 10))); // loser
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x13), h(0x11), 101, 11)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x14), h(0x13), 102, 12)));
      // MID-BAND resolved fork with tip slot 9920 (anchor 0x30): kept in the DAG by the 2×
      // retention
      // floor (9902) but PAST the emit window (9952) — so ONLY the emit-window skip drops it.
      CborEventLog.append(
          ch, SentryEventCodec.encode(header(h(0x31), h(0x30), 9918, 30))); // winner
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x32), h(0x30), 9918, 30))); // loser
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x33), h(0x31), 9919, 31)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x34), h(0x33), 9920, 32)));
      // RECENT resolved fork around slot 10000 (anchor 0x20), inside the window.
      CborEventLog.append(
          ch, SentryEventCodec.encode(header(h(0x21), h(0x20), 10000, 20))); // winner
      CborEventLog.append(
          ch, SentryEventCodec.encode(header(h(0x22), h(0x20), 10000, 20))); // loser
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x23), h(0x21), 10001, 21)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x24), h(0x23), 10002, 22)));
      ch.force(true);
    }

    // A tiny 50-slot window (netMax = 10002 → emit floor 9952, retention floor 9902). The recent
    // fork (tip 10002) is emitted; the far-ancient (tip 102, pruned from the DAG) AND the mid-band
    // fork (tip 9920, kept in the DAG but past the emit window) are both dropped from the output.
    ForkTracker tracker =
        new ForkTracker(dataDir, outDir, 2, null, 50, ForkTracker.DEFAULT_MAX_BRANCH_HASHES);
    tracker.run();

    String ancientAnchor = "10".repeat(32);
    String midBandAnchor = "30".repeat(32);
    String recentAnchor = "20".repeat(32);

    List<String> forkLines = Files.readAllLines(outDir.resolve("fork_events.jsonl"));
    assertTrue(forkLines.stream().anyMatch(l -> l.contains(recentAnchor)), "recent fork emitted");
    assertTrue(
        forkLines.stream().noneMatch(l -> l.contains(ancientAnchor)),
        "pruned far-ancient fork dropped from fork_events: " + forkLines);
    assertTrue(
        forkLines.stream().noneMatch(l -> l.contains(midBandAnchor)),
        "mid-band fork past the emit window dropped from fork_events: " + forkLines);

    List<String> branchLines = Files.readAllLines(outDir.resolve("fork_branch.jsonl"));
    assertTrue(
        branchLines.stream().anyMatch(l -> l.contains("\"fork_anchor\":\"" + recentAnchor + "\"")),
        "recent branches emitted");
    assertTrue(
        branchLines.stream().noneMatch(l -> l.contains(ancientAnchor)),
        "pruned far-ancient branches dropped from fork_branch: " + branchLines);
    assertTrue(
        branchLines.stream().noneMatch(l -> l.contains(midBandAnchor)),
        "mid-band branches past the emit window dropped from fork_branch: " + branchLines);
  }

  @Test
  void incrementalReplayAcrossAppendsMatchesFreshFullReplay(
      @TempDir Path dataDir, @TempDir Path outIncremental, @TempDir Path outFull)
      throws IOException {
    Path log = dataDir.resolve("events.cbor.log");
    byte[] anchor = h(0x01);

    // Batch 1: a fork whose winner leads by only 1 (undecided at K=2).
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x0A), anchor, 100, 10)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x0B), anchor, 100, 10)));
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x1A), h(0x0A), 101, 11)));
      ch.force(true);
    }

    // A stateful tracker folds batch 1, then (after more is appended) folds only the delta.
    ForkTracker incremental = new ForkTracker(dataDir, outIncremental, 2);
    incremental.run();

    // Batch 2: the winner extends past K and a rollback abandons the loser tip.
    try (FileChannel ch =
        FileChannel.open(log, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      CborEventLog.append(ch, SentryEventCodec.encode(header(h(0x2A), h(0x1A), 102, 12)));
      CborEventLog.append(
          ch,
          SentryEventCodec.encode(
              envelope(new SentryPayload.ChainRollback(h(0x09), 99, h(0x0B), 100))));
      ch.force(true);
    }
    incremental.run(); // incremental delta only

    // A fresh tracker replays the WHOLE log in one pass.
    ForkTracker full = new ForkTracker(dataDir, outFull, 2);
    full.run();

    // The windowed output is a pure function of the log: incremental (2 passes) == full (1 pass).
    assertEquals(
        sortedLines(outFull.resolve("fork_events.jsonl")),
        sortedLines(outIncremental.resolve("fork_events.jsonl")),
        "incremental fork_events match a fresh full replay");
    assertEquals(
        sortedLines(outFull.resolve("fork_branch.jsonl")),
        sortedLines(outIncremental.resolve("fork_branch.jsonl")),
        "incremental fork_branch match a fresh full replay");
  }

  private static List<String> sortedLines(Path p) throws IOException {
    return Files.readAllLines(p).stream().sorted().toList();
  }

  // Regression for the forktracker OOM (2026-07-04): writeAtomic built the ENTIRE output in one
  // StringBuilder (char[] can't exceed ~2 GiB), so a full-history fork_branch dump threw
  // "OutOfMemoryError: Required array length … too large". It now streams line-by-line. This
  // asserts
  // the streamed write is byte-correct: exact lines + trailing newline, atomically replacing prior
  // content, with no leftover .tmp.
  @Test
  void writeAtomicStreamsLinesAndReplacesAtomically(@TempDir Path dir) throws IOException {
    ForkTracker ft = new ForkTracker(dir, dir);
    Path out = dir.resolve("fork_branch.jsonl");
    Files.writeString(out, "STALE-CONTENT\n"); // must be atomically replaced
    ft.writeAtomic(out, List.of("{\"a\":1}", "{\"b\":2}", "{\"c\":3}"));
    assertEquals("{\"a\":1}\n{\"b\":2}\n{\"c\":3}\n", Files.readString(out));
    assertFalse(Files.exists(out.resolveSibling("fork_branch.jsonl.tmp")), "no leftover tmp");
  }
}
