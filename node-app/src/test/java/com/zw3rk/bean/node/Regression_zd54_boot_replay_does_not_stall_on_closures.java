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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.leios.LeiosClosureDivergence;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD54: the live closure stall (45 s by default) was armed on the one Leios UTxO fold sink the boot
 * replay also drives, so replaying a historical CertRB whose closure is unobtainable paused for the
 * stall plus the fetch budget, block after block: the pause-per-block the sink's contract forbids
 * for the boot replay. The stall is now recorded at construction and armed only after the replays
 * ({@link EbFoldingBlockSink#armDeferredClosureStall}, called by {@code FinishStage}).
 */
final class Regression_zd54_boot_replay_does_not_stall_on_closures {

  private static final long STALL_MILLIS = 2_000;
  private static final long T0 = 1_000_000_000_000L;

  private static final class FakeTimer implements EbFoldingBlockSink.StallTimer {
    long now = T0;

    @Override
    public long nanoTime() {
      return now;
    }

    @Override
    public void sleepMillis(long millis) {
      now += millis * 1_000_000L;
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  /** Folds an announcer then a CertRB whose closure is never obtainable; returns the stall dials. */
  private static int unbudgetedDialsWhenFolding(boolean armAfterReplay, FakeTimer timer) {
    int[] dials = {0};
    EbFoldingBlockSink.ClosureFetcher fetcher =
        new EbFoldingBlockSink.ClosureFetcher() {
          @Override
          public boolean fetch(long announceSlot, byte[] ebHash) {
            return false;
          }

          @Override
          public boolean fetchUnbudgeted(
              long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
            dials[0]++;
            timer.now += 100_000;
            return false;
          }

          @Override
          public void concedeBodyOnly(
              long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {}
        };
    BlockSink rec =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

          @Override
          public void rollbackTo(LedgerPoint point) {}
        };
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(rec, (slot, ebHash) -> Optional.empty(), null, 0, fetcher);
    sink.setClosureDivergence(new LeiosClosureDivergence());
    sink.setStallTimer(timer);
    // What FoldSinkStage does at construction: record the live stall, do not arm it.
    sink.deferClosureStallUntilLive(STALL_MILLIS);
    if (armAfterReplay) {
      sink.armDeferredClosureStall(); // what FinishStage does once the boot replays are done
    }

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(100, announcer.headerHash()), announcer.block());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    // CN26: the unobtainable closure HOLDS the CertRB (it used to be applied body-only).
    org.junit.jupiter.api.Assertions.assertThrows(
        com.zw3rk.bean.node.leios.LeiosClosureNotHeldException.class,
        () -> sink.applyBlock(new LedgerPoint(111, certRb.headerHash()), certRb.block()));
    return dials[0];
  }

  @Test
  @Timeout(30)
  void aReplayBeforeTheStallIsArmedNeverStalls() {
    FakeTimer timer = new FakeTimer();

    int dials = unbudgetedDialsWhenFolding(false, timer);

    assertEquals(0, dials, "no stall dialing while the boot replay drives the sink");
    assertEquals(T0, timer.now, "and no fake time passed waiting for the closure");
  }

  @Test
  @Timeout(30)
  void theLiveFoldAfterTheReplayStillStalls() {
    FakeTimer timer = new FakeTimer();

    int dials = unbudgetedDialsWhenFolding(true, timer);

    assertTrue(dials > 0, "once armed, the live fold still holds for the closure");
    long stalled = timer.now - T0;
    assertTrue(stalled >= STALL_MILLIS * 1_000_000L, "and for the whole stall: " + stalled);
  }

  @Test
  void theWiringArmsTheStallOnlyAfterTheReplays() throws IOException {
    String stage = code("FoldSinkStage.java");
    assertFalse(
        stage.contains("utxoFoldSink.setClosureStallMillis("),
        "FoldSinkStage must not arm the stall on the sink the boot replay drives");
    assertTrue(stage.contains("utxoFoldSink.deferClosureStallUntilLive("));

    String finish = code("FinishStage.java");
    int replay = finish.indexOf("replayFromGenesisUtxoWindow(");
    int arm = finish.indexOf("armDeferredClosureStall()");
    assertTrue(replay > 0 && arm > replay, "FinishStage arms it after both replays have run");
  }

  private static String code(String file) throws IOException {
    Path rel = Path.of("src/main/java/com/zw3rk/bean/node").resolve(file);
    String text = Files.readString(Files.exists(rel) ? rel : Path.of("node-app").resolve(rel));
    return text.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");
  }
}
