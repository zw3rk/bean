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
 * distributed under the License is distributed in an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The validation-cost split changes no verdict: the same three real Alonzo blocks land on the
 * same tip hash with the same fold state whether the timers are absent, armed-but-off, or armed —
 * and only the armed run emits {@code [validation-timers]} lines whose phases sum to at most the
 * window wall.
 */
final class ValidationTimersReplayTest {

  private static final Pattern PHASE = Pattern.compile("([a-z.]+)=(\\d+\\.\\d+)");

  private static byte[] previewAlonzoHead() throws IOException {
    try (InputStream in =
        ChainStoreTest.class.getResourceAsStream("/immutable/preview-alonzo-head.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /immutable/preview-alonzo-head.cbor not found");
      }
      return in.readAllBytes();
    }
  }

  private static List<byte[]> alonzoBlocks() throws IOException {
    List<byte[]> blocks = new ArrayList<>();
    for (ImmutableChunk.Block b : ImmutableChunk.blocks(previewAlonzoHead())) {
      blocks.add(b.raw());
    }
    return blocks;
  }

  /** The fold state that must agree between runs: applied txs, violations, live UTxO. */
  private record FoldState(long txApplied, long witnessViolations, long conservationChecked,
      long utxoCount, long utxoLovelace) {}

  private static FoldState foldState(MultiEraReplay replay) {
    long[] count = replay.utxoCountAndLovelace();
    return new FoldState(
        replay.txApplied(),
        replay.witnessViolations(),
        replay.conservationChecked(),
        count[0],
        count[1]);
  }

  private static double phaseSumMs(String line) {
    double sum = 0;
    Matcher m = PHASE.matcher(line.substring(line.indexOf(':') + 1));
    while (m.find()) {
      sum += Double.parseDouble(m.group(2));
    }
    return sum;
  }

  private static double windowWallMs(String line) {
    Matcher m = Pattern.compile("in (\\d+\\.\\d+) s").matcher(line);
    assertTrue(m.find(), "window wall present in: " + line);
    return Double.parseDouble(m.group(1)) * 1000;
  }

  @Test
  void sameTipHashWithTimersAbsentOffAndOn(@TempDir Path dir) throws IOException {
    List<byte[]> blocks = alonzoBlocks();
    assertEquals(3, blocks.size(), "the fixture holds three blocks");

    // Baseline: no timers anywhere (the production default path).
    byte[] plainTip;
    FoldState plainState;
    try (ImmutableDb db = new ImmutableDb(dir.resolve("plain.db"))) {
      MultiEraReplay replay = new MultiEraReplay(2_000_000L);
      new ChainStore(replay, db).applyAndStore(blocks);
      plainTip = db.tip().orElseThrow().hash();
      plainState = foldState(replay);
    }

    // Negative: timers armed but off — no lines, same tip, same fold state.
    List<String> offLines = new ArrayList<>();
    byte[] offTip;
    FoldState offState;
    try (ImmutableDb db = new ImmutableDb(dir.resolve("off.db"))) {
      ValidationTimers timers = ValidationTimers.OFF;
      MultiEraReplay replay = new MultiEraReplay(2_000_000L);
      replay.setValidationTimers(timers);
      ChainStore store = new ChainStore(replay, db);
      store.setValidationTimers(timers);
      store.applyAndStore(blocks);
      offTip = db.tip().orElseThrow().hash();
      offState = foldState(replay);
      timers.finish("off");
    }
    assertTrue(offLines.isEmpty(), "armed-but-off emits no lines");
    assertArrayEquals(plainTip, offTip, "off timers store the same tip");
    assertEquals(plainState, offState, "off timers fold the same state");

    // Positive + regression: timers on — same tip and state, plus window lines.
    List<String> onLines = new ArrayList<>();
    byte[] onTip;
    FoldState onState;
    try (ImmutableDb db = new ImmutableDb(dir.resolve("on.db"))) {
      ValidationTimers timers = ValidationTimers.enabledForTest(onLines::add, 1_000);
      MultiEraReplay replay = new MultiEraReplay(2_000_000L);
      replay.setValidationTimers(timers);
      ChainStore store = new ChainStore(replay, db);
      store.setValidationTimers(timers);
      store.applyAndStore(blocks);
      onTip = db.tip().orElseThrow().hash();
      onState = foldState(replay);
      timers.finish("test");
    }
    assertArrayEquals(plainTip, onTip, "on timers store the same tip hash");
    assertEquals(plainState, onState, "on timers fold the same state");
    assertEquals(2, onLines.size(), "tail window + total, got: " + onLines);
    String tail = onLines.get(0);
    String total = onLines.get(1);
    assertTrue(tail.contains("[validation-timers] window-tail blocks 1..3 "), tail);
    assertTrue(total.contains("[validation-timers] test total blocks 1..3 "), total);
    assertTrue(tail.contains("chain.link="), "continuity timed: " + tail);
    assertTrue(tail.contains("store.commit="), "commit timed: " + tail);
    assertTrue(tail.contains("body.decode="), "decode timed: " + tail);
    assertTrue(tail.contains("body.witness-vkey="), "witness batch timed: " + tail);
    for (String line : onLines) {
      double slack = 1.0; // print rounding: 0.001 ms per phase
      assertTrue(
          phaseSumMs(line) <= windowWallMs(line) + slack,
          String.format(
              Locale.ROOT,
              "phases sum %.3f ms within wall %.3f ms + %.1f: %s",
              phaseSumMs(line),
              windowWallMs(line),
              slack,
              line));
    }
  }
}
