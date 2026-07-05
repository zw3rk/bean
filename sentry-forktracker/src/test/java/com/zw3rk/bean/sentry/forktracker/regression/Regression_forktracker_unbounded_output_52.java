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
package com.zw3rk.bean.sentry.forktracker.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.forktracker.ForkTracker;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the 2026-07-04 P1 disk-full incident (#52). Each {@code sentry.fork_branch} row
 * carried the branch's <b>entire</b> {@code block_hashes} array. The winner branch of a fork runs
 * from its (possibly old) anchor all the way to the current tip, so on a live chain that array grew
 * without bound — a full-history dump produced 786,700 rows × ~340&nbsp;KB = <b>260&nbsp;GiB</b> in
 * ClickHouse and filled Box A's disk. No consumer even reads the winner's hashes (only a loser
 * branch's short orphaned set is read).
 *
 * <p>The fix caps {@code block_hashes} to {@code maxBranchHashes} per row (while {@code
 * length_blocks} still reports the true length and {@code branch_tip} carries the tip). This test
 * drives a 2000-block winner branch through {@code ForkTracker.run()} and asserts that no single
 * row carries the whole chain and the whole {@code fork_branch.jsonl} stays tiny — the property
 * that makes the 260&nbsp;GiB blow-up impossible. Against the pre-fix code (uncapped {@code
 * block_hashes}) the winner row alone would be &gt;100&nbsp;KB, so this fails; after the fix it
 * passes.
 */
final class Regression_forktracker_unbounded_output_52 {

  /** A distinct 32-byte hash for an int id (spans far beyond the 0..255 of a single-byte fill). */
  private static byte[] hash(int id) {
    byte[] out = new byte[32];
    out[0] = (byte) (id >>> 24);
    out[1] = (byte) (id >>> 16);
    out[2] = (byte) (id >>> 8);
    out[3] = (byte) id;
    return out;
  }

  private static SentryEvent header(byte[] hash, byte[] prev, long slot, long blockNo) {
    byte[] filler = new byte[32];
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
        "preview",
        2L,
        "light-body",
        "v",
        new SentryPayload.BlockHeaderSeen(hash, prev, slot, blockNo, filler, filler, 0L, 0, 0));
  }

  private static int blockHashesCount(String line) {
    String needle = "\"block_hashes\":[";
    int open = line.indexOf(needle) + needle.length();
    int close = line.indexOf(']', open);
    String inner = line.substring(open, close);
    return inner.isBlank() ? 0 : inner.split(",").length;
  }

  @Test
  @Timeout(30)
  void aLongWinnerBranchDoesNotDumpItsWholeChainIntoOneRow(
      @TempDir Path dataDir, @TempDir Path outDir) throws IOException {
    final int winnerLen = 2000;
    Path log = dataDir.resolve("events.cbor.log");
    byte[] anchor = hash(0);
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      // A fork at anchor 0: a one-block loser (id 1) and a 2000-block winner chain (ids 2…).
      CborEventLog.append(ch, SentryEventCodec.encode(header(hash(1), anchor, 100, 10)));
      byte[] prev = anchor;
      long slot = 101;
      long blockNo = 11;
      for (int id = 2; id <= winnerLen + 1; id++) {
        CborEventLog.append(ch, SentryEventCodec.encode(header(hash(id), prev, slot++, blockNo++)));
        prev = hash(id);
      }
      ch.force(true);
    }

    ForkTracker tracker = new ForkTracker(dataDir, outDir, 3); // default window + block_hashes cap
    tracker.run();

    Path branchFile = outDir.resolve("fork_branch.jsonl");
    List<String> rows = Files.readAllLines(branchFile);
    assertTrue(
        rows.stream().anyMatch(l -> l.contains("\"role\":\"winner\"")), "winner row present");

    // (1) No row carries more than the cap — the direct 340 KB/row killer is bounded.
    for (String row : rows) {
      assertTrue(
          blockHashesCount(row) <= ForkTracker.DEFAULT_MAX_BRANCH_HASHES,
          "a row must never carry more than "
              + ForkTracker.DEFAULT_MAX_BRANCH_HASHES
              + " block_hashes: "
              + row.substring(0, Math.min(120, row.length())));
    }
    // (2) The winner's TRUE length is still reported (so a consumer can tell it was truncated).
    assertTrue(
        rows.stream().anyMatch(l -> l.contains("\"length_blocks\":" + winnerLen)),
        "length_blocks reports the real 2000-block winner length");

    // (3) The whole file stays tiny despite a 2000-block branch — pre-fix the winner row alone
    //     (2000 × 66 chars ≈ 130 KB) blew past this; capped it is a few KB.
    long bytes = Files.size(branchFile);
    assertTrue(bytes < 32_768, "fork_branch.jsonl must stay bounded, was " + bytes + " bytes");
  }
}
